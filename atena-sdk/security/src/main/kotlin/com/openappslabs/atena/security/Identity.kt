/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.security

import kotlinx.serialization.Serializable

@Serializable
internal data class IdentitySeeds(
    val identityId: String,
    val deviceId: String,
    val ed25519Seed: String,
    val x25519Private: String
)

/**
 * Universal device identity: independent Ed25519 (signing) and X25519 (key
 * agreement) pairs. The private material is only reachable inside the module.
 */
class DeviceIdentity private constructor(
    val identityId: String,
    val deviceId: String,
    private val signingKey: Ed25519KeyPair,
    private val agreementKey: X25519KeyPair
) {
    val signingPublicKey: Ed25519PublicKey get() = signingKey.publicKey
    val agreementPublicKey: X25519PublicKey get() = agreementKey.publicKey

    internal fun sign(message: ByteArray): ByteArray = signingKey.sign(message)

    internal fun agreementKeyPair(): X25519KeyPair = agreementKey

    fun publicIdentity(): PublicDeviceIdentity = PublicDeviceIdentity(
        identityId = identityId,
        deviceId = deviceId,
        signPublicKey = signingKey.publicKey.encoded(),
        kexPublicKey = agreementKey.publicKey.encoded()
    )

    internal fun exportSeeds(): IdentitySeeds = IdentitySeeds(
        identityId = identityId,
        deviceId = deviceId,
        ed25519Seed = Encoding.b64(signingKey.seedForStorage()),
        x25519Private = Encoding.b64(agreementKey.privateForStorage())
    )

    override fun toString(): String = "DeviceIdentity($identityId, $deviceId)"

    companion object {
        fun generate(deviceId: String): DeviceIdentity {
            require(deviceId.isNotBlank()) { "deviceId must not be blank" }
            val signing = Ed25519KeyPair.generate()
            val agreement = X25519KeyPair.generate()
            return DeviceIdentity(identityIdFor(signing.publicBytes), deviceId, signing, agreement)
        }

        fun identityIdFor(signPublicKey: ByteArray): String =
            "id_" + Encoding.sha256Hex("atena/v2/identity:".toByteArray() + signPublicKey).take(32)

        internal fun fromSeeds(seeds: IdentitySeeds): DeviceIdentity = DeviceIdentity(
            identityId = seeds.identityId,
            deviceId = seeds.deviceId,
            signingKey = Ed25519KeyPair.fromSeed(Encoding.unb64(seeds.ed25519Seed)),
            agreementKey = X25519KeyPair.fromPrivate(Encoding.unb64(seeds.x25519Private))
        )
    }
}

data class PublicDeviceIdentity(
    val identityId: String,
    val deviceId: String,
    val signPublicKey: String,
    val kexPublicKey: String
)

@Serializable
data class PinnedAuthority(
    val accountId: String,
    val authorityId: String,
    val rootPublicKey: String,
    val authorityEpoch: Long = 1L,
    val pinnedAt: Long = 0L
) {
    fun publicKey(): Ed25519PublicKey = Ed25519PublicKey.fromEncoded(rootPublicKey)
}

/**
 * Account/space identity authority. The root key is generated on the client,
 * never sent to the Hub and never used for content encryption. It signs device
 * certificates, grants and revocations; a delegated active device may also
 * issue them when its certificate carries AUTHORIZE.
 */
class IdentityAuthority private constructor(
    private val rootKey: Ed25519KeyPair,
    val accountId: String,
    val epoch: Long
) {
    val authorityId: String = "auth_" + Encoding.sha256Hex("atena/v2/authority:".toByteArray() + rootKey.publicBytes).take(32)
    val rootPublicKeyEncoded: String get() = rootKey.publicKey.encoded()

    fun pinned(now: Long): PinnedAuthority = PinnedAuthority(
        accountId = accountId,
        authorityId = authorityId,
        rootPublicKey = rootPublicKeyEncoded,
        authorityEpoch = epoch,
        pinnedAt = now
    )

    fun rootPublicKey(): Ed25519PublicKey = rootKey.publicKey

    internal fun rootSeedForVault(): ByteArray = rootKey.seedForStorage()

    /**
     * Issues a certificate. Without an approver the root signs (first device,
     * or recovery). With an approver, the approver's certificate must carry
     * AUTHORIZE and be active in the verifier.
     */
    fun issueCertificate(
        subject: DeviceIdentity,
        capabilities: Set<KeyCapability>,
        policy: AuthorizationPolicy,
        issuedAt: Long,
        expiresAt: Long = 0L,
        approver: DeviceIdentity? = null,
        approverCertificate: DeviceCertificate? = null,
        verifier: SecurityVerifier? = null,
        authorityEpoch: Long = epoch
    ): DeviceCertificate = issueCertificate(
        subjectPublic = subject.publicIdentity(),
        capabilities = capabilities,
        policy = policy,
        issuedAt = issuedAt,
        expiresAt = expiresAt,
        approver = approver,
        approverCertificate = approverCertificate,
        verifier = verifier,
        authorityEpoch = authorityEpoch
    )

    fun issueCertificate(
        subjectPublic: PublicDeviceIdentity,
        capabilities: Set<KeyCapability>,
        policy: AuthorizationPolicy,
        issuedAt: Long,
        expiresAt: Long = 0L,
        approver: DeviceIdentity? = null,
        approverCertificate: DeviceCertificate? = null,
        verifier: SecurityVerifier? = null,
        authorityEpoch: Long = epoch
    ): DeviceCertificate {
        if (approver != null) {
            val cert = approverCertificate ?: throw AtenaSecurityException("approver certificate required")
            if (cert.identityId != approver.identityId) throw AtenaSecurityException("approver certificate mismatch")
            if (!cert.hasCapability(KeyCapability.AUTHORIZE)) throw AtenaSecurityException("approver lacks AUTHORIZE")
            if (verifier == null) throw AtenaSecurityException("verifier required to validate approver")
            verifier.verifyCertificate(cert, issuedAt)
            if (verifier.isRevoked(cert.identityId, cert.deviceId)) {
                throw AtenaSecurityException("approver is revoked")
            }
        }
        if (subjectPublic.identityId != DeviceIdentity.identityIdFor(Encoding.unb64(subjectPublic.signPublicKey))) {
            throw AtenaSecurityException("subject identity does not match signing key")
        }
        val unsigned = DeviceCertificate(
            identityId = subjectPublic.identityId,
            deviceId = subjectPublic.deviceId,
            signPublicKey = subjectPublic.signPublicKey,
            kexPublicKey = subjectPublic.kexPublicKey,
            authorityId = authorityId,
            authorityEpoch = authorityEpoch,
            issuerDeviceId = approver?.deviceId ?: authorityId,
            issuerIdentityId = approver?.identityId ?: authorityId,
            capabilities = capabilities.map { it.name }.sorted(),
            policy = policy,
            issuedAt = issuedAt,
            expiresAt = expiresAt
        )
        val signature = if (approver == null) {
            rootKey.sign(unsigned.signingBytes())
        } else {
            approver.sign(unsigned.signingBytes())
        }
        return unsigned.withSignature(signature)
    }

    fun signGrant(grant: GrantRecord, issuerDevice: DeviceIdentity? = null): GrantRecord {
        val unsigned = grant.copy(
            issuerDeviceId = issuerDevice?.deviceId ?: authorityId,
            issuerIdentityId = issuerDevice?.identityId ?: authorityId,
            signature = ""
        )
        val signature = if (issuerDevice == null) rootKey.sign(unsigned.signingBytes()) else issuerDevice.sign(unsigned.signingBytes())
        return unsigned.withSignature(signature)
    }

    fun signRevocation(revocation: RevocationRecord, issuerDevice: DeviceIdentity? = null): RevocationRecord {
        val unsigned = revocation.copy(
            issuerDeviceId = issuerDevice?.deviceId ?: authorityId,
            issuerIdentityId = issuerDevice?.identityId ?: authorityId,
            signature = ""
        )
        val signature = if (issuerDevice == null) rootKey.sign(unsigned.signingBytes()) else issuerDevice.sign(unsigned.signingBytes())
        return unsigned.withSignature(signature)
    }

    internal fun sign(bytes: ByteArray): ByteArray = rootKey.sign(bytes)

    internal fun verifyRoot(message: ByteArray, signature: ByteArray): Boolean = rootKey.publicKey.verify(message, signature)

    override fun toString(): String = "IdentityAuthority($authorityId, $accountId)"

    companion object {
        fun create(accountId: String, epoch: Long = 1L): IdentityAuthority =
            IdentityAuthority(Ed25519KeyPair.generate(), accountId, epoch)

        fun fromRootSeed(accountId: String, seed: ByteArray, epoch: Long = 1L): IdentityAuthority =
            IdentityAuthority(Ed25519KeyPair.fromSeed(seed), accountId, epoch)

        internal fun fromSeeds(accountId: String, seeds: IdentitySeeds, epoch: Long): IdentityAuthority =
            IdentityAuthority(
                Ed25519KeyPair.fromSeed(Encoding.unb64(seeds.ed25519Seed)),
                accountId,
                epoch
            )
    }
}

/** Local registry of pinned root, certificates, grants and monotonic revocations. */
class SecurityVerifier(
    val pinned: PinnedAuthority,
    initialRevocationEpoch: Long = 0L
) {
    private val rootPublic: Ed25519PublicKey = pinned.publicKey()
    private val certificates = LinkedHashMap<String, DeviceCertificate>()
    private val grants = LinkedHashMap<String, GrantRecord>()
    private val revocations = LinkedHashMap<String, RevocationRecord>()
    private val revokedIdentities = HashSet<String>()
    private val revokedDevices = HashSet<String>()
    private val revokedGrants = HashSet<String>()
    private val appliedOps = HashSet<String>()

    var authorityEpoch: Long = pinned.authorityEpoch
        private set
    var revocationEpoch: Long = initialRevocationEpoch
        private set

    fun certificate(identityId: String): DeviceCertificate? = certificates[identityId]

    fun grant(grantId: String): GrantRecord? = grants[grantId]

    fun revocations(): List<RevocationRecord> = revocations.values.toList()

    fun registerCertificate(cert: DeviceCertificate, now: Long): DeviceCertificate {
        val verified = verifyCertificate(cert, now)
        if (isRevoked(verified.identityId, verified.deviceId)) {
            throw AtenaSecurityException("identity or device is revoked")
        }
        certificates[verified.identityId] = verified
        return verified
    }

    fun verifyCertificate(cert: DeviceCertificate, now: Long, depth: Int = 0): DeviceCertificate {
        if (depth > 6) throw AtenaSecurityException("certificate chain too deep")
        if (cert.version < 1) throw AtenaSecurityException("unsupported certificate version")
        if (cert.authorityId != pinned.authorityId) throw AtenaSecurityException("authority mismatch")
        if (cert.authorityEpoch < 1L) throw AtenaSecurityException("invalid authority epoch")
        if (cert.signature.isBlank()) throw AtenaSecurityException("certificate not signed")
        if (cert.identityId != DeviceIdentity.identityIdFor(Encoding.unb64(cert.signPublicKey))) {
            throw AtenaSecurityException("identity id does not match signing key")
        }
        runCatching { Encoding.unb64(cert.kexPublicKey) }.getOrElse { throw AtenaSecurityException("invalid agreement key") }
        if (cert.expiresAt > 0L && now > cert.expiresAt) throw AtenaSecurityException("certificate expired")
        if (cert.authorityEpoch < authorityEpoch && depth == 0) {
            // Old certificates remain readable, but new grants are checked against epoch.
        }

        val signature = Encoding.unb64(cert.signature)
        val bytes = cert.signingBytes()
        val rootIssuer = cert.issuerIdentityId == pinned.authorityId || cert.issuerDeviceId == pinned.authorityId
        if (rootIssuer) {
            if (!rootPublic.verify(bytes, signature)) throw AtenaSecurityException("invalid root certificate signature")
        } else {
            val issuer = certificates[cert.issuerIdentityId]
                ?: throw AtenaSecurityException("unknown certificate issuer")
            if (issuer.identityId == cert.identityId) throw AtenaSecurityException("self-issued delegated certificate")
            val verifiedIssuer = verifyCertificate(issuer, now, depth + 1)
            if (!verifiedIssuer.hasCapability(KeyCapability.AUTHORIZE)) {
                throw AtenaSecurityException("issuer lacks AUTHORIZE capability")
            }
            if (isRevoked(verifiedIssuer.identityId, verifiedIssuer.deviceId)) {
                throw AtenaSecurityException("issuer is revoked")
            }
            if (cert.authorityEpoch < verifiedIssuer.authorityEpoch) {
                throw AtenaSecurityException("certificate authority epoch rollback")
            }
            val issuerSignKey = Ed25519PublicKey.fromEncoded(verifiedIssuer.signPublicKey)
            if (!issuerSignKey.verify(bytes, signature)) {
                throw AtenaSecurityException("invalid delegated certificate signature")
            }
        }
        return cert
    }

    fun isRevoked(identityId: String, deviceId: String = ""): Boolean =
        identityId in revokedIdentities || (deviceId.isNotEmpty() && deviceId in revokedDevices)

    /** Latest revocation epoch observed plus any revocation targeting this identity. */
    fun revocationEpochFor(identityId: String): Long {
        var epoch = revocationEpoch
        for (rev in revocations.values) {
            if (rev.targetIdentityId == identityId && rev.epoch > epoch) epoch = rev.epoch
        }
        return epoch
    }

    fun registerGrant(grant: GrantRecord, now: Long): GrantRecord {
        val verified = verifyGrant(grant, now)
        if (verified.revocationEpoch < revocationEpochFor(verified.granteeIdentityId)) {
            throw AtenaSecurityException("grant predates revocation epoch")
        }
        val existing = grants[verified.grantId]
        if (existing != null) {
            if (existing == verified) return existing
            if (existing.opId == verified.opId) return existing
            throw AtenaSecurityException("conflicting grant for id ${verified.grantId}")
        }
        if (verified.opId.isNotEmpty() && !appliedOps.add(verified.opId)) {
            // Idempotent retransmission of an already applied op.
            return grants.values.firstOrNull { it.opId == verified.opId } ?: verified
        }
        grants[verified.grantId] = verified
        return verified
    }

    fun verifyGrant(grant: GrantRecord, now: Long): GrantRecord {
        if (grant.expiresAt > 0L && now > grant.expiresAt) throw AtenaSecurityException("grant expired")
        if (grant.authorityEpoch < authorityEpoch) throw AtenaSecurityException("grant authority epoch rollback")
        if (grant.signature.isBlank()) throw AtenaSecurityException("grant not signed")
        val sig = Encoding.unb64(grant.signature)
        val bytes = grant.signingBytes()
        val rootIssuer = grant.issuerIdentityId == pinned.authorityId || grant.issuerDeviceId == pinned.authorityId
        if (rootIssuer) {
            if (!rootPublic.verify(bytes, sig)) throw AtenaSecurityException("invalid root grant signature")
        } else {
            val issuer = certificates[grant.issuerIdentityId]
                ?: throw AtenaSecurityException("unknown grant issuer")
            val verifiedIssuer = verifyCertificate(issuer, now)
            if (!verifiedIssuer.hasCapability(KeyCapability.AUTHORIZE)) {
                throw AtenaSecurityException("grant issuer lacks AUTHORIZE")
            }
            if (isRevoked(verifiedIssuer.identityId, verifiedIssuer.deviceId)) {
                throw AtenaSecurityException("grant issuer is revoked")
            }
            if (!Ed25519PublicKey.fromEncoded(verifiedIssuer.signPublicKey).verify(bytes, sig)) {
                throw AtenaSecurityException("invalid grant signature")
            }
        }
        if (isRevoked(grant.granteeIdentityId, grant.granteeDeviceId)) {
            throw AtenaSecurityException("grantee is revoked")
        }
        if (grant.grantId in revokedGrants) throw AtenaSecurityException("grant revoked")
        return grant
    }

    fun authorize(
        grant: GrantRecord,
        capability: KeyCapability,
        appId: String? = null,
        atenaId: String? = null,
        contract: String? = null,
        now: Long = 0L
    ): GrantRecord {
        val verified = verifyGrant(grant, now)
        if (!verified.has(capability)) throw AtenaSecurityException("grant lacks $capability")
        if (appId != null && verified.appId != "*" && verified.appId != appId) {
            throw AtenaSecurityException("grant app scope mismatch")
        }
        if (atenaId != null && verified.atenaId != "*" && verified.atenaId != atenaId) {
            throw AtenaSecurityException("grant atena scope mismatch")
        }
        if (contract != null && verified.contract != "*" && verified.contract != contract) {
            throw AtenaSecurityException("grant contract scope mismatch")
        }
        if (verified.revocationEpoch < revocationEpochFor(verified.granteeIdentityId)) {
            throw AtenaSecurityException("grant predates revocation epoch")
        }
        return verified
    }

    fun applyRevocation(revocation: RevocationRecord, now: Long): RevocationRecord {
        if (revocation.signature.isBlank()) throw AtenaSecurityException("revocation not signed")
        val sig = Encoding.unb64(revocation.signature)
        val bytes = revocation.signingBytes()
        val rootIssuer = revocation.issuerIdentityId == pinned.authorityId || revocation.issuerDeviceId == pinned.authorityId
        if (rootIssuer) {
            if (!rootPublic.verify(bytes, sig)) throw AtenaSecurityException("invalid root revocation signature")
        } else {
            val issuer = certificates[revocation.issuerIdentityId]
                ?: throw AtenaSecurityException("unknown revocation issuer")
            val verifiedIssuer = verifyCertificate(issuer, now)
            if (!verifiedIssuer.hasCapability(KeyCapability.AUTHORIZE)) {
                throw AtenaSecurityException("revocation issuer lacks AUTHORIZE")
            }
            if (isRevoked(verifiedIssuer.identityId, verifiedIssuer.deviceId)) {
                throw AtenaSecurityException("revoked device cannot revoke another")
            }
            if (!Ed25519PublicKey.fromEncoded(verifiedIssuer.signPublicKey).verify(bytes, sig)) {
                throw AtenaSecurityException("invalid revocation signature")
            }
        }
        if (revocation.epoch <= revocationEpoch) {
            val existing = revocations.values.firstOrNull { it.revocationId == revocation.revocationId }
            if (existing != null && existing.opId == revocation.opId) return existing
            throw AtenaSecurityException("revocation epoch is not monotonic")
        }
        if (revocation.epoch > authorityEpoch + 1_000_000L) throw AtenaSecurityException("revocation epoch out of range")
        revocationEpoch = revocation.epoch
        revocations[revocation.revocationId] = revocation
        if (revocation.targetIdentityId.isNotBlank()) revokedIdentities.add(revocation.targetIdentityId)
        if (revocation.targetDeviceId.isNotBlank()) revokedDevices.add(revocation.targetDeviceId)
        if (revocation.grantId.isNotBlank()) revokedGrants.add(revocation.grantId)
        return revocation
    }

    fun effectivePolicy(
        developer: AuthorizationPolicy,
        user: AuthorizationPolicy?,
        devicePolicy: AuthorizationPolicy,
        grantPolicy: AuthorizationPolicy?
    ): AuthorizationPolicy {
        val userOrDevice = user ?: devicePolicy
        val first = AuthorizationPolicy.effective(developer, userOrDevice, devicePolicy)
        return AuthorizationPolicy.effective(developer, userOrDevice, grantPolicy ?: first)
    }
}
