/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.queue

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Lifecycle of one stream change as seen by the SDK. */
@Serializable
enum class DeliveryState {
    /** Accepted by the app and persisted locally; not confirmed remotely. */
    ACCEPTED,
    /** Delivered and durably acknowledged by at least one sync target. */
    DELIVERED,
    /** Blocked by network policy or an unavailable destination. */
    WAITING
}

@Serializable
data class DeliveryRecord(
    val id: String,
    val appId: String,
    val atenaId: String,
    val updatedAt: Long,
    val originDeviceId: String,
    val deleted: Boolean = false,
    val state: DeliveryState = DeliveryState.ACCEPTED,
    val attempts: Int = 0,
    val nextAttemptAt: Long = 0L,
    val lastError: String? = null,
    val acceptedAt: Long = 0L,
    val deliveredAt: Long = 0L,
    /** Destinations that already hold this exact version. */
    val confirmedBy: Set<String> = emptySet()
)

/** Raised when the journal cannot be written atomically to disk. */
class JournalPersistenceException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * Persistent journal that distinguishes "accepted locally" from "replicated
 * and durably acknowledged". It is the source of truth for pending changes
 * across app restarts, method switches and network outages.
 *
 * Writes are atomic (temp file + rename). The key is derived from content and
 * clock, so enqueuing the same snapshot twice is idempotent.
 */
class DeliveryJournal(path: Path) {

    private val log = LoggerFactory.getLogger(DeliveryJournal::class.java)
    private val file: Path = path
    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
        prettyPrint = true
    }
    private val records = linkedMapOf<String, DeliveryRecord>()

    init {
        runCatching {
            Files.createDirectories(file.toAbsolutePath().parent)
            if (Files.isRegularFile(file)) {
                val decoded = json.decodeFromString(
                    JournalFile.serializer(),
                    Files.readString(file, Charsets.UTF_8)
                )
                decoded.records.forEach { records[it.id] = it }
            }
        }.onFailure {
            log.warn("unreadable delivery journal at {}: {}", file, it.message)
        }
    }

    fun enqueue(
        appId: String,
        atenaId: String,
        updatedAt: Long,
        originDeviceId: String,
        deleted: Boolean = false,
        now: Long = System.currentTimeMillis()
    ): DeliveryRecord = synchronized(lock) {
        val id = key(appId, atenaId, updatedAt, originDeviceId)
        val existing = records[id]
        if (existing != null && existing.state != DeliveryState.WAITING) return@synchronized existing
        val record = DeliveryRecord(
            id = id,
            appId = appId,
            atenaId = atenaId,
            updatedAt = updatedAt,
            originDeviceId = originDeviceId,
            deleted = deleted,
            state = DeliveryState.ACCEPTED,
            acceptedAt = existing?.acceptedAt ?: now,
            attempts = existing?.attempts ?: 0,
            lastError = existing?.lastError,
            confirmedBy = existing?.confirmedBy.orEmpty()
        )
        records[id] = record
        if (!persistLocked()) {
            if (existing == null) records.remove(id) else records[id] = existing
            throw JournalPersistenceException("could not persist delivery record $id at $file")
        }
        record
    }

    /** A destination confirmed durable storage of this version. */
    fun markDelivered(
        id: String,
        destination: String,
        now: Long = System.currentTimeMillis()
    ): DeliveryRecord? = synchronized(lock) {
        val current = records[id] ?: return@synchronized null
        val updated = current.copy(
            state = DeliveryState.DELIVERED,
            deliveredAt = now,
            lastError = null,
            confirmedBy = current.confirmedBy + destination
        )
        records[id] = updated
        if (!persistLocked()) {
            records[id] = current
            throw JournalPersistenceException("could not persist delivery confirmation for $id")
        }
        updated
    }

    /** Keeps the record visible for a newer version of the same stream. */
    fun markWaiting(
        id: String,
        reason: String,
        now: Long = System.currentTimeMillis()
    ): DeliveryRecord? = synchronized(lock) {
        val current = records[id] ?: return@synchronized null
        val attempts = current.attempts + 1
        val updated = current.copy(
            state = DeliveryState.WAITING,
            attempts = attempts,
            nextAttemptAt = now + backoffMs(attempts),
            lastError = reason
        )
        records[id] = updated
        if (!persistLocked()) {
            records[id] = current
            throw JournalPersistenceException("could not persist waiting state for $id")
        }
        updated
    }

    /**
     * A failure that is not a network-policy wait (peer/hub unreachable). The
     * change remains accepted locally and is retried after the backoff.
     */
    fun markFailed(
        id: String,
        reason: String,
        now: Long = System.currentTimeMillis()
    ): DeliveryRecord? = synchronized(lock) {
        val current = records[id] ?: return@synchronized null
        val attempts = current.attempts + 1
        val updated = current.copy(
            attempts = attempts,
            nextAttemptAt = now + backoffMs(attempts),
            lastError = reason
        )
        records[id] = updated
        if (!persistLocked()) {
            records[id] = current
            throw JournalPersistenceException("could not persist failure state for $id")
        }
        updated
    }

    fun pending(now: Long = System.currentTimeMillis()): List<DeliveryRecord> = synchronized(lock) {
        records.values
            .filter { it.state != DeliveryState.DELIVERED && it.nextAttemptAt <= now }
            .sortedBy { it.acceptedAt }
    }

    fun allPending(): List<DeliveryRecord> = synchronized(lock) {
        records.values.filter { it.state != DeliveryState.DELIVERED }.sortedBy { it.acceptedAt }
    }

    fun waiting(): List<DeliveryRecord> = synchronized(lock) {
        records.values.filter { it.state == DeliveryState.WAITING }.sortedBy { it.acceptedAt }
    }

    fun get(id: String): DeliveryRecord? = synchronized(lock) { records[id] }

    fun remove(id: String): Boolean = synchronized(lock) {
        val previous = records.remove(id) ?: return@synchronized false
        if (!persistLocked()) {
            records[id] = previous
            throw JournalPersistenceException("could not persist removal of $id")
        }
        true
    }

    /** Drops delivered records for a stream older than [updatedAt]. */
    fun confirmStream(
        appId: String,
        atenaId: String,
        upToUpdatedAt: Long,
        destination: String,
        now: Long = System.currentTimeMillis()
    ): Int = synchronized(lock) {
        val snapshot = LinkedHashMap(records)
        var count = 0
        for ((id, record) in records.toList()) {
            if (record.appId != appId || record.atenaId != atenaId) continue
            if (record.updatedAt > upToUpdatedAt) continue
            if (record.state == DeliveryState.DELIVERED && destination in record.confirmedBy) continue
            records[id] = record.copy(
                state = DeliveryState.DELIVERED,
                deliveredAt = record.deliveredAt.takeIf { it > 0L } ?: now,
                lastError = null,
                confirmedBy = record.confirmedBy + destination
            )
            count++
        }
        if (count > 0 && !persistLocked()) {
            records.clear()
            records.putAll(snapshot)
            throw JournalPersistenceException("could not persist stream confirmation for $appId/$atenaId")
        }
        count
    }

    fun pruneDelivered(keepSince: Long): Int = synchronized(lock) {
        val snapshot = LinkedHashMap(records)
        val before = records.size
        records.entries.removeIf {
            it.value.state == DeliveryState.DELIVERED && it.value.deliveredAt in 1 until keepSince
        }
        val removed = before - records.size
        if (removed > 0 && !persistLocked()) {
            records.clear()
            records.putAll(snapshot)
            throw JournalPersistenceException("could not persist journal pruning")
        }
        removed
    }

    /**
     * Writes atomically (temp + rename). Returns false on any write failure so
     * callers can roll back their in-memory mutation instead of reporting a
     * persistence confirmation that never reached disk.
     */
    private fun persistLocked(): Boolean {
        var tmp: Path? = null
        return try {
            val parent = file.toAbsolutePath().parent
            Files.createDirectories(parent)
            tmp = Files.createTempFile(parent, ".journal-", ".part")
            val bytes = json.encodeToString(
                JournalFile.serializer(),
                JournalFile(records = records.values.toList())
            ).toByteArray(Charsets.UTF_8)
            java.nio.channels.FileChannel.open(
                tmp,
                java.nio.file.StandardOpenOption.WRITE,
                java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
            ).use { channel ->
                val buffer = java.nio.ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            true
        } catch (error: Exception) {
            runCatching { tmp?.let { Files.deleteIfExists(it) } }
            log.warn("could not write delivery journal at {}: {}", file, error.message)
            false
        }
    }

    private fun backoffMs(attempts: Int): Long {
        val base = 5_000L
        val cap = 120_000L
        var delay = base
        repeat((attempts - 1).coerceIn(0, 8)) {
            delay = (delay * 2).coerceAtMost(cap)
        }
        return delay.coerceAtMost(cap)
    }

    private fun key(appId: String, atenaId: String, updatedAt: Long, origin: String): String =
        "$appId/$atenaId@$updatedAt/$origin"

    @Serializable
    private data class JournalFile(
        val version: Int = 1,
        val records: List<DeliveryRecord> = emptyList()
    )
}
