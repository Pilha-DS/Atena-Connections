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

/** One universal stream an app explicitly asked the SDK to manage. */
data class StreamKey(val appId: String, val atenaId: String)

/**
 * Restricts an [AppStreams] to the streams an app registered. This keeps the
 * SDK from reading or replicating other applications' streams when they share
 * the same underlying replica root.
 */
class ScopedStreams(
    private val delegate: AppStreams,
    private val scope: Set<StreamKey>
) : AppStreams {

    private fun allows(appId: String, atenaId: String): Boolean =
        scope.isEmpty() || StreamKey(appId, atenaId) in scope

    override fun list(limit: Int): List<AppStreamSummaryDto> =
        delegate.list(limit).filter { allows(it.appId, it.atenaId) }.take(limit)

    override fun read(appId: String, atenaId: String): AppStreamDto? =
        if (allows(appId, atenaId)) delegate.read(appId, atenaId) else null

    override fun etag(appId: String, atenaId: String): String? =
        if (allows(appId, atenaId)) delegate.etag(appId, atenaId) else null

    override fun exists(appId: String, atenaId: String): Boolean =
        allows(appId, atenaId) && delegate.exists(appId, atenaId)

    override fun push(appId: String, atenaId: String, request: AppStreamPushRequest): PushOutcome =
        if (allows(appId, atenaId)) {
            delegate.push(appId, atenaId, request)
        } else {
            PushOutcome.Invalid
        }

    override fun delete(appId: String, atenaId: String, version: Long?): AppStreamDto? =
        if (allows(appId, atenaId)) delegate.delete(appId, atenaId, version) else null

    override fun applyRemote(remote: AppStreamDto): Boolean =
        if (allows(remote.appId, remote.atenaId)) delegate.applyRemote(remote) else false

    override fun listBlobs(appId: String, atenaId: String, includeDeleted: Boolean): List<AppBlobDto> =
        if (allows(appId, atenaId)) delegate.listBlobs(appId, atenaId, includeDeleted) else emptyList()

    override fun findBlob(appId: String, atenaId: String, name: String): AppBlobDto? =
        if (allows(appId, atenaId)) delegate.findBlob(appId, atenaId, name) else null

    override fun putBlob(
        appId: String,
        atenaId: String,
        name: String,
        hash: String,
        size: Long,
        contentType: String
    ): String? = if (allows(appId, atenaId)) {
        delegate.putBlob(appId, atenaId, name, hash, size, contentType)
    } else {
        null
    }

    override fun deleteBlob(appId: String, atenaId: String, name: String): String? =
        if (allows(appId, atenaId)) delegate.deleteBlob(appId, atenaId, name) else null

    override fun referencedBlobHashes(): Set<String> =
        scope.flatMap { key -> delegate.listBlobs(key.appId, key.atenaId, includeDeleted = true) }
            .map { it.hash }
            .filter { it.isNotEmpty() }
            .toSet()
            .ifEmpty { if (scope.isEmpty()) delegate.referencedBlobHashes() else emptySet() }

    override fun blobReferenced(hash: String): Boolean = synchronized(this) {
        val visible = referencedBlobHashes()
        if (scope.isEmpty()) delegate.blobReferenced(hash) else hash in visible
    }
}
