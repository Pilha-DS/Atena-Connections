/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.security

import com.openappslabs.atena.security.AtenaSecurityException
import com.openappslabs.atena.security.AuthenticatedChannel
import com.openappslabs.atena.security.DeviceCertificate
import com.openappslabs.atena.security.GrantRecord
import com.openappslabs.atena.security.HandshakeAccept
import com.openappslabs.atena.security.HandshakeOffer
import com.openappslabs.atena.security.KeyCapability
import com.openappslabs.atena.security.LocalPairingApproval
import com.openappslabs.atena.security.LocalPairingOffer
import com.openappslabs.atena.security.LocalPairingRequest
import com.openappslabs.atena.security.LocalPairingRequestState
import com.openappslabs.atena.security.MutualHandshake
import kotlinx.serialization.Serializable

/** Response of a peer security handshake/offer exchange. */
@Serializable
data class PeerPairingApproveRequest(
    val offer: LocalPairingOffer = LocalPairingOffer(),
    val request: LocalPairingRequest = LocalPairingRequest(),
    val confirmedSas: String = "",
    val capabilities: List<String> = listOf("READ", "WRITE", "HISTORY")
)

/**
 * Security adapter for PeerServer/PeerRoutes: exposes mutually authenticated
 * handshake, local pairing QR/SAS approval and revocation application without
 * sharing keys with the app.
 */
class PeerSecurity(private val manager: SdkSecurityManager) {
    private val offers = LinkedHashMap<String, LocalPairingOffer>()

    @Synchronized
    fun createHandshakeOffer(contextId: String, now: Long = System.currentTimeMillis()): HandshakeOffer {
        val cert = manager.ownCertificate()
            ?: throw AtenaSecurityException("device is not authorized yet")
        return MutualHandshake.createOffer(manager.device, cert, contextId, now)
    }

    @Synchronized
    fun acceptHandshake(
        offer: HandshakeOffer,
        now: Long = System.currentTimeMillis()
    ): Pair<HandshakeAccept, AuthenticatedChannel> {
        val cert = manager.ownCertificate()
            ?: throw AtenaSecurityException("device is not authorized yet")
        return MutualHandshake.accept(offer, manager.device, cert, manager.verifier, now)
    }

    /** Completes the initiator side of a handshake and returns the channel. */
    @Synchronized
    fun completeHandshake(
        offer: HandshakeOffer,
        accept: HandshakeAccept,
        now: Long = System.currentTimeMillis()
    ): AuthenticatedChannel {
        val cert = manager.ownCertificate()
            ?: throw AtenaSecurityException("device is not authorized yet")
        return MutualHandshake.complete(offer, accept, manager.device, cert, manager.verifier, now)
    }

    @Synchronized
    fun createPairingOffer(
        contextId: String,
        now: Long = System.currentTimeMillis(),
        ttlMs: Long = 5L * 60L * 1000L
    ): LocalPairingOffer {
        val offer = manager.createPairingOffer(contextId, now, ttlMs)
        offers[contextId] = offer
        return offer
    }

    @Synchronized
    fun createPairingRequest(offer: LocalPairingOffer, now: Long = System.currentTimeMillis()): LocalPairingRequestState =
        manager.createPairingRequest(offer, now)

    @Synchronized
    fun approvePairing(
        body: PeerPairingApproveRequest,
        now: Long = System.currentTimeMillis()
    ): LocalPairingApproval {
        val stored = offers[body.offer.contextId]
        if (stored == null || stored.offerToken() != body.offer.offerToken()) {
            throw AtenaSecurityException("pairing offer was not issued by this peer")
        }
        val capabilities = body.capabilities.map { raw ->
            KeyCapability.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                ?: throw AtenaSecurityException("unknown capability: $raw")
        }.toSet()
        val approval = manager.approveLocalPairing(
            offer = body.offer,
            request = body.request,
            confirmedSas = body.confirmedSas,
            capabilities = capabilities,
            grantTemplates = listOf(manager.defaultGrantTemplate(manager.options.scope)),
            now = now
        )
        offers.remove(body.offer.contextId)
        return approval
    }

    fun certificate(): DeviceCertificate? = manager.ownCertificate()

    private fun LocalPairingOffer.offerToken(): String = listOf(
        contextId, nonce, oobSecret, approverIdentityId, approverDeviceId, signature
    ).joinToString("|")
}
