/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.client

import com.openappslabs.atena.sdk.model.AppStreamDto
import com.openappslabs.atena.sdk.model.AppStreamListResponse
import com.openappslabs.atena.sdk.network.NetworkGate
import com.openappslabs.atena.sdk.model.AppStreamPushRequest
import com.openappslabs.atena.sdk.model.AppStreamSummaryDto
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.timeout
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

/**
 * The `/v1/apps` and `/api/v1/apps` HTTP contract, shared by every method.
 *
 * The path is a constructor parameter, not a branch: the daemon serves
 * [PATH_APPS_DAEMON] and the hub serves [PATH_APPS_HUB], and the payloads are
 * identical, so one client (and one app) works against either.
 */
class AppStreamClient(
    private val path: String = PATH_APPS_DAEMON,
    private val timeoutMs: Long = TIMEOUT_MS,
    /** Optional policy gate applied before every request/transfer. */
    private val networkGate: NetworkGate? = null
) {

    private fun blocked(url: String): Boolean = networkGate?.allowsEndpoint(url) == false

    private val log = LoggerFactory.getLogger(AppStreamClient::class.java)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
    }

    private val http = HttpClient(CIO) {
        expectSuccess = false
        install(ContentNegotiation) { json(json) }
        install(HttpTimeout) {
            connectTimeoutMillis = 2_000
            requestTimeoutMillis = timeoutMs
            socketTimeoutMillis = timeoutMs
        }
    }

    suspend fun ping(baseUrl: String, token: String = ""): Boolean = runCatching {
        if (blocked(baseUrl)) return@runCatching false
        val response = http.get("${baseUrl.trimEnd('/')}/api/v1/ping") {
            timeout {
                connectTimeoutMillis = 1_000
                requestTimeoutMillis = 1_500
            }
            if (token.isNotBlank()) header(HttpHeaders.Authorization, "Bearer $token")
        }
        response.status == HttpStatusCode.OK
    }.getOrDefault(false)

    /**
     * Streams the peer holds. `null` means "could not ask" (unreachable, old
     * peer), which must not be confused with "peer has nothing".
     */
    suspend fun list(baseUrl: String, token: String): List<AppStreamSummaryDto>? = runCatching {
        if (blocked(baseUrl)) return@runCatching null
        val response = http.get("${baseUrl.trimEnd('/')}$path") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        when (response.status) {
            HttpStatusCode.OK -> response.body<AppStreamListResponse>().streams
            HttpStatusCode.NotFound -> emptyList()
            else -> null
        }
    }.onFailure { log.debug("list app streams on {} failed: {}", baseUrl, it.message) }
        .getOrNull()

    suspend fun pull(baseUrl: String, token: String, appId: String, atenaId: String): AppStreamDto? = runCatching {
        if (blocked(baseUrl)) return@runCatching null
        val response = http.get("${baseUrl.trimEnd('/')}$path/$appId/$atenaId") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        if (response.status == HttpStatusCode.OK) response.body<AppStreamDto>() else null
    }.onFailure { log.debug("pull {}/{} from {} failed: {}", appId, atenaId, baseUrl, it.message) }
        .getOrNull()

    /**
     * Sends one snapshot. A `409` is not an error: it means the peer already
     * has a different winner, and the next pull converges the other way.
     */
    suspend fun push(baseUrl: String, token: String, snapshot: AppStreamDto): Boolean = runCatching {
        if (blocked(baseUrl)) return@runCatching false
        if (snapshot.deleted) {
            val response = http.delete(
                "${baseUrl.trimEnd('/')}$path/${snapshot.appId}/${snapshot.atenaId}" +
                    "?updatedAt=${snapshot.updatedAt}"
            ) {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
            response.status.value in 200..299 || response.status == HttpStatusCode.NotFound
        } else {
            val response = http.post("${baseUrl.trimEnd('/')}$path/${snapshot.appId}/${snapshot.atenaId}") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(
                    AppStreamPushRequest(
                        contract = snapshot.contract,
                        updatedAt = snapshot.updatedAt,
                        originDeviceId = snapshot.originDeviceId,
                        data = snapshot.data,
                        securityProfile = snapshot.securityProfile,
                        securityVersion = snapshot.securityVersion
                    )
                )
            }
            response.status.value in 200..299 || response.status == HttpStatusCode.Conflict
        }
    }.onFailure { log.debug("push {}/{} to {} failed: {}", snapshot.appId, snapshot.atenaId, baseUrl, it.message) }
        .getOrDefault(false)

    fun close() {
        http.close()
    }

    companion object {
        /** The daemon (Atena Sync service). */
        const val PATH_APPS_DAEMON = "/v1/apps"

        /** The Atena Hub. */
        const val PATH_APPS_HUB = "/api/v1/apps"

        const val TIMEOUT_MS = 15_000L
    }
}
