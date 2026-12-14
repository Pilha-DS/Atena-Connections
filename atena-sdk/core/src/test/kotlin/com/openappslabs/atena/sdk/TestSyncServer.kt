/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk

import com.openappslabs.atena.sdk.model.AppStreamListResponse
import com.openappslabs.atena.sdk.model.AppStreamPushRequest
import com.openappslabs.atena.sdk.store.AppStreams
import com.openappslabs.atena.sdk.store.FileStreamStore
import com.openappslabs.atena.sdk.store.PushOutcome
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/**
 * Minimal fake of the Sync service / Hub app-streams contract, backed by a
 * temporary [FileStreamStore]. The same instance can expose both `/v1/apps`
 * (daemon/sync service) and `/api/v1/apps` (hub), so tests can verify the
 * method facade end to end over real HTTP.
 */
class TestSyncServer(
    val store: AppStreams = FileStreamStore(Files.createTempDirectory("atena-test-server")),
    private val tempDir: Path = Files.createTempDirectory("atena-test-server-data"),
    val token: String = "test-token"
) : AutoCloseable {

    val requests = AtomicInteger()
    val hubRequests = AtomicInteger()
    val daemonRequests = AtomicInteger()

    private var server: EmbeddedServer<*, *>? = null

    @Volatile
    var port: Int = 0
        private set

    val baseUrl: String get() = "http://127.0.0.1:$port"

    fun start(): TestSyncServer {
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = true
        }
        server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            install(ContentNegotiation) { json(json) }
            routing {
                get("/api/v1/ping") { call.respondText("pong") }
                for (prefix in listOf("/v1/apps", "/api/v1/apps")) {
                    route(prefix) {
                        get {
                            count(prefix)
                            call.respond(AppStreamListResponse(streams = store.list(500)))
                        }
                        get("/{appId}/{atenaId}") {
                            count(prefix)
                            val appId = call.parameters["appId"].orEmpty()
                            val atenaId = call.parameters["atenaId"].orEmpty()
                            val snapshot = store.read(appId, atenaId)
                            if (snapshot == null) {
                                call.respond(HttpStatusCode.NotFound)
                            } else {
                                call.respond(snapshot)
                            }
                        }
                        post("/{appId}/{atenaId}") {
                            count(prefix)
                            val appId = call.parameters["appId"].orEmpty()
                            val atenaId = call.parameters["atenaId"].orEmpty()
                            val request = call.receive<AppStreamPushRequest>()
                            when (val outcome = store.push(appId, atenaId, request)) {
                                is PushOutcome.Applied -> call.respond(outcome.stream)
                                is PushOutcome.Ignored -> call.respond(outcome.stream)
                                is PushOutcome.Conflict -> call.respond(
                                    HttpStatusCode.Conflict,
                                    outcome.stream
                                )
                                PushOutcome.TooLarge -> call.respond(HttpStatusCode.PayloadTooLarge)
                                PushOutcome.Invalid -> call.respond(HttpStatusCode.BadRequest)
                                PushOutcome.InvalidSecureEnvelope -> call.respond(HttpStatusCode.BadRequest)
                            }
                        }
                        delete("/{appId}/{atenaId}") {
                            count(prefix)
                            val appId = call.parameters["appId"].orEmpty()
                            val atenaId = call.parameters["atenaId"].orEmpty()
                            val removed = store.delete(appId, atenaId)
                            if (removed == null) {
                                call.respond(HttpStatusCode.NotFound)
                            } else {
                                call.respond(removed)
                            }
                        }
                    }
                }
            }
        }.also { it.start(wait = false) }
        port = runBlocking { server!!.engine.resolvedConnectors().first().port }
        return this
    }

    private fun count(prefix: String) {
        requests.incrementAndGet()
        if (prefix.startsWith("/api")) hubRequests.incrementAndGet() else daemonRequests.incrementAndGet()
    }

    override fun close() {
        server?.stop(gracePeriodMillis = 100, timeoutMillis = 1_000)
        server = null
    }
}
