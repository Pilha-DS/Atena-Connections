/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.security

import com.openappslabs.atena.security.AuthorizationPolicy
import com.openappslabs.atena.security.ContextIds
import com.openappslabs.atena.security.CryptoRandom
import com.openappslabs.atena.security.DeviceCertificate
import com.openappslabs.atena.security.DeviceIdentity
import com.openappslabs.atena.security.EncryptedVault
import com.openappslabs.atena.security.EnvelopeHeader
import com.openappslabs.atena.security.FileBackedKeyProtector
import com.openappslabs.atena.security.GrantRecord
import com.openappslabs.atena.security.IdentityAuthority
import com.openappslabs.atena.security.InMemoryKeyringPersistence
import com.openappslabs.atena.security.KeyCapability
import com.openappslabs.atena.security.KeyEnvelope
import com.openappslabs.atena.security.Keyring
import com.openappslabs.atena.security.KeyProtector
import com.openappslabs.atena.security.LocalPairing
import com.openappslabs.atena.security.LocalPairingApproval
import com.openappslabs.atena.security.LocalPairingOffer
import com.openappslabs.atena.security.LocalPairingRequest
import com.openappslabs.atena.security.LocalPairingRequestState
import com.openappslabs.atena.security.LocalPairingResponse
import com.openappslabs.atena.security.LocalPairingResult
import com.openappslabs.atena.security.PinnedAuthority
import com.openappslabs.atena.security.ProtectedAuthorityStore
import com.openappslabs.atena.security.ProtectedIdentityStore
import com.openappslabs.atena.security.ProtectedKeyringPersistence
import com.openappslabs.atena.security.ProtectedStateStore
import com.openappslabs.atena.security.RecoveryCoordinator
import com.openappslabs.atena.security.RecoveryResult
import com.openappslabs.atena.security.RecoverySecret
import com.openappslabs.atena.security.RecoveryVault
import com.openappslabs.atena.security.RevocationImpact
import com.openappslabs.atena.security.RevocationRecord
import com.openappslabs.atena.security.RollbackWitness
import com.openappslabs.atena.security.SecurityClock
import com.openappslabs.atena.security.SecurityPolicy
import com.openappslabs.atena.security.SecurityProfile
import com.openappslabs.atena.security.SecurityState
import com.openappslabs.atena.security.SecurityVerifier
import com.openappslabs.atena.security.VaultClientState
import com.openappslabs.atena.security.VaultKdfConfig
import com.openappslabs.atena.security.buildVaultPayload
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import java.nio.file.Path

/** Opt-in configuration of the SDK Security Core. LEGACY remains the default profile. */
data class SecurityOptions(
    val enabled: Boolean = false,
    val deviceId: String = "",
    val accountId: String = "local",
    /** Scope used for content contexts: SYNC (default) or HUB. */
    val scope: String = "SYNC",
    val storageDirectory: Path? = null,
    val protector: KeyProtector? = null,
    val rollbackWitness: RollbackWitness? = null,
    val pinnedAuthority: PinnedAuthority? = null,
    val policy: AuthorizationPolicy = AuthorizationPolicy.UNIVERSAL,
    val authorityEpoch: Long = 1L,
    val clock: SecurityClock = SecurityClock.System
)

/** Outcome exposed to the recovery UI; the secret is shown once and redacted in logs. */
data class RecoveryVaultCreation(
    val vault: EncryptedVault,
    val secret: RecoverySecret
)

@Serializable
private data class SdkSecurityState(
    val certificate: DeviceCertificate? = null,
    val trustedCertificates: List<DeviceCertificate> = emptyList(),
    val grants: List<GrantRecord> = emptyList(),
    val revocations: List<RevocationRecord> = emptyList(),
    val pinnedAuthority: PinnedAuthority? = null,
    val vaultId: String? = null,
    val vaultVersion: Long = 0L
)

/**
 * High-level SDK facade of the Security Core. Apps use only these operations
 * and never receive key getters; key material stays inside this module.
 */
class SdkSecurityManager(val options: SecurityOptions) {
    private val lock = Any()
    private val stateStore: ProtectedStateStore?
    private val authorityStore: ProtectedAuthorityStore?
    private val identityStore: ProtectedIdentityStore?
    private val keyringPersistence: com.openappslabs.atena.security.KeyringPersistence

    private val effectiveDeviceId: String = options.deviceId.ifBlank { "local-device" }
    internal val device: DeviceIdentity
    internal var authority: IdentityAuthority? = null
        private set
    internal var verifier: SecurityVerifier = SecurityVerifier(
        options.pinnedAuthority ?: PinnedAuthority(
            accountId = options.accountId,
            authorityId = "pending",
            rootPublicKey = ""
        )
    )
        private set
    internal val keyring: Keyring
    internal fun certificateForTesting(): DeviceCertificate? = state.certificate

    /** Public certificate of this device (contains only public keys and capabilities). */
    fun ownCertificate(): DeviceCertificate? = state.certificate
    private var state: SdkSecurityState = SdkSecurityState()
    private val envelopeJson = Json {
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = true
    }

    val identityId: String get() = device.identityId
    val deviceId: String get() = device.deviceId
    val authorityId: String? get() = authority?.authorityId

    init {
        val dir = options.storageDirectory
        if (dir != null) {
            val protector = options.protector ?: FileBackedKeyProtector(dir.resolve("key-protector.key"))
            val store = ProtectedStateStore(dir.resolve("protected"), protector, options.rollbackWitness)
            stateStore = store
            authorityStore = ProtectedAuthorityStore(store)
            identityStore = ProtectedIdentityStore(store)
            keyringPersistence = ProtectedKeyringPersistence(store)
        } else {
            stateStore = null
            authorityStore = null
            identityStore = null
            keyringPersistence = InMemoryKeyringPersistence()
        }
        device = identityStore?.loadOrCreate(effectiveDeviceId) ?: DeviceIdentity.generate(effectiveDeviceId)
        val now = options.clock.now()
        state = loadState() ?: SdkSecurityState()
        val statePinned = state.pinnedAuthority
        val storedAuthority = if (authorityStore != null && authorityStore.exists()) {
            authorityStore.loadOrCreate(options.accountId, options.authorityEpoch, now)
        } else null
        authority = when {
            statePinned != null -> storedAuthority?.takeIf { it.authorityId == statePinned.authorityId }
            storedAuthority != null -> storedAuthority
            options.pinnedAuthority != null -> null
            authorityStore != null -> authorityStore.loadOrCreate(options.accountId, options.authorityEpoch, now)
            else -> IdentityAuthority.create(options.accountId, options.authorityEpoch)
        }
        val activeAuthority = authority
        val verifierPinned = statePinned ?: activeAuthority?.pinned(now) ?: options.pinnedAuthority
            ?: throw IllegalArgumentException("security requires an authority or pinnedAuthority")
        if (state.pinnedAuthority == null && statePinned == null &&
            (options.pinnedAuthority != null || activeAuthority == null)
        ) {
            state = state.copy(pinnedAuthority = verifierPinned)
        }
        verifier = SecurityVerifier(verifierPinned)
        keyring = Keyring(device, options.clock, activeAuthority, keyringPersistence, 0L)
        restoreVerifier(state, now)
        if (activeAuthority != null && state.certificate == null) {
            ensureOwnAuthorization(now)
        }
    }

    private fun loadState(): SdkSecurityState? {
        val store = stateStore ?: return null
        if (!store.exists(STATE_COMPONENT)) return null
        val raw = store.load(STATE_COMPONENT)
        return runCatching {
            envelopeJson.decodeFromString(SdkSecurityState.serializer(), raw.toString(Charsets.UTF_8))
        }.getOrElse { throw com.openappslabs.atena.security.AtenaSecurityException("corrupt SDK security state", it) }
    }

    private fun saveState() {
        val store = stateStore ?: return
        store.save(STATE_COMPONENT, envelopeJson.encodeToString(SdkSecurityState.serializer(), state).toByteArray(Charsets.UTF_8))
    }

    private fun restoreVerifier(current: SdkSecurityState, now: Long) {
        val pending = (listOfNotNull(current.certificate) + current.trustedCertificates)
            .distinctBy { it.identityId }
            .toMutableList()
        var progress = true
        while (pending.isNotEmpty() && progress) {
            progress = false
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                val cert = iterator.next()
                if (runCatching { verifier.registerCertificate(cert, now) }.isSuccess) {
                    iterator.remove()
                    progress = true
                }
            }
        }
        for (grant in current.grants) {
            runCatching { verifier.registerGrant(grant, now) }
        }
        for (revocation in current.revocations.sortedBy { it.epoch }) {
            runCatching { verifier.applyRevocation(revocation, now) }
        }
    }

    private fun ensureOwnAuthorization(now: Long) {
        val root = authority ?: return
        if (state.certificate != null && state.grants.isNotEmpty()) return
        val capabilities = setOf(
            KeyCapability.READ,
            KeyCapability.WRITE,
            KeyCapability.HISTORY,
            KeyCapability.AUTHORIZE,
            KeyCapability.RECOVERY
        )
        val certificate = state.certificate ?: root.issueCertificate(
            subject = device,
            capabilities = capabilities,
            policy = options.policy,
            issuedAt = now,
            authorityEpoch = root.epoch
        )
        runCatching { verifier.registerCertificate(certificate, now) }
        val grants = if (state.grants.isEmpty()) listOf(
            root.signGrant(
                GrantRecord(
                    grantId = "grant_" + com.openappslabs.atena.security.Encoding.sha256Hex(
                        "atena/v2/base-grant|${root.accountId}|${device.identityId}|${options.scope}".toByteArray()
                    ).take(32),
                    opId = "grant-init:${device.identityId}:${options.scope}",
                    accountId = options.accountId,
                    appId = "*",
                    atenaId = "*",
                    contract = "*",
                    scope = options.scope,
                    granteeIdentityId = device.identityId,
                    granteeDeviceId = device.deviceId,
                    capabilities = capabilities.map { it.name }.sorted(),
                    policy = options.policy,
                    authorityEpoch = root.epoch,
                    revocationEpoch = verifier.revocationEpoch,
                    issuedAt = now
                )
            )
        ) else state.grants
        for (grant in grants) {
            runCatching { verifier.registerGrant(grant, now) }
        }
        state = state.copy(certificate = certificate, grants = grants)
        saveState()
    }

    fun contextIdFor(appId: String, atenaId: String, contract: String): String = when (options.scope.uppercase()) {
        "HUB" -> ContextIds.hubContent(options.accountId, appId, atenaId, contract)
        else -> ContextIds.syncContent(appId, atenaId, contract)
    }

    private fun ensureContext(appId: String, atenaId: String, contract: String, now: Long): String {
        val contextId = contextIdFor(appId, atenaId, contract)
        if (keyring.findContext(contextId) == null) {
            ensureOwnAuthorization(now)
            keyring.createContext(
                scope = options.scope,
                appId = appId,
                atenaId = atenaId,
                contract = contract,
                accountId = options.accountId,
                contextId = contextId,
                provenance = com.openappslabs.atena.security.KeyProvenance.PAIRING_DIRECT,
                now = now
            )
        }
        return contextId
    }

    /** Seals a snapshot into an envelope v2 and signs it with the device identity. */
    @Synchronized
    fun sealSnapshot(
        appId: String,
        atenaId: String,
        contract: String,
        data: JsonElement,
        updatedAt: Long,
        revision: Long,
        operationId: String = "",
        now: Long = options.clock.now()
    ): JsonElement {
        ensureOwnAuthorization(now)
        val contextId = ensureContext(appId, atenaId, contract, now)
        if (keyring.rotationDue(contextId, now)) {
            keyring.maybeRotate(contextId, verifier = verifier, now = now)
        }
        val header = EnvelopeHeader(
            appId = appId,
            atenaId = atenaId,
            contract = contract,
            updatedAt = updatedAt,
            originDeviceId = device.deviceId,
            revision = revision,
            opId = operationId,
            sequence = revision,
            securityProfile = SecurityProfile.SECURE.name,
            securityVersion = SecurityPolicy.ENVELOPE_VERSION,
            policyEpoch = SecurityPolicy.POLICY_VERSION.toLong(),
            revocationEpoch = verifier.revocationEpoch,
            expiresAt = 0L,
            contentKind = "snapshot"
        )
        val envelope = keyring.sealData(
            contextId = contextId,
            plaintext = data.toString().toByteArray(Charsets.UTF_8),
            header = header,
            verifier = verifier,
            now = now
        )
        return envelopeJson.encodeToJsonElement(com.openappslabs.atena.security.SecureEnvelope.serializer(), envelope)
    }

    /** Verifies and opens an envelope v2 for the app/snapshot caller. */
    @Synchronized
    fun openSnapshot(
        appId: String,
        atenaId: String,
        contract: String,
        data: JsonElement,
        now: Long = options.clock.now()
    ): JsonElement {
        val envelope = runCatching {
            envelopeJson.decodeFromJsonElement(com.openappslabs.atena.security.SecureEnvelope.serializer(), data)
        }.getOrElse { throw com.openappslabs.atena.security.AtenaSecurityException("invalid secure envelope", it) }
        val contextId = contextIdFor(appId, atenaId, contract)
        if (envelope.contextId != contextId) {
            throw com.openappslabs.atena.security.AtenaSecurityException("envelope context mismatch")
        }
        if (envelope.header.appId != appId || envelope.header.atenaId != atenaId || envelope.header.contract != contract) {
            throw com.openappslabs.atena.security.AtenaSecurityException("envelope metadata mismatch")
        }
        if (keyring.findContext(contextId) == null) {
            throw com.openappslabs.atena.security.AtenaSecurityException("recovery required for generation ${envelope.generation}")
        }
        val senderCert = verifier.certificate(envelope.senderIdentityId)
            ?: throw com.openappslabs.atena.security.AtenaSecurityException("unknown envelope sender")
        val plaintext = keyring.openData(
            contextId = contextId,
            envelope = envelope,
            senderCertificate = senderCert,
            verifier = verifier,
            minimumGeneration = 1L,
            now = now
        )
        return runCatching { envelopeJson.parseToJsonElement(plaintext.toString(Charsets.UTF_8)) }
            .getOrElse { throw com.openappslabs.atena.security.AtenaSecurityException("invalid envelope payload", it) }
    }

    /** Capabilities granted to the local device for this stream, without exposing key material. */
    @Synchronized
    fun permissions(
        appId: String,
        atenaId: String,
        contract: String,
        now: Long = options.clock.now()
    ): Set<KeyCapability> {
        val contextId = contextIdFor(appId, atenaId, contract)
        if (keyring.findContext(contextId) == null) return emptySet()
        if (keyring.isLocalRevoked(contextId)) return emptySet()
        val current = runCatching { keyring.currentRecord(contextId) }.getOrNull() ?: return emptySet()
        val result = linkedSetOf<KeyCapability>()
        result += KeyCapability.READ
        if (current.provenance.canWriteCurrent && !current.historyOnly && current.syncAllowed) {
            result += KeyCapability.WRITE
        }
        if (keyring.keyGenerationCount(contextId) > 1 || current.historyOnly || !current.provenance.canWriteCurrent) {
            result += KeyCapability.HISTORY
        }
        return result
    }

    @Synchronized
    fun securityState(
        appId: String,
        atenaId: String,
        contract: String,
        now: Long = options.clock.now()
    ): SecurityState {
        val contextId = contextIdFor(appId, atenaId, contract)
        if (keyring.findContext(contextId) == null) return SecurityState.PAIRING_REQUIRED
        return keyring.securityState(contextId, now)
    }

    /** Worst security state across known contexts; never changes transport lifecycle. */
    @Synchronized
    fun overallSecurityState(now: Long = options.clock.now()): String {
        val ids = keyring.contextIds()
        if (ids.isEmpty()) return SecurityState.SECURE.name
        val states = ids.map { keyring.securityState(it, now) }
        val worst = states.maxByOrNull { stateRank(it) } ?: SecurityState.SECURE
        return worst.name
    }

    private fun stateRank(state: SecurityState): Int = when (state) {
        SecurityState.SECURE -> 0
        SecurityState.PAIRING_REQUIRED -> 1
        SecurityState.AUTHORIZATION_REQUIRED -> 2
        SecurityState.KEY_EXPIRED -> 3
        SecurityState.RECOVERY_REQUIRED -> 4
        SecurityState.DEVICE_REVOKED -> 5
    }

    /** Manual rotation driver; returns true when a new generation was committed. */
    @Synchronized
    fun rotateIfDue(
        appId: String,
        atenaId: String,
        contract: String,
        events: List<com.openappslabs.atena.security.SecurityEvent> = emptyList(),
        now: Long = options.clock.now()
    ): Boolean {
        val contextId = ensureContext(appId, atenaId, contract, now)
        return keyring.maybeRotate(contextId, events, verifier = verifier, now = now) != null
    }

    /** Revokes a device and rotates affected contexts immediately (early rotation). */
    @Synchronized
    fun revokeDevice(deviceId: String, reason: String = "USER_REVOKED", now: Long = options.clock.now()): RevocationImpact {
        val root = authority ?: throw com.openappslabs.atena.security.AtenaSecurityException("authority unavailable")
        val record = RevocationRecord(
            revocationId = "rev_" + CryptoRandom.id(12),
            opId = "revoke:$deviceId:$now",
            accountId = options.accountId,
            targetDeviceId = deviceId,
            epoch = verifier.revocationEpoch + 1L,
            reason = reason,
            issuedAt = now
        )
        val signed = root.signRevocation(record)
        val impact = keyring.applyRevocation(signed, verifier, now = now)
        state = state.copy(revocations = state.revocations + signed)
        saveState()
        if (impact.needsEarlyRotation) {
            for (contextId in keyring.contextIds()) {
                runCatching {
                    keyring.rotate(contextId, reason = "DEVICE_REVOKED", verifier = verifier, now = now)
                }
            }
        }
        return impact
    }

    /** Applies a revocation received from another trusted device or the Hub. */
    @Synchronized
    fun applyRevocation(revocation: RevocationRecord, now: Long = options.clock.now()): RevocationImpact {
        val impact = keyring.applyRevocation(revocation, verifier, now = now)
        if (state.revocations.none { it.revocationId == revocation.revocationId }) {
            state = state.copy(revocations = state.revocations + revocation)
            saveState()
        }
        return impact
    }

    @Synchronized
    fun createRecoveryVault(
        secret: RecoverySecret = RecoverySecret.generate(),
        passphrase: String? = null,
        now: Long = options.clock.now(),
        kdfConfig: VaultKdfConfig = VaultKdfConfig()
    ): RecoveryVaultCreation {
        val root = authority ?: throw com.openappslabs.atena.security.AtenaSecurityException("authority unavailable")
        val vaultId = state.vaultId ?: ("vault_" + CryptoRandom.id(16))
        val version = state.vaultVersion + 1L
        val payload = buildVaultPayload(options.accountId, root, keyring, verifier.revocationEpoch, now)
        val vault = RecoveryVault.create(
            payload = payload,
            secret = secret,
            passphrase = passphrase,
            vaultId = vaultId,
            version = version,
            authorityEpoch = root.epoch,
            policyVersion = SecurityPolicy.POLICY_VERSION,
            now = now,
            kdfConfig = kdfConfig
        )
        state = state.copy(vaultId = vaultId, vaultVersion = version)
        saveState()
        return RecoveryVaultCreation(vault, secret)
    }

    /** Opens a vault with the client-side secret and restores contexts without exposing keys. */
    @Synchronized
    fun recoverFromVault(
        vault: EncryptedVault,
        secret: RecoverySecret,
        passphrase: String? = null,
        minVersion: Long = 1L,
        minAuthorityEpoch: Long = 1L,
        clientState: VaultClientState? = null,
        now: Long = options.clock.now()
    ): RecoveryResult {
        val result = RecoveryCoordinator(verifier, keyring).recover(
            vault = vault,
            secret = secret,
            passphrase = passphrase,
            minVersion = minVersion,
            minAuthorityEpoch = minAuthorityEpoch,
            state = clientState,
            now = now
        )
        authority = result.authority
        authorityStore?.save(result.authority)
        if (state.certificate == null) {
            ensureOwnAuthorization(now)
        }
        state = state.copy(
            vaultId = vault.vaultId,
            vaultVersion = maxOf(state.vaultVersion, vault.version),
            pinnedAuthority = state.pinnedAuthority ?: verifier.pinned
        )
        saveState()
        return result
    }

    /** Local pairing offer containing the QR out-of-band secret. */
    @Synchronized
    fun createPairingOffer(
        contextId: String,
        now: Long = options.clock.now(),
        ttlMs: Long = 5L * 60L * 1000L
    ): LocalPairingOffer = LocalPairing.createOffer(device, contextId, now, ttlMs)

    @Synchronized
    fun createPairingRequest(
        offer: LocalPairingOffer,
        now: Long = options.clock.now()
    ): LocalPairingRequestState = LocalPairing.createRequest(offer, device, now)

    /** Approves a pairing request after human SAS confirmation and returns the encrypted response. */
    @Synchronized
    fun approveLocalPairing(
        offer: LocalPairingOffer,
        request: LocalPairingRequest,
        confirmedSas: String,
        capabilities: Set<KeyCapability>,
        grantTemplates: List<GrantRecord>,
        now: Long = options.clock.now(),
        policy: AuthorizationPolicy = options.policy
    ): LocalPairingApproval {
        ensureOwnAuthorization(now)
        val root = authority ?: throw com.openappslabs.atena.security.AtenaSecurityException("authority unavailable")
        val ownCert = state.certificate
            ?: throw com.openappslabs.atena.security.AtenaSecurityException("missing device certificate")
        val approval = LocalPairing.approve(
            offer = offer,
            request = request,
            approverAuthority = root,
            approver = device,
            approverCertificate = ownCert,
            verifier = verifier,
            confirmedSas = confirmedSas,
            capabilities = capabilities,
            policy = policy,
            grantTemplates = grantTemplates,
            now = now
        )
        state = state.copy(trustedCertificates = state.trustedCertificates + approval.certificate)
        saveState()
        return approval
    }

    @Synchronized
    fun acceptLocalPairing(
        offer: LocalPairingOffer,
        requestState: LocalPairingRequestState,
        response: LocalPairingResponse,
        now: Long = options.clock.now()
    ): LocalPairingResult {
        val result = LocalPairing.complete(offer, requestState, response, device, now)
        authority = null
        verifier = result.verifier
        state = state.copy(
            certificate = result.certificate,
            grants = result.grants,
            trustedCertificates = listOfNotNull(result.issuerCertificate),
            pinnedAuthority = result.pinnedAuthority
        )
        saveState()
        return result
    }

    /** Registers a paired/remote device certificate (and optional grants) for envelope verification. */
    @Synchronized
    fun registerTrustedCertificate(
        certificate: DeviceCertificate,
        grants: List<GrantRecord> = emptyList(),
        now: Long = options.clock.now()
    ): Boolean {
        if (certificate.authorityId != verifier.pinned.authorityId) return false
        verifier.registerCertificate(certificate, now)
        for (grant in grants) {
            runCatching { verifier.registerGrant(grant, now) }
        }
        val certs = if (state.trustedCertificates.any { it.identityId == certificate.identityId }) {
            state.trustedCertificates
        } else {
            state.trustedCertificates + certificate
        }
        val allGrants = (state.grants + grants).distinctBy { it.grantId }
        state = state.copy(trustedCertificates = certs, grants = allGrants)
        saveState()
        return true
    }

    /** Opens a key envelope addressed to this device after pairing/authorization. */
    @Synchronized
    fun receiveKeyEnvelope(
        appId: String,
        atenaId: String,
        contract: String,
        envelope: KeyEnvelope,
        senderCertificate: DeviceCertificate,
        now: Long = options.clock.now()
    ): com.openappslabs.atena.security.KeyRecord {
        val contextId = contextIdFor(appId, atenaId, contract)
        keyring.registerContextMetadata(
            contextId = contextId,
            scope = options.scope,
            appId = appId,
            atenaId = atenaId,
            contract = contract,
            accountId = options.accountId
        )
        val grant = state.grants.firstOrNull { it.grantId == envelope.grantId }
            ?: throw com.openappslabs.atena.security.AtenaSecurityException("key envelope grant not found")
        return keyring.openKeyEnvelope(
            contextId = contextId,
            envelope = envelope,
            grant = grant,
            senderCertificate = senderCertificate,
            verifier = verifier,
            now = now
        )
    }

    fun defaultGrantTemplate(scope: String = options.scope): GrantRecord = GrantRecord(
        grantId = "grant_" + CryptoRandom.id(16),
        opId = "grant:" + CryptoRandom.id(16),
        accountId = options.accountId,
        scope = scope,
        capabilities = listOf(
            KeyCapability.READ.name,
            KeyCapability.WRITE.name,
            KeyCapability.HISTORY.name
        )
    )

    companion object {
        private const val STATE_COMPONENT = "security_state"
    }
}
