/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.peer

import com.openappslabs.atena.sdk.model.ErrorResponse
import com.openappslabs.atena.sdk.security.PeerPairingApproveRequest
import com.openappslabs.atena.sdk.security.PeerSecurity
import com.openappslabs.atena.security.AtenaSecurityException
import com.openappslabs.atena.security.HandshakeOffer
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.route

/**
 * Additive peer security endpoints. Legacy token access stays valid; these
 * routes expose identity handshake, local pairing approval and revocation
 * handling for paired devices.
 */
fun Route.atenaPeerSecurityRoutes(
    prefix: String,
    security: PeerSecurity,
    tokenValidator: (String?) -> Boolean
) {
    route(prefix) {
        post("/handshake") {
            if (!authorizeSecurity(call, tokenValidator)) return@post
            val offer = runCatching { call.receive<HandshakeOffer>() }.getOrNull()
            if (offer == null) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid handshake offer"))
                return@post
            }
            runCatching { security.acceptHandshake(offer) }
                .onSuccess { (accept, _) -> call.respond(accept) }
                .onFailure { call.respond(HttpStatusCode.BadRequest, ErrorResponse(it.message ?: "handshake rejected")) }
        }

        post("/pairing/offer") {
            if (!authorizeSecurity(call, tokenValidator)) return@post
            val contextId = call.request.header("X-Atena-Context")
                ?: call.parameters["contextId"]
                ?: "peer-pairing"
            runCatching { security.createPairingOffer(contextId, ttlMs = 5L * 60L * 1000L) }
                .onSuccess { call.respond(it) }
                .onFailure { call.respond(HttpStatusCode.BadRequest, ErrorResponse(it.message ?: "offer failed")) }
        }

        post("/pairing/approve") {
            if (!authorizeSecurity(call, tokenValidator)) return@post
            val body = runCatching { call.receive<PeerPairingApproveRequest>() }.getOrNull()
            if (body == null) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid pairing request"))
                return@post
            }
            try {
                val approval = security.approvePairing(body)
                call.respond(approval.response)
            } catch (e: AtenaSecurityException) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse(e.message ?: "pairing rejected"))
            }
        }
    }
}

private suspend fun authorizeSecurity(call: ApplicationCall, validator: (String?) -> Boolean): Boolean {
    val token = call.request.header(HttpHeaders.Authorization)
        ?.removePrefix("Bearer ")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
    if (validator(token)) return true
    call.respond(HttpStatusCode.Unauthorized, ErrorResponse("unauthorized"))
    return false
}
