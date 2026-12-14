/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.transport

import com.openappslabs.atena.sdk.discovery.DiscoveredPeer
import com.openappslabs.atena.sdk.discovery.httpBaseUrl
import com.openappslabs.atena.sdk.hub.HubRendezvousClient
import com.openappslabs.atena.sdk.model.AppStreamDto
import com.openappslabs.atena.sdk.model.AppStreamListResponse
import com.openappslabs.atena.sdk.model.AppStreamPushRequest
import com.openappslabs.atena.sdk.model.AppStreamSummaryDto
import com.openappslabs.atena.sdk.model.RelayAppRequest
import com.openappslabs.atena.sdk.model.RelayAppResponse
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * Remote P2P: the peer is not on this LAN, so the path is either a direct
 * connection (when NAT allows it) or opaque frames relayed by the hub.
 *
 * The contract with the caller is the same [AppTransport] used by LAN and AP:
 * list, pull, push. That keeps the replication loop blind to the lane.
 *
 * Relay inboxes:
 *  - requests go to `<peer>.relay`, served by the peer's daemon agent;
 *  - answers come back to `<self>.sdk`, read only by this client.
 * Using distinct inboxes keeps the app-level transport from stealing the
 * daemon's own relay traffic.
 */
class RemotePeerTransport(
    override val id: String = "p2p_remote",
    private val hub: HubRendezvousClient,
    private val selfDeviceId: String,
    private val token: () -> String,
    /** Resolves the address a peer published in presence, when known. */
    private val endpointOf: (String) -> String? = { null },
    private val relayTimeoutMs: Long = 8_000L,
    private val http: HttpClient = defaultClient()
) : AppTransport {

    override val usesInternet: Boolean get() = true

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val selfInbox: String = "$selfDeviceId.sdk"
    /** Last relay sequence already consumed, so answers are not re-read. */
    @Volatile
    private var lastSeq: Long = 0L

    override fun available(peer: DiscoveredPeer): Boolean = hub.reachable()

    override suspend fun list(peer: DiscoveredPeer): List<AppStreamSummaryDto>? {
        directBase(peer)?.let { base ->
            runCatching {
                http.get("$base/v1/apps") { bearerAuth(token()) }
                    .body<AppStreamListResponse>().streams
            }.getOrNull()?.let { return it }
        }
        return relay(peer, RelayAppRequest(op = "list"))?.list
    }

    override suspend fun pull(peer: DiscoveredPeer, appId: String, atenaId: String): AppStreamDto? {
        directBase(peer)?.let { base ->
            runCatching {
                http.get("$base/v1/apps/$appId/$atenaId") { bearerAuth(token()) }
                    .body<AppStreamDto>()
            }.getOrNull()?.let { return it }
        }
        return relay(peer, RelayAppRequest(op = "pull", appId = appId, atenaId = atenaId))?.snapshot
    }

    override suspend fun push(peer: DiscoveredPeer, snapshot: AppStreamDto): Boolean {
        directBase(peer)?.let { base ->
            val ok = runCatching {
                http.post("$base/v1/apps/${snapshot.appId}/${snapshot.atenaId}") {
                    bearerAuth(token())
                    contentType(ContentType.Application.Json)
                    setBody(
                        AppStreamPushRequest(
                            contract = snapshot.contract,
                            updatedAt = snapshot.updatedAt,
                            originDeviceId = snapshot.originDeviceId,
                            data = snapshot.data
                        )
                    )
                }.status.value in 200..299
            }.getOrDefault(false)
            if (ok) return true
        }
        return relay(peer, RelayAppRequest(op = "push", snapshot = snapshot))?.pushed == true
    }

    fun close() {
        http.close()
    }

    /** Direct path when the peer published a usable endpoint. */
    private fun directBase(peer: DiscoveredPeer): String? {
        val published = endpointOf(peer.deviceId)?.trim().orEmpty()
        return when {
            published.startsWith("http") -> published.trimEnd('/')
            peer.host.isNotBlank() && peer.port > 0 -> httpBaseUrl(peer.host, peer.port)
            else -> null
        }
    }

    /** Request through the hub relay and wait for the matching answer. */
    private suspend fun relay(peer: DiscoveredPeer, request: RelayAppRequest): RelayAppResponse? {
        if (!hub.reachable()) return null
        val id = UUID.randomUUID().toString()
        val payload = runCatching {
            json.encodeToString(
                RelayAppRequest.serializer(),
                request.copy(id = id, replyTo = selfInbox)
            )
        }.getOrNull() ?: return null
        val sent = hub.pushFrame(
            toDeviceId = "${peer.deviceId}.relay",
            fromDeviceId = selfDeviceId,
            kind = "appreq",
            payload = payload
        )
        if (!sent) return null
        val deadline = System.currentTimeMillis() + relayTimeoutMs
        while (System.currentTimeMillis() < deadline) {
            for (frame in hub.frames(selfInbox, lastSeq)) {
                lastSeq = maxOf(lastSeq, frame.seq)
                if (frame.kind != "appres") continue
                val response = runCatching {
                    json.decodeFromString(RelayAppResponse.serializer(), frame.payload)
                }.getOrNull() ?: continue
                if (response.id != id) continue
                if (response.ok) hub.ack(selfInbox, frame.seq)
                return response
            }
            delay(250L)
        }
        return null
    }

    private companion object {
        fun defaultClient(): HttpClient = HttpClient(CIO) {
            expectSuccess = false
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
            }
            install(HttpTimeout) {
                connectTimeoutMillis = 2_000
                requestTimeoutMillis = 6_000
                socketTimeoutMillis = 6_000
            }
        }
    }
}
