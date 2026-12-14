/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.store

import com.openappslabs.atena.sdk.Identifiers
import com.openappslabs.atena.sdk.model.AppBlobDto
import com.openappslabs.atena.sdk.model.AppBlobListResponse
import com.openappslabs.atena.sdk.model.AppStreamDto
import com.openappslabs.atena.sdk.model.AppStreamPushRequest
import com.openappslabs.atena.sdk.model.AppStreamSummaryDto
import com.openappslabs.atena.sdk.sha256Hex
import com.openappslabs.atena.sdk.streamWins
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * File-backed replica of the universal streams: one JSON document per
 * `(appId, atenaId)`, atomic writes, no database and no migration.
 *
 * This is the storage of **embedded mode**: it lets an app sync without the
 * daemon, the hub or any service. The daemon and the hub keep their SQLite
 * implementations; all of them share [AppStreams], so the replication loop and
 * the protocol routes do not know which one is underneath.
 *
 * Layout: `<root>/streams/<appId>/<atenaId>.json`, plus `<root>/blobs/index.json`
 * for the metadata of [FileBlobStore].
 */
class FileStreamStore(
    val root: Path,
    private val maxSnapshotBytes: Long = DEFAULT_MAX_SNAPSHOT_BYTES,
    private val deviceId: () -> String = { "local" }
) : AppStreams {

    private val log = LoggerFactory.getLogger(FileStreamStore::class.java)
    private val streamsDir: Path = root.resolve("streams")
    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
    }
    private val indexFile: Path = root.resolve("blobs").resolve("index.json")
    private val blobIndex = mutableMapOf<String, AppBlobDto>()

    init {
        Files.createDirectories(streamsDir)
        Files.createDirectories(indexFile.parent)
        loadBlobIndex()
    }

    // --- Streams ---------------------------------------------------------

    override fun list(limit: Int): List<AppStreamSummaryDto> = synchronized(lock) {
        val files = runCatching {
            Files.walk(streamsDir, 2).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.toString().endsWith(".json") }.toList()
            }
        }.getOrDefault(emptyList())
        files.mapNotNull { readFile(it)?.toSummary() }
            .sortedByDescending { it.updatedAt }
            .take(limit.coerceAtLeast(1))
    }

    override fun read(appId: String, atenaId: String): AppStreamDto? = synchronized(lock) {
        readFile(streamFile(appId, atenaId))
    }

    override fun etag(appId: String, atenaId: String): String? = synchronized(lock) {
        val stream = readFile(streamFile(appId, atenaId)) ?: return@synchronized null
        "\"${stream.revision}-${digest(stream)}\""
    }

    override fun exists(appId: String, atenaId: String): Boolean = synchronized(lock) {
        Files.isRegularFile(streamFile(appId, atenaId))
    }

    override fun push(appId: String, atenaId: String, request: AppStreamPushRequest): PushOutcome {
        if (!Identifiers.contract(request.contract)) return PushOutcome.Invalid
        val encoded = request.data?.toString()
        if (encoded != null && encoded.toByteArray(Charsets.UTF_8).size > maxSnapshotBytes) {
            return PushOutcome.TooLarge
        }
        return synchronized(lock) {
            val current = readFile(streamFile(appId, atenaId))
            if (!request.force && current != null && current.contract.isNotEmpty() &&
                current.contract != request.contract
            ) {
                return@synchronized PushOutcome.Conflict(
                    "contract mismatch: stored ${current.contract}, sent ${request.contract}", current
                )
            }
            if (!request.force && request.baseRevision != null && current != null &&
                current.revision != request.baseRevision
            ) {
                return@synchronized PushOutcome.Conflict(
                    "revision mismatch: stored ${current.revision}, based on ${request.baseRevision}", current
                )
            }
            val updatedAt = request.updatedAt.coerceAtLeast(0L)
            val origin = request.originDeviceId.trim().take(128).ifEmpty { deviceId() }
            val securityCheck = com.openappslabs.atena.sdk.security.StreamSecurity.check(current, request)
            when (securityCheck) {
                com.openappslabs.atena.sdk.security.StreamSecurityCheck.OK -> Unit
                com.openappslabs.atena.sdk.security.StreamSecurityCheck.INVALID_SECURE_ENVELOPE ->
                    return@synchronized PushOutcome.InvalidSecureEnvelope
                com.openappslabs.atena.sdk.security.StreamSecurityCheck.DOWNGRADE_REJECTED ->
                    return@synchronized if (current != null) {
                        PushOutcome.Conflict("security downgrade rejected", current)
                    } else {
                        PushOutcome.InvalidSecureEnvelope
                    }
            }
            if (current != null && !request.force &&
                !streamWins(updatedAt, origin, current.updatedAt, current.originDeviceId)
            ) {
                return@synchronized PushOutcome.Ignored(current)
            }
            write(
                appId = appId,
                atenaId = atenaId,
                contract = request.contract,
                revision = (current?.revision ?: 0L) + 1,
                updatedAt = updatedAt,
                origin = origin,
                deleted = false,
                data = request.data,
                securityProfile = request.securityProfile,
                securityVersion = request.securityVersion
            )
            PushOutcome.Applied(readFile(streamFile(appId, atenaId))!!)
        }
    }

    override fun delete(appId: String, atenaId: String, version: Long?): AppStreamDto? = synchronized(lock) {
        val current = readFile(streamFile(appId, atenaId)) ?: return@synchronized null
        if (current.deleted) return@synchronized current
        val now = System.currentTimeMillis()
        write(
            appId = appId,
            atenaId = atenaId,
            contract = current.contract,
            revision = current.revision + 1,
            updatedAt = maxOf(version ?: 0L, now),
            origin = current.originDeviceId.ifEmpty { deviceId() },
            deleted = true,
            data = null,
            securityProfile = current.securityProfile,
            securityVersion = current.securityVersion
        )
        readFile(streamFile(appId, atenaId))
    }

    override fun applyRemote(remote: AppStreamDto): Boolean = synchronized(lock) {
        val current = readFile(streamFile(remote.appId, remote.atenaId))
        if (current != null &&
            !streamWins(remote.updatedAt, remote.originDeviceId, current.updatedAt, current.originDeviceId)
        ) {
            return@synchronized false
        }
        if (!remote.deleted) {
            val encoded = remote.data?.toString()
            if (encoded != null && encoded.toByteArray(Charsets.UTF_8).size > maxSnapshotBytes) return@synchronized false
            val securityCheck = com.openappslabs.atena.sdk.security.StreamSecurity.check(
                existingProfileRaw = current?.securityProfile,
                existingVersion = current?.securityVersion ?: 0,
                incomingProfileRaw = remote.securityProfile,
                incomingVersion = remote.securityVersion,
                data = remote.data
            )
            if (securityCheck != com.openappslabs.atena.sdk.security.StreamSecurityCheck.OK) {
                return@synchronized false
            }
        } else if (current != null) {
            // Tombstones carry no payload but cannot downgrade a secure stream's profile.
            if (current.securityProfile == com.openappslabs.atena.sdk.security.StreamSecurity.SECURE &&
                remote.securityProfile != com.openappslabs.atena.sdk.security.StreamSecurity.SECURE
            ) {
                return@synchronized false
            }
        }
        write(
            appId = remote.appId,
            atenaId = remote.atenaId,
            contract = remote.contract,
            revision = (current?.revision ?: 0L) + 1,
            updatedAt = remote.updatedAt,
            origin = remote.originDeviceId.ifEmpty { deviceId() },
            deleted = remote.deleted,
            data = if (remote.deleted) null else remote.data,
            securityProfile = if (remote.deleted) current?.securityProfile ?: remote.securityProfile else remote.securityProfile,
            securityVersion = if (remote.deleted) current?.securityVersion ?: remote.securityVersion else remote.securityVersion
        )
        log.debug(
            "app stream {}/{} pulled from {} (updatedAt={})",
            remote.appId, remote.atenaId, remote.originDeviceId, remote.updatedAt
        )
        true
    }

    // --- Blob metadata ---------------------------------------------------

    override fun listBlobs(appId: String, atenaId: String, includeDeleted: Boolean): List<AppBlobDto> =
        synchronized(lock) {
            blobIndex.values
                .filter { it.appId == appId && it.atenaId == atenaId }
                .filter { includeDeleted || !it.deleted }
                .sortedBy { it.name }
                .take(500)
        }

    override fun findBlob(appId: String, atenaId: String, name: String): AppBlobDto? = synchronized(lock) {
        blobIndex[key(appId, atenaId, name)]?.takeIf { !it.deleted }
    }

    override fun putBlob(
        appId: String,
        atenaId: String,
        name: String,
        hash: String,
        size: Long,
        contentType: String
    ): String? = synchronized(lock) {
        val id = key(appId, atenaId, name)
        val previous = blobIndex[id]
        val now = System.currentTimeMillis()
        blobIndex[id] = AppBlobDto(
            appId = appId,
            atenaId = atenaId,
            name = name,
            hash = hash,
            size = size,
            contentType = contentType,
            createdTime = previous?.createdTime?.takeIf { it > 0L } ?: now,
            updatedTime = now,
            deleted = false
        )
        saveBlobIndex()
        previous?.hash
    }

    override fun deleteBlob(appId: String, atenaId: String, name: String): String? = synchronized(lock) {
        val id = key(appId, atenaId, name)
        val current = blobIndex[id]?.takeIf { !it.deleted } ?: return@synchronized null
        blobIndex[id] = current.copy(deleted = true, updatedTime = System.currentTimeMillis())
        saveBlobIndex()
        current.hash
    }

    override fun referencedBlobHashes(): Set<String> = synchronized(lock) {
        blobIndex.values.filter { !it.deleted }.map { it.hash }.filter { it.isNotEmpty() }.toSet()
    }

    override fun blobReferenced(hash: String): Boolean = synchronized(lock) {
        blobIndex.values.any { !it.deleted && it.hash == hash }
    }

    // --- Files -----------------------------------------------------------

    private fun streamFile(appId: String, atenaId: String): Path =
        streamsDir.resolve(appId).resolve("$atenaId.json")

    private fun write(
        appId: String,
        atenaId: String,
        contract: String,
        revision: Long,
        updatedAt: Long,
        origin: String,
        deleted: Boolean,
        data: JsonElement?,
        securityProfile: String = "LEGACY",
        securityVersion: Int = 0
    ) {
        val file = streamFile(appId, atenaId)
        Files.createDirectories(file.parent)
        val dto = AppStreamDto(
            appId = appId,
            atenaId = atenaId,
            contract = contract,
            revision = revision,
            updatedAt = updatedAt,
            serverTime = System.currentTimeMillis(),
            originDeviceId = origin,
            deleted = deleted,
            data = if (deleted) null else data,
            securityProfile = securityProfile,
            securityVersion = securityVersion
        )
        val tmp = Files.createTempFile(file.parent, ".stream-", ".part")
        Files.write(tmp, json.encodeToString(AppStreamDto.serializer(), dto).toByteArray(Charsets.UTF_8))
        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun readFile(file: Path): AppStreamDto? {
        if (!Files.isRegularFile(file)) return null
        return runCatching {
            json.decodeFromString(AppStreamDto.serializer(), Files.readString(file, Charsets.UTF_8))
        }.onFailure { log.debug("unreadable stream {}: {}", file, it.message) }.getOrNull()
    }

    private fun digest(stream: AppStreamDto): String =
        sha256Hex(stream.data?.toString() ?: "")

    private fun AppStreamDto.toSummary(): AppStreamSummaryDto = AppStreamSummaryDto(
        appId = appId,
        atenaId = atenaId,
        contract = contract,
        revision = revision,
        updatedAt = updatedAt,
        sizeBytes = data?.toString()?.toByteArray(Charsets.UTF_8)?.size?.toLong() ?: 0L,
        originDeviceId = originDeviceId,
        deleted = deleted,
        serverTime = serverTime,
        securityProfile = securityProfile,
        securityVersion = securityVersion
    )

    private fun key(appId: String, atenaId: String, name: String): String = "$appId\u0000$atenaId\u0000$name"

    private fun loadBlobIndex() {
        if (!Files.isRegularFile(indexFile)) return
        runCatching {
            val dto = json.decodeFromString(AppBlobListResponse.serializer(), Files.readString(indexFile, Charsets.UTF_8))
            dto.blobs.forEach { blobIndex[key(it.appId, it.atenaId, it.name)] = it }
        }.onFailure { log.warn("unreadable blob index at {}: {}", indexFile, it.message) }
    }

    private fun saveBlobIndex() {
        runCatching {
            val dto = AppBlobListResponse(blobs = blobIndex.values.toList())
            val tmp = Files.createTempFile(indexFile.parent, ".index-", ".part")
            Files.write(tmp, json.encodeToString(AppBlobListResponse.serializer(), dto).toByteArray(Charsets.UTF_8))
            Files.move(tmp, indexFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }.onFailure { log.warn("could not write blob index {}: {}", indexFile, it.message) }
    }

    companion object {
        const val DEFAULT_MAX_SNAPSHOT_BYTES = 8L * 1024 * 1024
    }
}
