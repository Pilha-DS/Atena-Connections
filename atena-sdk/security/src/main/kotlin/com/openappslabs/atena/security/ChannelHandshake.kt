/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.security

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
data class HandshakeOffer(
    val version: Int = 2,
    val contextId: String = "",
    val identityId: String = "",
    val deviceId: String = "",
    val signPublicKey: String = "",
    val kexPublicKey: String = "",
    val certificate: DeviceCertificate = DeviceCertificate(),
    val nonce: String = "",
    val createdAt: Long = 0L,
    val signature: String = ""
) {
    fun signingBytes(): ByteArray = CanonicalJson.encode(
        SecurityJson.parseToJsonElement(SecurityJson.encodeToString(serializer(), copy(signature = "")))
    )
}

@Serializable
data class HandshakeAccept(
    val version: Int = 2,
    val contextId: String = "",
    val offerHash: String = "",
    val identityId: String = "",
    val deviceId: String = "",
    val signPublicKey: String = "",
    val kexPublicKey: String = "",
    val certificate: DeviceCertificate = DeviceCertificate(),
    val nonce: String = "",
    val encapsulation: String = "",
    val createdAt: Long = 0L,
    val signature: String = ""
) {
    fun signingBytes(): ByteArray = CanonicalJson.encode(
        SecurityJson.parseToJsonElement(SecurityJson.encodeToString(serializer(), copy(signature = "")))
    )
}

class AuthenticatedChannel internal constructor(
    private val key: ByteArray,
    val contextId: String,
    val peerIdentityId: String,
    val peerDeviceId: String,
    val sas: String,
    val transcriptHash: String
) {
    internal fun rawKey(): ByteArray = key.copyOf()

    fun seal(plaintext: ByteArray, nonce: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray =
        AesGcm.seal(key, nonce, plaintext, aad)

    fun open(ciphertext: ByteArray, nonce: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray =
        AesGcm.open(key, nonce, ciphertext, aad)
}

/**
 * Mutually authenticated handshake. Each side verifies the other's certificate
 * against the pinned root; HPKE auth binds fresh per-session encapsulation and
 * the signed transcript. The channel key is domain-separated from content keys.
 */
object MutualHandshake {
    fun createOffer(
        identity: DeviceIdentity,
        certificate: DeviceCertificate,
        contextId: String,
        now: Long = System.currentTimeMillis()
    ): HandshakeOffer {
        if (certificate.identityId != identity.identityId || certificate.deviceId != identity.deviceId) {
            throw AtenaSecurityException("offer certificate mismatch")
        }
        val unsigned = HandshakeOffer(
            contextId = contextId,
            identityId = identity.identityId,
            deviceId = identity.deviceId,
            signPublicKey = identity.signingPublicKey.encoded(),
            kexPublicKey = identity.agreementPublicKey.encoded(),
            certificate = certificate,
            nonce = Encoding.b64(CryptoRandom.bytes(16)),
            createdAt = now
        )
        return unsigned.copy(signature = Encoding.b64(identity.sign(unsigned.signingBytes())))
    }

    fun accept(
        offer: HandshakeOffer,
        responderIdentity: DeviceIdentity,
        responderCertificate: DeviceCertificate,
        verifier: SecurityVerifier,
        now: Long = System.currentTimeMillis()
    ): Pair<HandshakeAccept, AuthenticatedChannel> {
        val verifiedOffer = verifyOffer(offer, verifier, now)
        if (responderCertificate.identityId != responderIdentity.identityId ||
            responderCertificate.deviceId != responderIdentity.deviceId
        ) {
            throw AtenaSecurityException("responder certificate mismatch")
        }
        verifier.verifyCertificate(responderCertificate, now)
        if (verifier.isRevoked(responderCertificate.identityId, responderCertificate.deviceId)) {
            throw AtenaSecurityException("responder is revoked")
        }
        val responderNonce = Encoding.b64(CryptoRandom.bytes(16))
        val offerHash = Encoding.sha256Hex(offer.signingBytes() + Encoding.unb64(offer.signature))
        val info = handshakeInfo(offer.contextId, offer.identityId, responderIdentity.identityId, offer.nonce, responderNonce)
        val exporterContext = exportContext(offer.contextId, offerHash)
        val (encapsulation, exported) = Hpke.sealAuthExport(
            sender = responderIdentity.agreementKeyPair(),
            recipient = X25519PublicKey.fromEncoded(verifiedOffer.kexPublicKey),
            info = info.toByteArray(Charsets.UTF_8),
            exporterContext = exporterContext.toByteArray(Charsets.UTF_8),
            length = 32
        )
        val unsigned = HandshakeAccept(
            contextId = offer.contextId,
            offerHash = offerHash,
            identityId = responderIdentity.identityId,
            deviceId = responderIdentity.deviceId,
            signPublicKey = responderIdentity.signingPublicKey.encoded(),
            kexPublicKey = responderIdentity.agreementPublicKey.encoded(),
            certificate = responderCertificate,
            nonce = responderNonce,
            encapsulation = Encoding.b64(encapsulation),
            createdAt = now
        )
        val accept = unsigned.copy(signature = Encoding.b64(responderIdentity.sign(unsigned.signingBytes())))
        val channel = deriveChannel(
            exported = exported,
            offerNonce = offer.nonce,
            acceptNonce = responderNonce,
            contextId = offer.contextId,
            initiatorIdentityId = offer.identityId,
            responderIdentityId = responderIdentity.identityId,
            responderDeviceId = responderIdentity.deviceId,
            transcriptHash = Encoding.sha256Hex(unsigned.signingBytes() + Encoding.unb64(accept.signature)),
            peerIdentityId = offer.identityId,
            peerDeviceId = offer.deviceId
        )
        return accept to channel
    }

    fun complete(
        offer: HandshakeOffer,
        accept: HandshakeAccept,
        initiatorIdentity: DeviceIdentity,
        initiatorCertificate: DeviceCertificate,
        verifier: SecurityVerifier,
        now: Long = System.currentTimeMillis()
    ): AuthenticatedChannel {
        verifyOffer(offer, verifier, now)
        if (offer.identityId != initiatorIdentity.identityId || offer.deviceId != initiatorIdentity.deviceId) {
            throw AtenaSecurityException("offer does not belong to initiator")
        }
        if (initiatorCertificate.identityId != initiatorIdentity.identityId ||
            initiatorCertificate.deviceId != initiatorIdentity.deviceId
        ) {
            throw AtenaSecurityException("initiator certificate mismatch")
        }
        if (accept.contextId != offer.contextId) throw AtenaSecurityException("handshake context mismatch")
        if (accept.offerHash != Encoding.sha256Hex(offer.signingBytes() + Encoding.unb64(offer.signature))) {
            throw AtenaSecurityException("handshake transcript mismatch")
        }
        if (accept.signature.isBlank()) throw AtenaSecurityException("handshake accept not signed")
        val verifiedAcceptCert = verifier.verifyCertificate(accept.certificate, now)
        if (verifier.isRevoked(verifiedAcceptCert.identityId, verifiedAcceptCert.deviceId)) {
            throw AtenaSecurityException("responder is revoked")
        }
        if (verifiedAcceptCert.identityId != accept.identityId || verifiedAcceptCert.deviceId != accept.deviceId) {
            throw AtenaSecurityException("handshake accept identity mismatch")
        }
        if (verifiedAcceptCert.signPublicKey != accept.signPublicKey ||
            verifiedAcceptCert.kexPublicKey != accept.kexPublicKey
        ) {
            throw AtenaSecurityException("handshake accept key mismatch")
        }
        if (!Ed25519PublicKey.fromEncoded(accept.signPublicKey).verify(accept.signingBytes(), Encoding.unb64(accept.signature))) {
            throw AtenaSecurityException("invalid handshake accept signature")
        }
        val info = handshakeInfo(offer.contextId, offer.identityId, accept.identityId, offer.nonce, accept.nonce)
        val exporterContext = exportContext(offer.contextId, accept.offerHash)
        val exported = Hpke.openAuthExport(
            recipient = initiatorIdentity.agreementKeyPair(),
            sender = X25519PublicKey.fromEncoded(accept.kexPublicKey),
            encapsulation = Encoding.unb64(accept.encapsulation),
            info = info.toByteArray(Charsets.UTF_8),
            exporterContext = exporterContext.toByteArray(Charsets.UTF_8),
            length = 32
        )
        return deriveChannel(
            exported = exported,
            offerNonce = offer.nonce,
            acceptNonce = accept.nonce,
            contextId = offer.contextId,
            initiatorIdentityId = offer.identityId,
            responderIdentityId = accept.identityId,
            responderDeviceId = accept.deviceId,
            transcriptHash = Encoding.sha256Hex(accept.signingBytes() + Encoding.unb64(accept.signature)),
            peerIdentityId = accept.identityId,
            peerDeviceId = accept.deviceId
        )
    }

    private fun verifyOffer(offer: HandshakeOffer, verifier: SecurityVerifier, now: Long): HandshakeOffer {
        if (offer.version < 2) throw AtenaSecurityException("handshake version too old")
        if (offer.contextId.isBlank()) throw AtenaSecurityException("handshake context required")
        if (offer.signature.isBlank()) throw AtenaSecurityException("handshake offer not signed")
        val cert = verifier.verifyCertificate(offer.certificate, now)
        if (verifier.isRevoked(cert.identityId, cert.deviceId)) throw AtenaSecurityException("offer device revoked")
        if (cert.identityId != offer.identityId || cert.deviceId != offer.deviceId) {
            throw AtenaSecurityException("offer certificate mismatch")
        }
        if (cert.signPublicKey != offer.signPublicKey || cert.kexPublicKey != offer.kexPublicKey) {
            throw AtenaSecurityException("offer key mismatch")
        }
        if (!Ed25519PublicKey.fromEncoded(offer.signPublicKey).verify(offer.signingBytes(), Encoding.unb64(offer.signature))) {
            throw AtenaSecurityException("invalid handshake offer signature")
        }
        return offer
    }

    private fun deriveChannel(
        exported: ByteArray,
        offerNonce: String,
        acceptNonce: String,
        contextId: String,
        initiatorIdentityId: String,
        responderIdentityId: String,
        responderDeviceId: String,
        transcriptHash: String,
        peerIdentityId: String,
        peerDeviceId: String
    ): AuthenticatedChannel {
        val salt = Encoding.unb64(offerNonce) + Encoding.unb64(acceptNonce)
        val key = Hkdf.derive(
            exported,
            salt,
            "atena/v2/channel-key|$contextId|$initiatorIdentityId|$responderIdentityId|$responderDeviceId",
            32
        )
        val sasBytes = Hkdf.derive(exported, salt, "atena/v2/channel-sas|$contextId|$transcriptHash", 16)
        return AuthenticatedChannel(
            key = key,
            contextId = contextId,
            peerIdentityId = peerIdentityId,
            peerDeviceId = peerDeviceId,
            sas = shortAuthenticationString(sasBytes),
            transcriptHash = transcriptHash
        )
    }

    private fun handshakeInfo(
        contextId: String,
        initiatorId: String,
        responderId: String,
        offerNonce: String,
        acceptNonce: String
    ): String = "atena/v2/channel-handshake|$contextId|$initiatorId|$responderId|$offerNonce|$acceptNonce"

    private fun exportContext(contextId: String, offerHash: String): String =
        "atena/v2/channel-export|$contextId|$offerHash"
}
