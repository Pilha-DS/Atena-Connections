/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.hub

import com.openappslabs.atena.sdk.client.AppStreamClient
import com.openappslabs.atena.sdk.model.AuthRequest
import com.openappslabs.atena.sdk.model.AuthResponse
import com.openappslabs.atena.sdk.model.AuthResult
import com.openappslabs.atena.sdk.model.ErrorResponse
import com.openappslabs.atena.sdk.model.MeResponse
import com.openappslabs.atena.sdk.model.SignupModeResponse
import com.openappslabs.atena.sdk.network.NetworkGate
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json

/**
 * The hub side of Atena Protocol v1: accounts first, then the same
 * `/api/v1/apps` contract the daemon serves on `/v1/apps`.
 *
 * The token belongs to the appliance, not to the app: one login per device is
 * enough for every Atena app, and the app stores only the secret it received.
 */
class HubClient(
    baseUrl: String,
    timeoutMs: Long = 15_000L,
    /** Optional policy gate; Wi-Fi-only by default when the platform supplies facts. */
    private val networkGate: NetworkGate? = null
) {

    private val baseUrl = baseUrl.trimEnd('/')

    private fun allowed(): Boolean = networkGate?.allowsEndpoint(baseUrl) ?: true

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
    }

    private val http = HttpClient(CIO) {
        expectSuccess = false
        install(ContentNegotiation) { json(json) }
        install(HttpTimeout) {
            connectTimeoutMillis = 3_000
            requestTimeoutMillis = timeoutMs
            socketTimeoutMillis = timeoutMs
        }
    }

    /** The client for `/api/v1/apps`; the hub has no daemon path. */
    val streams = AppStreamClient(AppStreamClient.PATH_APPS_HUB, timeoutMs, networkGate)

    suspend fun mode(): SignupModeResponse? = runCatching {
        if (!allowed()) return@runCatching null
        val response = http.get("$baseUrl/api/v1/auth/mode")
        if (response.status == HttpStatusCode.OK) response.body<SignupModeResponse>() else null
    }.getOrNull()

    suspend fun login(username: String, password: String, label: String = "atena-sdk"): AuthResult =
        auth("$baseUrl/api/v1/auth/login", username, password, label)

    suspend fun register(username: String, password: String, label: String = "atena-sdk"): AuthResult =
        auth("$baseUrl/api/v1/auth/register", username, password, label)

    suspend fun me(token: String): MeResponse? = runCatching {
        if (!allowed()) return@runCatching null
        val response = http.get("$baseUrl/api/v1/me") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        if (response.status == HttpStatusCode.OK) response.body<MeResponse>() else null
    }.getOrNull()

    /** Revokes the current token; the appliance must log in again. */
    suspend fun logout(token: String): Boolean = runCatching {
        if (!allowed()) return@runCatching false
        val response = http.post("$baseUrl/api/v1/auth/logout") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        response.status == HttpStatusCode.OK
    }.getOrDefault(false)

    suspend fun ping(token: String = ""): Boolean = streams.ping(baseUrl, token)

    private suspend fun auth(
        url: String,
        username: String,
        password: String,
        label: String
    ): AuthResult = runCatching {
        if (!allowed()) {
            return@runCatching AuthResult.Failure("network blocked by policy", 0)
        }
        val response = http.post(url) {
            contentType(ContentType.Application.Json)
            setBody(AuthRequest(username = username, password = password, label = label))
        }
        if (response.status == HttpStatusCode.OK) {
            AuthResult.Success(response.body<AuthResponse>())
        } else {
            val message = runCatching { response.body<ErrorResponse>().error }
                .getOrElse { runCatching { response.bodyAsText() }.getOrDefault("HTTP ${response.status.value}") }
            AuthResult.Failure(message, response.status.value)
        }
    }.getOrElse { AuthResult.Failure(it.message ?: "could not reach the hub") }

    fun close() {
        streams.close()
        http.close()
    }
}
