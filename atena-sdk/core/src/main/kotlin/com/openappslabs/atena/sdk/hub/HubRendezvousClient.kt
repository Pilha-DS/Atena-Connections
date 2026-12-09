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
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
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
    private val http: HttpClient = defaultClient()
) {

    private val root: String get() = baseUrl.trimEnd('/')

    suspend fun publishPresence(request: PresenceRequest): Boolean = runCatching {
        http.put("$root/api/v1/presence") {
            bearerAuth(token())
            contentType(ContentType.Application.Json)
            setBody(request)
        }.status.value in 200..299
    }.getOrDefault(false)

    suspend fun presence(): List<PresenceDto> = runCatching {
        http.get("$root/api/v1/presence") { bearerAuth(token()) }
            .body<PresenceResponse>().devices
    }.getOrDefault(emptyList())

    suspend fun offer(request: RendezvousOfferRequest): RendezvousOfferResponse? = runCatching {
        http.post("$root/api/v1/rendezvous") {
            bearerAuth(token())
            contentType(ContentType.Application.Json)
            setBody(request)
        }.body<RendezvousOfferResponse>()
    }.getOrNull()

    suspend fun rendezvous(id: String): RendezvousDto? = runCatching {
        http.get("$root/api/v1/rendezvous/$id") { bearerAuth(token()) }.body<RendezvousDto>()
    }.getOrNull()

    suspend fun answer(id: String, request: RendezvousAnswerRequest): Boolean = runCatching {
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
        http.get("$root/api/v1/relay/$deviceId") {
            bearerAuth(token())
            parameter("since", sinceSeq)
            parameter("limit", limit)
        }.body<RelayFramesResponse>().frames
    }.getOrDefault(emptyList())

    suspend fun ack(deviceId: String, throughSeq: Long): Boolean = runCatching {
        http.delete("$root/api/v1/relay/$deviceId") {
            bearerAuth(token())
            parameter("through", throughSeq)
        }.status.value in 200..299
    }.getOrDefault(false)

    fun reachable(): Boolean = baseUrl.isNotBlank()

    fun close() {
        http.close()
    }

    private companion object {
        fun defaultClient(): HttpClient = HttpClient(CIO) {
            expectSuccess = false
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
            }
            install(HttpTimeout) {
                connectTimeoutMillis = 3_000
                requestTimeoutMillis = 10_000
                socketTimeoutMillis = 10_000
            }
        }
    }
}
