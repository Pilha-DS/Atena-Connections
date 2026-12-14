/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.store

import com.openappslabs.atena.sdk.model.AppBlobDto
import com.openappslabs.atena.sdk.model.AppStreamDto
import com.openappslabs.atena.sdk.model.AppStreamPushRequest
import com.openappslabs.atena.sdk.model.AppStreamSummaryDto

/**
 * A local replica of the universal streams.
 *
 * This is the seam between the SDK and the storage each side already has:
 * embedded mode uses [FileStreamStore]; the daemon and the hub wrap their
 * SQLite tables in an adapter with exactly this contract.
 *
 * Every implementation applies the same convergence rule ([com.openappslabs.atena.sdk.streamWins]),
 * so a replica filled from any method can be read by all the others.
 */
interface AppStreams {

    fun list(limit: Int = 500): List<AppStreamSummaryDto>

    fun read(appId: String, atenaId: String): AppStreamDto?

    fun etag(appId: String, atenaId: String): String?

    fun exists(appId: String, atenaId: String): Boolean

    /** A local app pushed a snapshot: newest app clock wins. */
    fun push(appId: String, atenaId: String, request: AppStreamPushRequest): PushOutcome

    /** Tombstone; a later, newer push resurrects the stream. */
    fun delete(appId: String, atenaId: String, version: Long? = null): AppStreamDto?

    /**
     * Applies a snapshot pulled from a peer when the peer's clock wins.
     * Returns `true` when the local replica changed. A pull never invents a
     * new clock, so it cannot trigger another round by itself.
     */
    fun applyRemote(remote: AppStreamDto): Boolean

    // --- Blob metadata (the bytes live in [BlobBytes]) --------------------

    fun listBlobs(appId: String, atenaId: String, includeDeleted: Boolean = false): List<AppBlobDto>

    fun findBlob(appId: String, atenaId: String, name: String): AppBlobDto?

    /** Upserts the metadata; returns the hash it replaced, if any. */
    fun putBlob(
        appId: String,
        atenaId: String,
        name: String,
        hash: String,
        size: Long,
        contentType: String
    ): String?

    /** Marks the blob deleted; returns its hash so the bytes can be collected. */
    fun deleteBlob(appId: String, atenaId: String, name: String): String?

    /** Hashes still referenced by a live name. */
    fun referencedBlobHashes(): Set<String>

    fun blobReferenced(hash: String): Boolean
}

/**
 * Content-addressed bytes: the file name is the SHA-256 of the content, so the
 * same payload costs one copy on disk and nothing on the wire. Nothing here
 * interprets the bytes.
 */
interface BlobBytes {

    /** Stores [bytes]; [expectedHash] is verified when given. */
    fun put(bytes: ByteArray, expectedHash: String = ""): Result<String>

    fun read(hash: String): ByteArray?

    fun exists(hash: String): Boolean

    /** Drops the bytes of [hash]; the caller already checked no name uses it. */
    fun remove(hash: String)

    /** Drops least-recently-used blobs until the store fits its budget. */
    fun collect(referenced: Set<String> = emptySet())

    fun size(hash: String): Long
}

sealed interface PushOutcome {
    data class Applied(val stream: AppStreamDto) : PushOutcome
    data class Ignored(val stream: AppStreamDto) : PushOutcome
    data class Conflict(val reason: String, val stream: AppStreamDto) : PushOutcome
    data object TooLarge : PushOutcome
    data object Invalid : PushOutcome

    /** Profile says SECURE but the payload is not a structurally valid v2 envelope. */
    data object InvalidSecureEnvelope : PushOutcome
}
