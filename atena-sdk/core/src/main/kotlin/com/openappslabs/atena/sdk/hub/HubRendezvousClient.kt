/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.hub

import com.openappslabs.atena.sdk.model.PresenceDto
import com.openappslabs.atena.sdk.model.PresenceRequest
import com.openappslabs.atena.sdk.model.PresenceResponse
import com.openappslabs.atena.sdk.model.RelayFrameDto
import com.openappslabs.atena.sdk.model.RelayFrameRequest
import com.openappslabs.atena.sdk.model.RelayFramesResponse
import com.openappslabs.atena.sdk.model.RendezvousAnswerRequest
import com.openappslabs.atena.sdk.model.RendezvousDto
import com.openappslabs.atena.sdk.model.RendezvousOfferRequest
import com.openappslabs.atena.sdk.model.RendezvousOfferResponse
import com.openappslabs.atena.sdk.network.NetworkGate
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.serialization.json.Json

/**
 * Client for the hub's remote-P2P endpoints.
 *
 * Everything here is best-effort: remote P2P is an optimization, and the hub
 * storing the streams remains the guarantee. A failure returns `null`/`false`
 * and never throws into the sync loop.
 */
class HubRendezvousClient(
    private val baseUrl: String,
    private val token: () -> String,
    private val http: HttpClient = defaultClient(),
    private val networkGate: NetworkGate? = null
) {

    private fun allowed(): Boolean = networkGate?.allowsEndpoint(baseUrl) ?: true

    private val root: String get() = baseUrl.trimEnd('/')

    /**
     * Same host, websocket scheme. The upgrade is only attempted for a ws/wss
     * URL; passing http here sends a plain GET and the hub rejects it.
     */
    private val wsRoot: String
        get() = root
            .removePrefix("https://").removePrefix("http://")
            .let { if (root.startsWith("https://")) "wss://$it" else "ws://$it" }

    suspend fun publishPresence(request: PresenceRequest): Boolean = runCatching {
        if (!allowed()) return@runCatching false
        http.put("$root/api/v1/presence") {
            bearerAuth(token())
            contentType(ContentType.Application.Json)
            setBody(request)
        }.status.value in 200..299
    }.getOrDefault(false)

    suspend fun presence(): List<PresenceDto> = runCatching {
        if (!allowed()) return@runCatching emptyList()
        http.get("$root/api/v1/presence") { bearerAuth(token()) }
            .body<PresenceResponse>().devices
    }.getOrDefault(emptyList())

    suspend fun offer(request: RendezvousOfferRequest): RendezvousOfferResponse? = runCatching {
        if (!allowed()) return@runCatching null
        http.post("$root/api/v1/rendezvous") {
            bearerAuth(token())
            contentType(ContentType.Application.Json)
            setBody(request)
        }.body<RendezvousOfferResponse>()
    }.getOrNull()

    suspend fun rendezvous(id: String): RendezvousDto? = runCatching {
        if (!allowed()) return@runCatching null
        http.get("$root/api/v1/rendezvous/$id") { bearerAuth(token()) }.body<RendezvousDto>()
    }.getOrNull()

    suspend fun answer(id: String, request: RendezvousAnswerRequest): Boolean = runCatching {
        if (!allowed()) return@runCatching false
        http.post("$root/api/v1/rendezvous/$id/answer") {
            bearerAuth(token())
            contentType(ContentType.Application.Json)
            setBody(request)
        }.status.value in 200..299
    }.getOrDefault(false)

    suspend fun pushFrame(
        toDeviceId: String,
        fromDeviceId: String,
        kind: String,
        payload: String,
        ttlSeconds: Int = 120
    ): Boolean = runCatching {
        if (!allowed()) return@runCatching false
        http.post("$root/api/v1/relay/$toDeviceId") {
            bearerAuth(token())
            contentType(ContentType.Application.Json)
            setBody(
                RelayFrameRequest(
                    fromDeviceId = fromDeviceId,
                    toDeviceId = toDeviceId,
                    kind = kind,
                    payload = payload,
                    ttlSeconds = ttlSeconds
                )
            )
        }.status.value in 200..299
    }.getOrDefault(false)

    suspend fun frames(deviceId: String, sinceSeq: Long, limit: Int = 50): List<RelayFrameDto> = runCatching {
        if (!allowed()) return@runCatching emptyList()
        http.get("$root/api/v1/relay/$deviceId") {
            bearerAuth(token())
            parameter("since", sinceSeq)
            parameter("limit", limit)
        }.body<RelayFramesResponse>().frames
    }.getOrDefault(emptyList())

    suspend fun ack(deviceId: String, throughSeq: Long): Boolean = runCatching {
        if (!allowed()) return@runCatching false
        http.delete("$root/api/v1/relay/$deviceId") {
            bearerAuth(token())
            parameter("through", throughSeq)
        }.status.value in 200..299
    }.getOrDefault(false)

    /**
     * Holds the inbox socket open until the hub closes it.
     *
     * Every message carries the same batch [frames] returns, so the caller
     * decodes one shape whether it is polling or listening — and still acks with
     * [ack]. The hub writes the queue before pushing, so a socket that dies
     * mid-frame loses nothing: the next connection is handed the backlog.
     *
     * [onOpen] runs once the upgrade succeeded, which is the only reliable
     * "the hub can reach me now" signal. Returns normally on a clean close;
     * connection problems surface as exceptions for the caller to back off on.
     */
    suspend fun listen(
        deviceId: String,
        sinceSeq: Long = 0L,
        onOpen: suspend () -> Unit = {},
        onFrames: suspend (List<RelayFrameDto>) -> Unit
    ) {
        if (!allowed()) return
        http.webSocket({
            url("$wsRoot/api/v1/relayws")
            parameter("deviceId", deviceId)
            parameter("since", sinceSeq)
            bearerAuth(token())
        }) {
            onOpen()
            // Ktor closes the session when this block ends or throws.
            for (frame in incoming) {
                val text = (frame as? Frame.Text)?.readText() ?: continue
                val batch = runCatching {
                    JsonFormat.decodeFromString(RelayFramesResponse.serializer(), text)
                }.getOrNull() ?: continue
                onFrames(batch.frames)
            }
        }
    }

    fun reachable(): Boolean = baseUrl.isNotBlank()

    fun close() {
        http.close()
    }

    private companion object {
        /** Same leniency as the HTTP client: the hub may add fields. */
        val JsonFormat = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun defaultClient(): HttpClient = HttpClient(CIO) {
            expectSuccess = false
            install(WebSockets)
            install(ContentNegotiation) {
                json(JsonFormat)
            }
            install(HttpTimeout) {
                connectTimeoutMillis = 3_000
                requestTimeoutMillis = 10_000
                socketTimeoutMillis = 10_000
            }
        }
    }
}
