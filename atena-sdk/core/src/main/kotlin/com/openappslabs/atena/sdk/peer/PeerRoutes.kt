/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.peer

import com.openappslabs.atena.sdk.Identifiers
import com.openappslabs.atena.sdk.model.AppBlobDto
import com.openappslabs.atena.sdk.model.AppBlobListResponse
import com.openappslabs.atena.sdk.model.AppStreamConflictResponse
import com.openappslabs.atena.sdk.model.AppStreamListResponse
import com.openappslabs.atena.sdk.model.AppStreamPushRequest
import com.openappslabs.atena.sdk.model.ErrorResponse
import com.openappslabs.atena.sdk.store.AppStreams
import com.openappslabs.atena.sdk.store.BlobBytes
import com.openappslabs.atena.sdk.store.PushOutcome
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.utils.io.toByteArray

/** What one request moved, for the app's status screen. */
data class AppStreamActivity(
    val appId: String,
    val atenaId: String,
    val pushed: Int,
    val pulled: Int
)

/**
 * `/v1/apps/…` — the universal streams of Atena Protocol v1.
 *
 * The hub registers the same contract under `/api/v1/apps/…`; the daemon and
 * the embedded server register this one, so an app client works against any
 * method by changing only the base URL.
 *
 * Authorization is a caller-supplied [tokenValidator]: the daemon has one
 * pairing token, the hub has an account token, an embedded app has its own
 * pairing secret. The routes do not care which.
 */
fun Route.atenaAppStreamRoutes(
    prefix: String,
    store: AppStreams,
    blobs: BlobBytes,
    tokenValidator: (String?) -> Boolean,
    maxBlobBytes: Long = DEFAULT_MAX_BLOB_BYTES,
    maxSnapshotBytes: Long = DEFAULT_MAX_SNAPSHOT_BYTES,
    onActivity: ((AppStreamActivity) -> Unit)? = null
) {
    route(prefix) {

        /** What this device replicates, for the GUI and for peer negotiation. */
        get {
            if (!authorize(call, tokenValidator)) return@get
            call.respond(AppStreamListResponse(streams = store.list()))
        }

        get("/{appId}/{atenaId}") {
            if (!authorize(call, tokenValidator)) return@get
            val appId = call.parameters["appId"].orEmpty()
            val atenaId = call.parameters["atenaId"].orEmpty()
            if (!call.validIdentity(appId, atenaId)) return@get

            val etag = store.etag(appId, atenaId)
            if (etag == null) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("stream not found"))
                return@get
            }
            call.response.header(HttpHeaders.ETag, etag)
            call.response.header(HttpHeaders.CacheControl, "no-store")
            if (call.request.header(HttpHeaders.IfNoneMatch)?.contains(etag.removeSurrounding("\"")) == true) {
                call.respond(HttpStatusCode.NotModified)
                return@get
            }
            call.respond(store.read(appId, atenaId)!!)
        }

        post("/{appId}/{atenaId}") {
            if (!authorize(call, tokenValidator)) return@post
            val appId = call.parameters["appId"].orEmpty()
            val atenaId = call.parameters["atenaId"].orEmpty()
            if (!call.validIdentity(appId, atenaId)) return@post

            val body = call.receive<AppStreamPushRequest>()
            if (body.data == null) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("data is required"))
                return@post
            }
            val bytes = body.data.toString().toByteArray(Charsets.UTF_8).size
            if (bytes > maxSnapshotBytes) {
                call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse("snapshot too large"))
                return@post
            }
            when (val result = store.push(appId, atenaId, body)) {
                is PushOutcome.Applied -> {
                    onActivity?.invoke(AppStreamActivity(appId, atenaId, pushed = 1, pulled = 0))
                    call.respond(result.stream)
                }
                is PushOutcome.Ignored -> {
                    onActivity?.invoke(AppStreamActivity(appId, atenaId, pushed = 0, pulled = 1))
                    call.respond(result.stream)
                }
                is PushOutcome.Conflict -> call.respond(
                    HttpStatusCode.Conflict,
                    AppStreamConflictResponse(error = result.reason, snapshot = result.stream)
                )
                PushOutcome.TooLarge ->
                    call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse("snapshot too large"))
                PushOutcome.Invalid ->
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid contract"))
                PushOutcome.InvalidSecureEnvelope ->
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid secure envelope"))
            }
        }

        delete("/{appId}/{atenaId}") {
            if (!authorize(call, tokenValidator)) return@delete
            val appId = call.parameters["appId"].orEmpty()
            val atenaId = call.parameters["atenaId"].orEmpty()
            if (!call.validIdentity(appId, atenaId)) return@delete
            val version = call.request.queryParameters["updatedAt"]?.toLongOrNull()
            val removed = store.delete(appId, atenaId, version)
            if (removed == null) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("stream not found"))
                return@delete
            }
            onActivity?.invoke(AppStreamActivity(appId, atenaId, pushed = 1, pulled = 0))
            call.respond(removed)
        }

        route("/{appId}/{atenaId}/blobs") {

            get {
                if (!authorize(call, tokenValidator)) return@get
                val appId = call.parameters["appId"].orEmpty()
                val atenaId = call.parameters["atenaId"].orEmpty()
                if (!call.validIdentity(appId, atenaId)) return@get
                val includeDeleted = call.request.queryParameters["includeDeleted"] == "1"
                call.respond(
                    AppBlobListResponse(
                        appId = appId,
                        atenaId = atenaId,
                        blobs = store.listBlobs(appId, atenaId, includeDeleted)
                    )
                )
            }

            put("/{name}") {
                if (!authorize(call, tokenValidator)) return@put
                val appId = call.parameters["appId"].orEmpty()
                val atenaId = call.parameters["atenaId"].orEmpty()
                val name = call.parameters["name"].orEmpty()
                if (!call.validIdentity(appId, atenaId)) return@put
                if (!Identifiers.blobName(name)) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid file name"))
                    return@put
                }
                if (!store.exists(appId, atenaId)) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("stream not found"))
                    return@put
                }
                val bytes = call.receiveChannel().toByteArray()
                if (bytes.isEmpty()) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("empty body"))
                    return@put
                }
                if (bytes.size > maxBlobBytes) {
                    call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse("file too large"))
                    return@put
                }
                val stored = blobs.put(bytes)
                if (stored.isFailure) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(stored.exceptionOrNull()?.message ?: "blob rejected")
                    )
                    return@put
                }
                val hash = stored.getOrThrow()
                val contentType = call.request.header(HttpHeaders.ContentType)
                    ?.take(128)
                    ?.takeIf { runCatching { ContentType.parse(it) }.isSuccess }
                    ?: "application/octet-stream"
                val previous = store.putBlob(appId, atenaId, name, hash, bytes.size.toLong(), contentType)
                if (previous != null && previous != hash && !store.blobReferenced(previous)) {
                    blobs.remove(previous)
                }
                blobs.collect(referenced = store.referencedBlobHashes())
                val now = System.currentTimeMillis()
                call.respond(
                    AppBlobDto(
                        appId = appId,
                        atenaId = atenaId,
                        name = name,
                        hash = hash,
                        size = bytes.size.toLong(),
                        contentType = contentType,
                        createdTime = now,
                        updatedTime = now
                    )
                )
            }

            get("/{name}") {
                if (!authorize(call, tokenValidator)) return@get
                val appId = call.parameters["appId"].orEmpty()
                val atenaId = call.parameters["atenaId"].orEmpty()
                val name = call.parameters["name"].orEmpty()
                if (!call.validIdentity(appId, atenaId)) return@get
                val blob = store.findBlob(appId, atenaId, name)
                if (blob == null) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("file not found"))
                    return@get
                }
                val bytes = blobs.read(blob.hash)
                if (bytes == null) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("file content missing"))
                    return@get
                }
                call.response.header(HttpHeaders.ETag, "\"${blob.hash}\"")
                call.response.header(HttpHeaders.CacheControl, "no-store")
                if (call.request.header(HttpHeaders.IfNoneMatch)?.contains(blob.hash) == true) {
                    call.respond(HttpStatusCode.NotModified)
                    return@get
                }
                call.respondBytes(bytes, ContentType.parse(blob.contentType))
            }

            head("/{name}") {
                if (!authorize(call, tokenValidator)) return@head
                val appId = call.parameters["appId"].orEmpty()
                val atenaId = call.parameters["atenaId"].orEmpty()
                val name = call.parameters["name"].orEmpty()
                if (!call.validIdentity(appId, atenaId)) return@head
                val blob = store.findBlob(appId, atenaId, name)
                if (blob == null) {
                    call.respond(HttpStatusCode.NotFound)
                    return@head
                }
                call.response.header(HttpHeaders.ETag, "\"${blob.hash}\"")
                call.response.header(HttpHeaders.ContentLength, blob.size.toString())
                call.response.header(HttpHeaders.ContentType, blob.contentType)
                call.respond(HttpStatusCode.OK)
            }

            delete("/{name}") {
                if (!authorize(call, tokenValidator)) return@delete
                val appId = call.parameters["appId"].orEmpty()
                val atenaId = call.parameters["atenaId"].orEmpty()
                val name = call.parameters["name"].orEmpty()
                if (!call.validIdentity(appId, atenaId)) return@delete
                val hash = store.deleteBlob(appId, atenaId, name)
                if (hash == null) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("file not found"))
                    return@delete
                }
                if (!store.blobReferenced(hash)) blobs.remove(hash)
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

private suspend fun authorize(call: ApplicationCall, validator: (String?) -> Boolean): Boolean {
    val token = call.request.header(HttpHeaders.Authorization)
        ?.removePrefix("Bearer ")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
    if (validator(token)) return true
    call.respond(HttpStatusCode.Unauthorized, ErrorResponse("unauthorized"))
    return false
}

private suspend fun ApplicationCall.validIdentity(appId: String, atenaId: String): Boolean {
    val problem = when {
        !Identifiers.appId(appId) -> "invalid app_id"
        !Identifiers.atenaId(atenaId) -> "invalid atena_id"
        else -> null
    }
    if (problem != null) {
        respond(HttpStatusCode.BadRequest, ErrorResponse(problem))
        return false
    }
    return true
}

const val DEFAULT_MAX_BLOB_BYTES = 256L * 1024 * 1024
const val DEFAULT_MAX_SNAPSHOT_BYTES = 8L * 1024 * 1024
