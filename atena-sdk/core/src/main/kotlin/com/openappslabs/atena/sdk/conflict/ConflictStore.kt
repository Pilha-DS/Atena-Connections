/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.conflict

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

/** Durable sidecar of the conflict engine, isolated per `(app_id, atena_id)`. */
@Serializable
data class ConflictRecord(
    val appId: String,
    val atenaId: String,
    val contract: String = "",
    val document: ConflictDocument? = null,
    /** Bounded set of already applied local operation ids (idempotency). */
    val appliedOperationIds: List<String> = emptyList(),
    val policyVersion: Int = 1,
    val updatedAt: Long = 0L
)

class ConflictPersistenceException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Persistent storage of conflict metadata. Implementations must make [save]
 * durable before returning: the engine only confirms an operation after the
 * conflict record is written.
 */
interface ConflictStore {
    fun load(appId: String, atenaId: String): ConflictRecord?
    fun save(appId: String, atenaId: String, record: ConflictRecord)
    fun delete(appId: String, atenaId: String) {}
    fun list(): List<ConflictRecord>
}

/** Atomic JSON files under `<root>/<appId>/<atenaId>.json`. */
class FileConflictStore(private val root: Path) : ConflictStore {
    private val log = LoggerFactory.getLogger(FileConflictStore::class.java)
    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
    }

    init {
        Files.createDirectories(root)
    }

    override fun load(appId: String, atenaId: String): ConflictRecord? = synchronized(lock) {
        val file = fileFor(appId, atenaId)
        if (!Files.isRegularFile(file)) return@synchronized null
        runCatching {
            json.decodeFromString(ConflictRecord.serializer(), Files.readString(file, Charsets.UTF_8))
        }.onFailure { log.warn("unreadable conflict record {}: {}", file, it.message) }.getOrNull()
    }

    override fun save(appId: String, atenaId: String, record: ConflictRecord) {
        synchronized(lock) {
            val file = fileFor(appId, atenaId)
            try {
                Files.createDirectories(file.parent)
                val tmp = Files.createTempFile(file.parent, ".conflict-", ".part")
                val bytes = json.encodeToString(ConflictRecord.serializer(), record).toByteArray(Charsets.UTF_8)
                try {
                    FileChannel.open(
                        tmp,
                        StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING
                    ).use { channel ->
                        var buffer = java.nio.ByteBuffer.wrap(bytes)
                        while (buffer.hasRemaining()) channel.write(buffer)
                        channel.force(true)
                    }
                    Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    runCatching { Files.deleteIfExists(tmp) }
                }
            } catch (error: Throwable) {
                throw ConflictPersistenceException(
                    "could not persist conflict record for $appId/$atenaId: ${error.message}",
                    error
                )
            }
        }
    }

    override fun delete(appId: String, atenaId: String) {
        synchronized(lock) {
            runCatching { Files.deleteIfExists(fileFor(appId, atenaId)) }
        }
    }

    override fun list(): List<ConflictRecord> = synchronized(lock) {
        if (!Files.isDirectory(root)) return@synchronized emptyList()
        runCatching {
            Files.walk(root, 2).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.toString().endsWith(".json") }.toList()
            }.mapNotNull { file ->
                runCatching {
                    json.decodeFromString(ConflictRecord.serializer(), Files.readString(file, Charsets.UTF_8))
                }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    private fun fileFor(appId: String, atenaId: String): Path =
        root.resolve(appId).resolve("$atenaId.json")
}

/** In-memory implementation for tests and stores without a filesystem root. */
class InMemoryConflictStore : ConflictStore {
    private val records = ConcurrentHashMap<String, ConflictRecord>()
    private fun key(appId: String, atenaId: String) = "$appId\u0000$atenaId"

    override fun load(appId: String, atenaId: String): ConflictRecord? = records[key(appId, atenaId)]

    override fun save(appId: String, atenaId: String, record: ConflictRecord) {
        records[key(appId, atenaId)] = record
    }

    override fun delete(appId: String, atenaId: String) {
        records.remove(key(appId, atenaId))
    }

    override fun list(): List<ConflictRecord> = records.values.toList()
}
