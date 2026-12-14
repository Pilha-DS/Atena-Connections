/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.security

import com.openappslabs.atena.sdk.conflict.ConflictAwareStreams
import com.openappslabs.atena.sdk.model.AppBlobDto
import com.openappslabs.atena.sdk.model.AppStreamDto
import com.openappslabs.atena.sdk.model.AppStreamPushRequest
import com.openappslabs.atena.sdk.model.AppStreamSummaryDto
import com.openappslabs.atena.sdk.store.AppStreams
import com.openappslabs.atena.sdk.store.PushOutcome
import com.openappslabs.atena.security.AtenaSecurityException
import com.openappslabs.atena.security.Encoding
import com.openappslabs.atena.security.RevocationRecord
import java.util.concurrent.ConcurrentHashMap

/**
 * Transparent envelope layer below the conflict engine. Plaintext conflict
 * documents are sealed before hitting the raw replica and opened on read, so
 * conflict resolution, merging and app snapshots keep operating on plaintext
 * while the replica and the wire only see envelope v2 for SECURE streams.
 */
class SecureStreams(
    private val raw: AppStreams,
    private val manager: SdkSecurityManager,
    private val clock: () -> Long
) : AppStreams {

    private val migrating = ConcurrentHashMap.newKeySet<String>()
    private val forcedSecure = ConcurrentHashMap.newKeySet<String>()

    private fun key(appId: String, atenaId: String): String = "$appId/$atenaId"

    fun beginMigration(appId: String, atenaId: String): Boolean = synchronized(this) {
        val current = raw.read(appId, atenaId) ?: return@synchronized false
        if (current.securityProfile == StreamSecurity.SECURE) return@synchronized false
        migrating.add(key(appId, atenaId))
        true
    }

    /** Rollback before the first secure write; SECURE is terminal. */
    fun rollbackMigration(appId: String, atenaId: String): Boolean = synchronized(this) {
        val current = raw.read(appId, atenaId) ?: return@synchronized false
        if (current.securityProfile == StreamSecurity.SECURE) return@synchronized false
        val k = key(appId, atenaId)
        migrating.remove(k)
        forcedSecure.remove(k)
        true
    }

    /** Seals the current snapshot, writes SECURE and verifies read-back before confirming. */
    fun completeMigration(appId: String, atenaId: String): Boolean = synchronized(this) {
        val current = raw.read(appId, atenaId) ?: return@synchronized false
        if (current.securityProfile == StreamSecurity.SECURE) {
            val k = key(appId, atenaId)
            migrating.remove(k)
            forcedSecure.add(k)
            return@synchronized true
        }
        val original = current.data ?: return@synchronized false
        val now = clock()
        val updatedAt = maxOf(now, current.updatedAt + 1L)
        val revision = current.revision + 1L
        val sealed = manager.sealSnapshot(
            appId = appId,
            atenaId = atenaId,
            contract = current.contract,
            data = original,
            updatedAt = updatedAt,
            revision = revision,
            operationId = "migrate:$appId/$atenaId:$revision",
            now = now
        )
        val outcome = raw.push(
            appId,
            atenaId,
            AppStreamPushRequest(
                contract = current.contract,
                updatedAt = updatedAt,
                originDeviceId = current.originDeviceId.ifBlank { manager.deviceId },
                force = true,
                data = sealed,
                operationId = "migrate:$appId/$atenaId:$revision",
                securityProfile = StreamSecurity.SECURE,
                securityVersion = StreamSecurity.ENVELOPE_VERSION
            )
        )
        if (outcome !is PushOutcome.Applied) return@synchronized false
        val stored = raw.read(appId, atenaId)
        val verified = stored?.data != null &&
            manager.openSnapshot(appId, atenaId, current.contract, stored.data, now).toString() == original.toString()
        if (!verified) throw AtenaSecurityException("migration verification failed")
        val k = key(appId, atenaId)
        migrating.remove(k)
        forcedSecure.add(k)
        true
    }

    fun profileOf(appId: String, atenaId: String): String {
        val current = raw.read(appId, atenaId) ?: return StreamSecurity.LEGACY
        return if (current.securityProfile == StreamSecurity.SECURE) {
            StreamSecurity.SECURE
        } else if (key(appId, atenaId) in migrating) {
            StreamSecurity.MIGRATING
        } else {
            StreamSecurity.LEGACY
        }
    }

    fun markSecure(appId: String, atenaId: String) {
        forcedSecure.add(key(appId, atenaId))
        migrating.remove(key(appId, atenaId))
    }

    private fun open(stream: AppStreamDto): AppStreamDto {
        if (stream.securityProfile != StreamSecurity.SECURE || stream.deleted || stream.data == null) return stream
        val plain = manager.openSnapshot(stream.appId, stream.atenaId, stream.contract, stream.data, clock())
        return stream.copy(
            data = plain,
            securityProfile = StreamSecurity.SECURE,
            securityVersion = StreamSecurity.ENVELOPE_VERSION
        )
    }

    private fun openOutcome(outcome: PushOutcome): PushOutcome = when (outcome) {
        is PushOutcome.Applied -> PushOutcome.Applied(open(outcome.stream))
        is PushOutcome.Ignored -> PushOutcome.Ignored(open(outcome.stream))
        is PushOutcome.Conflict -> PushOutcome.Conflict(outcome.reason, open(outcome.stream))
        PushOutcome.TooLarge -> PushOutcome.TooLarge
        PushOutcome.Invalid -> PushOutcome.Invalid
        PushOutcome.InvalidSecureEnvelope -> PushOutcome.InvalidSecureEnvelope
    }

    override fun list(limit: Int): List<AppStreamSummaryDto> = raw.list(limit).map { summary ->
        if (summary.securityProfile == StreamSecurity.SECURE) summary
        else if (key(summary.appId, summary.atenaId) in migrating) {
            summary.copy(securityProfile = StreamSecurity.MIGRATING, securityVersion = 0)
        } else summary
    }

    override fun read(appId: String, atenaId: String): AppStreamDto? {
        val current = raw.read(appId, atenaId) ?: return null
        val opened = open(current)
        if (opened.securityProfile != StreamSecurity.SECURE && key(appId, atenaId) in migrating) {
            return opened.copy(securityProfile = StreamSecurity.MIGRATING, securityVersion = 0)
        }
        return opened
    }

    override fun etag(appId: String, atenaId: String): String? = raw.etag(appId, atenaId)

    override fun exists(appId: String, atenaId: String): Boolean = raw.exists(appId, atenaId)

    override fun push(appId: String, atenaId: String, request: AppStreamPushRequest): PushOutcome = synchronized(this) {
        val current = raw.read(appId, atenaId)
        val k = key(appId, atenaId)
        val shouldSeal = current?.securityProfile == StreamSecurity.SECURE ||
            current == null ||
            k in forcedSecure
        if (!shouldSeal) {
            val plainRequest = if (k in migrating) {
                request.copy(securityProfile = StreamSecurity.MIGRATING, securityVersion = 0)
            } else {
                request
            }
            return@synchronized raw.push(appId, atenaId, plainRequest)
        }
        val data = request.data
        if (data == null) {
            // Preserve the profile/version on payload-less local edge cases.
            return@synchronized openOutcome(
                raw.push(
                    appId,
                    atenaId,
                    request.copy(
                        securityProfile = current?.securityProfile ?: StreamSecurity.SECURE,
                        securityVersion = current?.securityVersion ?: StreamSecurity.ENVELOPE_VERSION
                    )
                )
            )
        }
        val now = clock()
        val revision = (current?.revision ?: 0L) + 1L
        val sealed = manager.sealSnapshot(
            appId = appId,
            atenaId = atenaId,
            contract = request.contract,
            data = data,
            updatedAt = request.updatedAt,
            revision = revision,
            operationId = request.operationId,
            now = now
        )
        val outcome = raw.push(
            appId,
            atenaId,
            request.copy(
                data = sealed,
                securityProfile = StreamSecurity.SECURE,
                securityVersion = StreamSecurity.ENVELOPE_VERSION
            )
        )
        openOutcome(outcome)
    }

    override fun delete(appId: String, atenaId: String, version: Long?): AppStreamDto? = synchronized(this) {
        val current = raw.read(appId, atenaId) ?: return@synchronized null
        if (current.securityProfile == StreamSecurity.SECURE) {
            // Logical tombstones go through push; a raw physical delete keeps the profile metadata.
            val tombstone = raw.delete(appId, atenaId, version) ?: return@synchronized null
            return@synchronized tombstone.copy(
                securityProfile = StreamSecurity.SECURE,
                securityVersion = StreamSecurity.ENVELOPE_VERSION
            )
        }
        raw.delete(appId, atenaId, version)
    }

    override fun applyRemote(remote: AppStreamDto): Boolean = synchronized(this) {
        val current = raw.read(remote.appId, remote.atenaId)
        if (remote.deleted) {
            if (current?.securityProfile == StreamSecurity.SECURE &&
                remote.securityProfile != StreamSecurity.SECURE
            ) {
                return@synchronized false
            }
            return@synchronized raw.applyRemote(remote)
        }
        if (remote.securityProfile == StreamSecurity.SECURE) {
            val plain = remote.data ?: return@synchronized false
            val now = clock()
            val sealed = manager.sealSnapshot(
                appId = remote.appId,
                atenaId = remote.atenaId,
                contract = remote.contract,
                data = plain,
                updatedAt = remote.updatedAt,
                revision = (current?.revision ?: 0L) + 1L,
                operationId = "",
                now = now
            )
            forcedSecure.add(key(remote.appId, remote.atenaId))
            migrating.remove(key(remote.appId, remote.atenaId))
            return@synchronized raw.applyRemote(
                remote.copy(
                    data = sealed,
                    securityProfile = StreamSecurity.SECURE,
                    securityVersion = StreamSecurity.ENVELOPE_VERSION
                )
            )
        }
        if (current?.securityProfile == StreamSecurity.SECURE) return@synchronized false
        raw.applyRemote(remote)
    }

    override fun listBlobs(appId: String, atenaId: String, includeDeleted: Boolean): List<AppBlobDto> =
        raw.listBlobs(appId, atenaId, includeDeleted)

    override fun findBlob(appId: String, atenaId: String, name: String): AppBlobDto? =
        raw.findBlob(appId, atenaId, name)

    override fun putBlob(
        appId: String,
        atenaId: String,
        name: String,
        hash: String,
        size: Long,
        contentType: String
    ): String? = raw.putBlob(appId, atenaId, name, hash, size, contentType)

    override fun deleteBlob(appId: String, atenaId: String, name: String): String? =
        raw.deleteBlob(appId, atenaId, name)

    override fun referencedBlobHashes(): Set<String> = raw.referencedBlobHashes()

    override fun blobReferenced(hash: String): Boolean = raw.blobReferenced(hash)
}

/**
 * Transport view of the replica. Outbound reads return the stored ciphertext
 * envelope; inbound snapshots are verified/opened before the conflict engine
 * merges their plaintext document.
 */
class WireStreams(
    private val raw: AppStreams,
    private val delegate: ConflictAwareStreams,
    private val secure: SecureStreams,
    private val manager: SdkSecurityManager,
    private val clock: () -> Long
) : AppStreams {

    private val lock = Any()

    override fun list(limit: Int): List<AppStreamSummaryDto> = raw.list(limit)

    override fun read(appId: String, atenaId: String): AppStreamDto? = raw.read(appId, atenaId)

    override fun etag(appId: String, atenaId: String): String? = raw.etag(appId, atenaId)

    override fun exists(appId: String, atenaId: String): Boolean = raw.exists(appId, atenaId)

    /** Remote HTTP push (embedded peer server) arrives as envelope v2 when SECURE. */
    override fun push(appId: String, atenaId: String, request: AppStreamPushRequest): PushOutcome = synchronized(lock) {
        val current = raw.read(appId, atenaId)
        val check = StreamSecurity.check(current, request)
        if (check != StreamSecurityCheck.OK) {
            val message = StreamSecurity.errorMessage(check) ?: "invalid secure envelope"
            return@synchronized if (current != null) {
                PushOutcome.Conflict(message, current)
            } else {
                PushOutcome.Invalid
            }
        }
        if (request.securityProfile != StreamSecurity.SECURE) {
            return@synchronized delegate.push(appId, atenaId, request)
        }
        val data = request.data ?: return@synchronized PushOutcome.Invalid
        val plain = try {
            manager.openSnapshot(appId, atenaId, request.contract, data, clock())
        } catch (_: AtenaSecurityException) {
            return@synchronized PushOutcome.Invalid
        }
        secure.markSecure(appId, atenaId)
        val outcome = delegate.push(
            appId,
            atenaId,
            request.copy(
                data = plain,
                securityProfile = StreamSecurity.SECURE,
                securityVersion = StreamSecurity.ENVELOPE_VERSION
            )
        )
        val wireStream = raw.read(appId, atenaId)
        if (wireStream == null) return@synchronized outcome
        when (outcome) {
            is PushOutcome.Applied -> PushOutcome.Applied(wireStream)
            is PushOutcome.Ignored -> PushOutcome.Ignored(wireStream)
            is PushOutcome.Conflict -> PushOutcome.Conflict(outcome.reason, wireStream)
            PushOutcome.TooLarge -> PushOutcome.TooLarge
            PushOutcome.Invalid -> PushOutcome.Invalid
            PushOutcome.InvalidSecureEnvelope -> PushOutcome.InvalidSecureEnvelope
        }
    }

    override fun delete(appId: String, atenaId: String, version: Long?): AppStreamDto? = synchronized(lock) {
        delegate.delete(appId, atenaId, version)
    }

    override fun applyRemote(remote: AppStreamDto): Boolean = synchronized(lock) {
        if (remote.deleted) return@synchronized delegate.applyRemote(remote)
        if (remote.securityProfile != StreamSecurity.SECURE) {
            // Server-side downgrade protection: a SECURE local stream never accepts legacy remote.
            val current = raw.read(remote.appId, remote.atenaId)
            if (current?.securityProfile == StreamSecurity.SECURE) return@synchronized false
            return@synchronized delegate.applyRemote(remote)
        }
        val data = remote.data ?: return@synchronized false
        val plain = try {
            manager.openSnapshot(remote.appId, remote.atenaId, remote.contract, data, clock())
        } catch (_: AtenaSecurityException) {
            return@synchronized false
        }
        secure.markSecure(remote.appId, remote.atenaId)
        delegate.applyRemote(
            remote.copy(
                data = plain,
                securityProfile = StreamSecurity.SECURE,
                securityVersion = StreamSecurity.ENVELOPE_VERSION
            )
        )
    }

    override fun listBlobs(appId: String, atenaId: String, includeDeleted: Boolean): List<AppBlobDto> =
        delegate.listBlobs(appId, atenaId, includeDeleted)

    override fun findBlob(appId: String, atenaId: String, name: String): AppBlobDto? =
        delegate.findBlob(appId, atenaId, name)

    override fun putBlob(
        appId: String,
        atenaId: String,
        name: String,
        hash: String,
        size: Long,
        contentType: String
    ): String? = delegate.putBlob(appId, atenaId, name, hash, size, contentType)

    override fun deleteBlob(appId: String, atenaId: String, name: String): String? =
        delegate.deleteBlob(appId, atenaId, name)

    override fun referencedBlobHashes(): Set<String> = delegate.referencedBlobHashes()

    override fun blobReferenced(hash: String): Boolean = delegate.blobReferenced(hash)
}
