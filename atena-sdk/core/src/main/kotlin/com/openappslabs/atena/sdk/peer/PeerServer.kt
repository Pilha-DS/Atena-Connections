/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.peer

import com.openappslabs.atena.sdk.store.AppStreams
import com.openappslabs.atena.sdk.store.BlobBytes
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

/**
 * A minimal embedded HTTP server: `/health` plus the `/v1/apps` contract.
 *
 * This is what makes **embedded mode** work without any external service: two
 * apps that run this server and discover each other converge directly. The port
 * is app-owned (each app picks its own), and the pairing token is the entire
 * authorization — nothing is exposed to whoever does not know it.
 */
class PeerServer(
    private val port: Int,
    private val store: AppStreams,
    private val blobs: BlobBytes,
    private val tokenValidator: (String?) -> Boolean,
    private val deviceId: String,
    private val deviceName: String,
    private val host: String = "0.0.0.0",
    private val maxBlobBytes: Long = DEFAULT_MAX_BLOB_BYTES,
    private val maxSnapshotBytes: Long = DEFAULT_MAX_SNAPSHOT_BYTES,
    private val onActivity: ((AppStreamActivity) -> Unit)? = null,
    private val peerSecurity: com.openappslabs.atena.sdk.security.PeerSecurity? = null
) : AutoCloseable {

    private val log = LoggerFactory.getLogger(PeerServer::class.java)
    private var server: EmbeddedServer<*, *>? = null

    @Volatile
    var actualPort: Int = port
        private set

    @Synchronized
    fun start() {
        if (server != null) return
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = true
        }
        val created = embeddedServer(CIO, port = port, host = host) {
            install(ContentNegotiation) { json(json) }
            routing {
                get("/health") {
                    call.respond(
                        HealthResponse(
                            ok = true,
                            deviceId = deviceId,
                            deviceName = deviceName,
                            version = VERSION
                        )
                    )
                }
                atenaAppStreamRoutes(
                    prefix = "/v1/apps",
                    store = store,
                    blobs = blobs,
                    tokenValidator = tokenValidator,
                    maxBlobBytes = maxBlobBytes,
                    maxSnapshotBytes = maxSnapshotBytes,
                    onActivity = onActivity
                )
                if (peerSecurity != null) {
                    atenaPeerSecurityRoutes(
                        prefix = "/v1/security",
                        security = peerSecurity,
                        tokenValidator = tokenValidator
                    )
                }
            }
        }
        created.start(wait = false)
        server = created
        actualPort = runCatching {
            if (port != 0) port else runBlocking { created.engine.resolvedConnectors().first().port }
        }.getOrDefault(port)
        log.info("embedded peer server for {} listening on {}:{}", deviceName, host, actualPort)
    }

    @Synchronized
    override fun close() {
        server?.stop(gracePeriodMillis = 200, timeoutMillis = 1_000)
        server = null
    }

    @Serializable
    data class HealthResponse(
        val ok: Boolean = true,
        val deviceId: String = "",
        val deviceName: String = "",
        val version: String = VERSION
    )

    companion object {
        const val VERSION = "0.1.0"
    }
}
