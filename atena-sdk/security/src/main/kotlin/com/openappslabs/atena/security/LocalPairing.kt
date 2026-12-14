/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.security

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.util.Base64

@Serializable
data class LocalPairingOffer(
    val version: Int = 1,
    val contextId: String = "",
    val approverIdentityId: String = "",
    val approverDeviceId: String = "",
    val signPublicKey: String = "",
    val kexPublicKey: String = "",
    val nonce: String = "",
    /** High-entropy out-of-band secret carried only by the QR code. */
    val oobSecret: String = "",
    val createdAt: Long = 0L,
    val expiresAt: Long = 0L,
    val signature: String = ""
) {
    fun signingBytes(): ByteArray = CanonicalJson.encode(
        SecurityJson.parseToJsonElement(SecurityJson.encodeToString(serializer(), copy(signature = "")))
    )
}

@Serializable
data class LocalPairingRequest(
    val version: Int = 1,
    val contextId: String = "",
    val offerHash: String = "",
    val identityId: String = "",
    val deviceId: String = "",
    val signPublicKey: String = "",
    val kexPublicKey: String = "",
    val nonce: String = "",
    val createdAt: Long = 0L,
    val signature: String = ""
) {
    fun signingBytes(): ByteArray = CanonicalJson.encode(
        SecurityJson.parseToJsonElement(SecurityJson.encodeToString(serializer(), copy(signature = "")))
    )
}

@Serializable
data class LocalPairingResponse(
    val version: Int = 1,
    val contextId: String = "",
    val offerHash: String = "",
    val requestHash: String = "",
    val approverIdentityId: String = "",
    val responseNonce: String = "",
    val ciphertext: String = "",
    val sasCommitment: String = "",
    val createdAt: Long = 0L,
    val signature: String = ""
) {
    fun signingBytes(): ByteArray = CanonicalJson.encode(
        SecurityJson.parseToJsonElement(SecurityJson.encodeToString(serializer(), copy(signature = "")))
    )
}

@Serializable
data class LocalPairingBundle(
    val version: Int = 1,
    val pinnedAuthority: PinnedAuthority,
    val certificate: DeviceCertificate,
    val issuerCertificate: DeviceCertificate? = null,
    val grants: List<GrantRecord> = emptyList()
)

class LocalPairingRequestState internal constructor(
    val request: LocalPairingRequest,
    private val pairingKey: ByteArray,
    private val transcriptHash: String,
    val sas: String,
    val offerHash: String
) {
    internal fun pairingKeyForStorage(): ByteArray = pairingKey.copyOf()
    internal fun transcript(): String = transcriptHash
}

class LocalPairingApproval internal constructor(
    val response: LocalPairingResponse,
    val sas: String,
    val certificate: DeviceCertificate,
    val grants: List<GrantRecord>
)

class LocalPairingResult internal constructor(
    val pinnedAuthority: PinnedAuthority,
    val certificate: DeviceCertificate,
    val grants: List<GrantRecord>,
    val verifier: SecurityVerifier,
    val sas: String,
    val issuerCertificate: DeviceCertificate? = null
)

/**
 * Local pairing without the Hub. The QR carries a 256-bit out-of-band secret
 * (>= 128 bits required); both sides derive a pairing key, display a SAS for
 * human confirmation, and the approver sends the signed certificate and grants
 * encrypted under that pairing key. No token is copied between devices.
 */
object LocalPairing {
    private const val QR_PREFIX = "atena-pair-v1:"
    private val urlDecoder = Base64.getUrlDecoder()
    private val urlEncoder = Base64.getUrlEncoder().withoutPadding()

    fun createOffer(
        approver: DeviceIdentity,
        contextId: String,
        now: Long = System.currentTimeMillis(),
        ttlMs: Long = 5L * 60L * 1000L
    ): LocalPairingOffer {
        if (contextId.isBlank()) throw AtenaSecurityException("pairing context required")
        val unsigned = LocalPairingOffer(
            contextId = contextId,
            approverIdentityId = approver.identityId,
            approverDeviceId = approver.deviceId,
            signPublicKey = approver.signingPublicKey.encoded(),
            kexPublicKey = approver.agreementPublicKey.encoded(),
            nonce = Encoding.b64(CryptoRandom.bytes(16)),
            oobSecret = Encoding.b64(CryptoRandom.bytes(32)),
            createdAt = now,
            expiresAt = now + ttlMs
        )
        return unsigned.copy(signature = Encoding.b64(approver.sign(unsigned.signingBytes())))
    }

    fun encodeQr(offer: LocalPairingOffer): String {
        val json = SecurityJson.encodeToString(LocalPairingOffer.serializer(), offer)
        return QR_PREFIX + urlEncoder.encodeToString(json.toByteArray(Charsets.UTF_8))
    }

    fun parseQr(code: String): LocalPairingOffer {
        val trimmed = code.trim()
        if (!trimmed.startsWith(QR_PREFIX)) throw AtenaSecurityException("invalid pairing QR")
        val bytes = runCatching { urlDecoder.decode(trimmed.substring(QR_PREFIX.length)) }
            .getOrElse { throw AtenaSecurityException("invalid pairing QR", it) }
        return runCatching {
            SecurityJson.decodeFromString(LocalPairingOffer.serializer(), bytes.toString(Charsets.UTF_8))
        }.getOrElse { throw AtenaSecurityException("invalid pairing QR", it) }
    }

    fun validateOffer(offer: LocalPairingOffer, now: Long = System.currentTimeMillis()): LocalPairingOffer {
        if (offer.version != 1) throw AtenaSecurityException("unsupported pairing offer")
        if (offer.contextId.isBlank()) throw AtenaSecurityException("pairing context required")
        if (offer.expiresAt <= now) throw AtenaSecurityException("pairing QR expired")
        if (offer.identityIdMismatch()) throw AtenaSecurityException("pairing identity mismatch")
        if (offer.signature.isBlank()) throw AtenaSecurityException("pairing offer not signed")
        val oob = runCatching { Encoding.unb64(offer.oobSecret) }.getOrElse { throw AtenaSecurityException("invalid pairing secret") }
        if (oob.size < 16) throw AtenaSecurityException("pairing secret too short")
        val valid = runCatching {
            Ed25519PublicKey.fromEncoded(offer.signPublicKey).verify(offer.signingBytes(), Encoding.unb64(offer.signature))
        }.getOrDefault(false)
        if (!valid) throw AtenaSecurityException("invalid pairing offer signature")
        return offer
    }

    private fun LocalPairingOffer.identityIdMismatch(): Boolean =
        approverIdentityId != DeviceIdentity.identityIdFor(Encoding.unb64(signPublicKey))

    fun createRequest(
        offer: LocalPairingOffer,
        newcomer: DeviceIdentity,
        now: Long = System.currentTimeMillis()
    ): LocalPairingRequestState {
        validateOffer(offer, now)
        val unsigned = LocalPairingRequest(
            contextId = offer.contextId,
            offerHash = offerHash(offer),
            identityId = newcomer.identityId,
            deviceId = newcomer.deviceId,
            signPublicKey = newcomer.signingPublicKey.encoded(),
            kexPublicKey = newcomer.agreementPublicKey.encoded(),
            nonce = Encoding.b64(CryptoRandom.bytes(16)),
            createdAt = now
        )
        val request = unsigned.copy(signature = Encoding.b64(newcomer.sign(unsigned.signingBytes())))
        val pairingKey = derivePairingKey(
            offer = offer,
            requestNonce = request.nonce,
            requestIdentityId = request.identityId
        )
        val requestHash = Encoding.sha256Hex(request.signingBytes() + Encoding.unb64(request.signature))
        val transcript = transcriptHash(offer, request.identityId, request.nonce)
        val sas = computeSas(pairingKey, request.nonce, transcript)
        return LocalPairingRequestState(request, pairingKey, transcript, sas, request.offerHash)
    }

    fun approve(
        offer: LocalPairingOffer,
        request: LocalPairingRequest,
        approverAuthority: IdentityAuthority,
        approver: DeviceIdentity,
        approverCertificate: DeviceCertificate?,
        verifier: SecurityVerifier,
        confirmedSas: String,
        capabilities: Set<KeyCapability>,
        policy: AuthorizationPolicy,
        grantTemplates: List<GrantRecord>,
        now: Long = System.currentTimeMillis(),
        certificateExpiresAt: Long = 0L
    ): LocalPairingApproval {
        validateOffer(offer, now)
        if (offer.approverIdentityId != approver.identityId || offer.approverDeviceId != approver.deviceId) {
            throw AtenaSecurityException("offer belongs to another approver")
        }
        verifyRequest(offer, request, now)
        val pairingKey = derivePairingKey(offer, request.nonce, request.identityId)
        val transcript = transcriptHash(offer, request.identityId, request.nonce)
        val sas = computeSas(pairingKey, request.nonce, transcript)
        if (!Encoding.constantTimeEquals(confirmedSas.toByteArray(), sas.toByteArray())) {
            throw AtenaSecurityException("pairing SAS mismatch")
        }
        val cert = approverAuthority.issueCertificate(
            subjectPublic = PublicDeviceIdentity(
                identityId = request.identityId,
                deviceId = request.deviceId,
                signPublicKey = request.signPublicKey,
                kexPublicKey = request.kexPublicKey
            ),
            capabilities = capabilities,
            policy = policy,
            issuedAt = now,
            expiresAt = certificateExpiresAt,
            approver = approver,
            approverCertificate = approverCertificate,
            verifier = verifier,
            authorityEpoch = approverAuthority.epoch
        )
        if (approverCertificate != null) {
            verifier.registerCertificate(cert, now)
        }
        val signedGrants = grantTemplates.map { template ->
            val prepared = template.copy(
                granteeIdentityId = request.identityId,
                granteeDeviceId = request.deviceId,
                authorityEpoch = approverAuthority.epoch,
                issuedAt = now
            )
            val signed = approverAuthority.signGrant(
                prepared,
                if (approverCertificate != null) approver else null
            )
            runCatching { verifier.registerGrant(signed, now) }
                .getOrElse { throw AtenaSecurityException("invalid pairing grant", it) }
            signed
        }
        val bundle = LocalPairingBundle(
            pinnedAuthority = approverAuthority.pinned(now),
            certificate = cert,
            issuerCertificate = approverCertificate,
            grants = signedGrants
        )
        val responseNonce = Encoding.b64(CryptoRandom.bytes(16))
        val requestHash = Encoding.sha256Hex(request.signingBytes() + Encoding.unb64(request.signature))
        val bundleKey = Hkdf.derive(
            pairingKey,
            Encoding.unb64(responseNonce) + Encoding.unb64(request.nonce),
            "atena/v2/local-pairing-bundle|${request.offerHash}|$requestHash",
            32
        )
        val aad = responseAad(offer.contextId, request.offerHash, requestHash, responseNonce)
        val plaintext = SecurityJson.encodeToString(LocalPairingBundle.serializer(), bundle).toByteArray(Charsets.UTF_8)
        val nonce = CryptoRandom.bytes(12)
        val sealedBytes = AesGcm.seal(bundleKey, nonce, plaintext, aad)
        val ciphertext = Encoding.b64(byteArrayOf(1) + nonce + sealedBytes)
        val unsignedResponse = LocalPairingResponse(
            contextId = offer.contextId,
            offerHash = request.offerHash,
            requestHash = requestHash,
            approverIdentityId = approver.identityId,
            responseNonce = responseNonce,
            ciphertext = ciphertext,
            sasCommitment = Encoding.sha256Hex("atena/v2/local-pairing-sas-commit|$sas"),
            createdAt = now
        )
        val response = unsignedResponse.copy(
            signature = Encoding.b64(approver.sign(unsignedResponse.signingBytes()))
        )
        return LocalPairingApproval(response, sas, cert, signedGrants)
    }

    fun complete(
        offer: LocalPairingOffer,
        requestState: LocalPairingRequestState,
        response: LocalPairingResponse,
        newcomer: DeviceIdentity,
        now: Long = System.currentTimeMillis()
    ): LocalPairingResult {
        validateOffer(offer, now)
        val request = requestState.request
        if (request.identityId != newcomer.identityId || request.deviceId != newcomer.deviceId) {
            throw AtenaSecurityException("pairing request belongs to another device")
        }
        if (response.contextId != offer.contextId) throw AtenaSecurityException("pairing response context mismatch")
        if (response.offerHash != request.offerHash) throw AtenaSecurityException("pairing response offer mismatch")
        val requestHash = Encoding.sha256Hex(request.signingBytes() + Encoding.unb64(request.signature))
        if (response.requestHash != requestHash) throw AtenaSecurityException("pairing response request mismatch")
        if (response.approverIdentityId != offer.approverIdentityId) {
            throw AtenaSecurityException("pairing response approver mismatch")
        }
        if (response.sasCommitment != Encoding.sha256Hex("atena/v2/local-pairing-sas-commit|${requestState.sas}")) {
            throw AtenaSecurityException("pairing SAS commitment mismatch")
        }
        if (response.signature.isBlank()) throw AtenaSecurityException("pairing response not signed")
        val responseValid = runCatching {
            Ed25519PublicKey.fromEncoded(offer.signPublicKey).verify(response.signingBytes(), Encoding.unb64(response.signature))
        }.getOrDefault(false)
        if (!responseValid) throw AtenaSecurityException("invalid pairing response signature")
        val pairingKey = requestState.pairingKeyForStorage()
        val bundleKey = Hkdf.derive(
            pairingKey,
            Encoding.unb64(response.responseNonce) + Encoding.unb64(request.nonce),
            "atena/v2/local-pairing-bundle|${request.offerHash}|$requestHash",
            32
        )
        val raw = Encoding.unb64(response.ciphertext)
        if (raw.isEmpty() || raw[0] != 1.toByte() || raw.size < 1 + 12 + 16) {
            throw AtenaSecurityException("invalid pairing bundle")
        }
        val nonce = raw.copyOfRange(1, 13)
        val cipher = raw.copyOfRange(13, raw.size)
        val aad = responseAad(offer.contextId, request.offerHash, requestHash, response.responseNonce)
        val plaintext = try {
            AesGcm.open(bundleKey, nonce, cipher, aad)
        } catch (e: AtenaSecurityException) {
            throw AtenaSecurityException("pairing bundle authentication failed", e)
        }
        val bundle = try {
            SecurityJson.decodeFromString(LocalPairingBundle.serializer(), plaintext.toString(Charsets.UTF_8))
        } catch (e: Exception) {
            throw AtenaSecurityException("invalid pairing bundle", e)
        }
        val verifier = SecurityVerifier(bundle.pinnedAuthority)
        bundle.issuerCertificate?.let { verifier.registerCertificate(it, now) }
        val cert = verifier.registerCertificate(bundle.certificate, now)
        if (cert.identityId != newcomer.identityId || cert.deviceId != newcomer.deviceId) {
            throw AtenaSecurityException("pairing certificate does not match this device")
        }
        if (cert.signPublicKey != newcomer.signingPublicKey.encoded() ||
            cert.kexPublicKey != newcomer.agreementPublicKey.encoded()
        ) {
            throw AtenaSecurityException("pairing certificate key mismatch")
        }
        val registeredGrants = bundle.grants.map { verifier.registerGrant(it, now) }
        return LocalPairingResult(
            bundle.pinnedAuthority,
            cert,
            registeredGrants,
            verifier,
            requestState.sas,
            bundle.issuerCertificate
        )
    }

    private fun verifyRequest(offer: LocalPairingOffer, request: LocalPairingRequest, now: Long) {
        if (request.version != 1) throw AtenaSecurityException("unsupported pairing request")
        if (request.contextId != offer.contextId) throw AtenaSecurityException("pairing request context mismatch")
        if (request.offerHash != offerHash(offer)) throw AtenaSecurityException("pairing request offer mismatch")
        if (request.identityId != DeviceIdentity.identityIdFor(Encoding.unb64(request.signPublicKey))) {
            throw AtenaSecurityException("pairing request identity mismatch")
        }
        if (request.signature.isBlank()) throw AtenaSecurityException("pairing request not signed")
        val valid = runCatching {
            Ed25519PublicKey.fromEncoded(request.signPublicKey).verify(request.signingBytes(), Encoding.unb64(request.signature))
        }.getOrDefault(false)
        if (!valid) throw AtenaSecurityException("invalid pairing request signature")
        if (now < request.createdAt - 60_000L) throw AtenaSecurityException("invalid pairing request time")
    }

    private fun offerHash(offer: LocalPairingOffer): String =
        Encoding.sha256Hex(offer.signingBytes() + Encoding.unb64(offer.signature))

    private fun derivePairingKey(offer: LocalPairingOffer, requestNonce: String, requestIdentityId: String): ByteArray {
        val oob = Encoding.unb64(offer.oobSecret)
        val salt = Encoding.unb64(offer.nonce) + Encoding.unb64(requestNonce)
        return Hkdf.derive(
            oob,
            salt,
            "atena/v2/local-pairing|${offer.contextId}|${offer.approverIdentityId}|$requestIdentityId",
            32
        )
    }

    private fun transcriptHash(offer: LocalPairingOffer, requestIdentityId: String, requestNonce: String): String =
        Encoding.sha256Hex(
            "atena/v2/local-pairing-transcript|${offerHash(offer)}|$requestIdentityId|$requestNonce"
                .toByteArray(Charsets.UTF_8)
        )

    private fun computeSas(pairingKey: ByteArray, requestNonce: String, transcript: String): String {
        val salt = Encoding.unb64(requestNonce)
        return shortAuthenticationString(Hkdf.derive(pairingKey, salt, "atena/v2/local-pairing-sas|$transcript", 16))
    }

    private fun responseAad(
        contextId: String,
        offerHash: String,
        requestHash: String,
        responseNonce: String
    ): ByteArray = "atena/v2/local-pairing-response|$contextId|$offerHash|$requestHash|$responseNonce"
        .toByteArray(Charsets.UTF_8)
}
