/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.security

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.util.TreeMap

/** Deterministic context identifiers with explicit namespaces. */
object ContextIds {
    fun embedded(appId: String, atenaId: String, contract: String, identityA: String, identityB: String): String {
        val pair = listOf(identityA, identityB).sorted()
        return contextId("embedded", appId, atenaId, contract, pair[0], pair[1])
    }

    fun syncContent(appId: String, atenaId: String, contract: String): String =
        contextId("sync", appId, atenaId, contract)

    fun syncChannel(instanceA: String, instanceB: String): String {
        val pair = listOf(instanceA, instanceB).sorted()
        return contextId("sync-channel", pair[0], pair[1])
    }

    fun hubContent(accountId: String, appId: String, atenaId: String, contract: String): String =
        contextId("hub", accountId, appId, atenaId, contract)

    private fun contextId(vararg parts: String): String {
        val framed = parts.joinToString("|") { part ->
            val bytes = part.toByteArray(Charsets.UTF_8)
            "${bytes.size}:$part"
        }
        return "ctx_" + Encoding.sha256Hex("atena/v2/context|$framed".toByteArray(Charsets.UTF_8))
    }
}

enum class SecurityEvent(val earlyRotation: Boolean) {
    DEVICE_REVOKED(true),
    INTEGRITY_VIOLATION(true),
    COMPROMISE_SUSPECTED(true),
    POLICY_CHANGE(true),
    CRYPTO_FAILURE(true),
    NETWORK_FAILURE(false),
    TRANSPORT_ERROR(false)
}

class KeyRecord internal constructor(
    val contextId: String,
    val generation: Long,
    val keyId: String,
    private val keyBytes: ByteArray,
    private val successionBytes: ByteArray?,
    val provenance: KeyProvenance,
    val createdAt: Long,
    val activatedAt: Long,
    val syncAllowed: Boolean,
    val historyOnly: Boolean,
    val rotationReason: String = ""
) {
    val canSucceed: Boolean get() = successionBytes != null && provenance.canSucceed
    val hasSuccessionCapability: Boolean get() = successionBytes != null
    val rotationDueAt: Long get() = activatedAt + SecurityPolicy.ROTATION_DAYS * SecurityPolicy.DAY_MS

    internal fun contentKey(): ByteArray = keyBytes.copyOf()
    internal fun successionKey(): ByteArray? = successionBytes?.copyOf()
    internal fun sameMaterial(other: KeyRecord): Boolean =
        keyId == other.keyId && keyBytes.contentEquals(other.keyBytes) &&
            ((successionBytes == null && other.successionBytes == null) ||
                (successionBytes != null && other.successionBytes != null &&
                    successionBytes.contentEquals(other.successionBytes)))

    /** Marks a superseded generation as historical/read-only. */
    internal fun asHistoryOnly(): KeyRecord = KeyRecord(
        contextId = contextId,
        generation = generation,
        keyId = keyId,
        keyBytes = keyBytes.copyOf(),
        successionBytes = successionBytes?.copyOf(),
        provenance = provenance,
        createdAt = createdAt,
        activatedAt = activatedAt,
        syncAllowed = false,
        historyOnly = true,
        rotationReason = rotationReason
    )

    internal fun toDto(): KeyRecordDto = KeyRecordDto(
        contextId = contextId,
        generation = generation,
        keyId = keyId,
        key = Encoding.b64(keyBytes),
        succession = successionBytes?.let(Encoding::b64),
        provenance = provenance.name,
        createdAt = createdAt,
        activatedAt = activatedAt,
        syncAllowed = syncAllowed,
        historyOnly = historyOnly,
        rotationReason = rotationReason
    )

    override fun toString(): String = "KeyRecord($contextId, g=$generation, keyId=$keyId, provenance=$provenance)"

    companion object {
        internal fun fromDto(dto: KeyRecordDto): KeyRecord = KeyRecord(
            contextId = dto.contextId,
            generation = dto.generation,
            keyId = dto.keyId,
            keyBytes = Encoding.unb64(dto.key),
            successionBytes = dto.succession?.let(Encoding::unb64),
            provenance = KeyProvenance.parse(dto.provenance),
            createdAt = dto.createdAt,
            activatedAt = dto.activatedAt,
            syncAllowed = dto.syncAllowed,
            historyOnly = dto.historyOnly,
            rotationReason = dto.rotationReason
        )
    }
}

@Serializable
internal data class KeyRecordDto(
    val contextId: String,
    val generation: Long,
    val keyId: String,
    val key: String,
    val succession: String? = null,
    val provenance: String,
    val createdAt: Long,
    val activatedAt: Long,
    val syncAllowed: Boolean,
    val historyOnly: Boolean,
    val rotationReason: String = ""
)

@Serializable
data class ConsumedRecoveryDto(
    val recordId: String,
    val toGeneration: Long,
    val toKeyId: String,
    val consumedAt: Long
)

@Serializable
internal data class PendingRotationDto(
    val proposal: RotationProposal,
    val commit: RotationCommit,
    val successorKey: KeyRecordDto,
    val recoveryRecord: RecoveryRecord
)

@Serializable
internal data class ContextStateDto(
    val contextId: String,
    val scope: String,
    val appId: String,
    val atenaId: String,
    val contract: String,
    val relationId: String? = null,
    val accountId: String? = null,
    val currentGeneration: Long = 0,
    val knownLatestGeneration: Long = 0,
    val generations: List<KeyRecordDto> = emptyList(),
    val nonces: Map<String, NonceState> = emptyMap(),
    val recoveryRecords: Map<String, RecoveryRecord> = emptyMap(),
    val consumedRecoveries: Map<String, ConsumedRecoveryDto> = emptyMap(),
    val rotationCommits: Map<String, RotationCommit> = emptyMap(),
    val lastRevocationEpoch: Long = 0,
    val revokedLocal: Boolean = false,
    val revokedDevices: Set<String> = emptySet(),
    val pendingRotation: PendingRotationDto? = null
)

@Serializable
internal data class KeyringStateDto(
    val version: Int = 1,
    val device: IdentitySeeds,
    val contexts: List<ContextStateDto> = emptyList()
)

class KeyContext internal constructor(
    val contextId: String,
    val scope: String,
    val appId: String,
    val atenaId: String,
    val contract: String,
    val relationId: String? = null,
    val accountId: String? = null
) {
    internal val generations = TreeMap<Long, KeyRecord>()
    internal val nonces = HashMap<String, NonceState>()
    internal val recoveryRecords = LinkedHashMap<String, RecoveryRecord>()
    internal val consumedRecoveries = LinkedHashMap<String, ConsumedRecoveryDto>()
    internal val rotationCommits = LinkedHashMap<String, RotationCommit>()
    internal val revokedDevices = HashSet<String>()
    internal var currentGeneration: Long = 0
    internal var knownLatestGeneration: Long = 0
    internal var lastRevocationEpoch: Long = 0
    internal var revokedLocal: Boolean = false
    internal var pendingRotation: PendingRotationDto? = null

    internal fun toDto(): ContextStateDto = ContextStateDto(
        contextId = contextId,
        scope = scope,
        appId = appId,
        atenaId = atenaId,
        contract = contract,
        relationId = relationId,
        accountId = accountId,
        currentGeneration = currentGeneration,
        knownLatestGeneration = knownLatestGeneration,
        generations = generations.values.map { it.toDto() },
        nonces = nonces.toMap(),
        recoveryRecords = recoveryRecords.toMap(),
        consumedRecoveries = consumedRecoveries.toMap(),
        rotationCommits = rotationCommits.toMap(),
        lastRevocationEpoch = lastRevocationEpoch,
        revokedLocal = revokedLocal,
        revokedDevices = revokedDevices.toSet(),
        pendingRotation = pendingRotation
    )
}

interface KeyringPersistence {
    fun load(): ByteArray?
    fun save(state: ByteArray)
}

/** Useful for tests and embedded sessions that keep state in memory only. */
class InMemoryKeyringPersistence : KeyringPersistence {
    private var state: ByteArray? = null

    override fun load(): ByteArray? = state?.copyOf()

    override fun save(state: ByteArray) {
        this.state = state.copyOf()
    }
}

@Serializable
private data class KeyBundleDto(
    val version: Int = 1,
    val keyId: String,
    val generation: Long,
    val key: String,
    val succession: String? = null,
    val provenance: String,
    val syncAllowed: Boolean,
    val historyOnly: Boolean
)

data class RotationOutcome(
    val commit: RotationCommit,
    val recoveryRecord: RecoveryRecord,
    val envelopes: List<KeyEnvelope>,
    val record: KeyRecord
)

data class RevocationImpact(
    val localDeviceRevoked: Boolean,
    val needsEarlyRotation: Boolean,
    val revocationEpoch: Long
)

/**
 * Per-device keyring. It holds context content keys, sealed key distribution,
 * hybrid rotation, one-generation recovery and signed revocation handling.
 */
class Keyring(
    val device: DeviceIdentity,
    private val clock: SecurityClock = SecurityClock.System,
    private val authority: IdentityAuthority? = null,
    private val store: KeyringPersistence? = null,
    initialRevocationEpoch: Long = 0L
) {
    private val contexts = LinkedHashMap<String, KeyContext>()
    private var revocationEpoch: Long = initialRevocationEpoch

    init {
        val loaded = store?.load()
        if (loaded != null) {
            val state = try {
                SecurityJson.decodeFromString(KeyringStateDto.serializer(), loaded.toString(Charsets.UTF_8))
            } catch (e: Exception) {
                throw AtenaSecurityException("corrupt keyring state", e)
            }
            restore(state)
        }
    }

    fun contextIds(): Set<String> = contexts.keys.toSet()

    fun context(contextId: String): KeyContext =
        contexts[contextId] ?: throw AtenaSecurityException("unknown security context: $contextId")

    /** Creates context metadata without generating a local key (used before key-envelope import). */
    fun registerContextMetadata(
        contextId: String,
        scope: String,
        appId: String,
        atenaId: String,
        contract: String,
        relationId: String? = null,
        accountId: String? = null
    ) {
        require(contextId.isNotBlank()) { "contextId required" }
        if (contexts.containsKey(contextId)) return
        contexts[contextId] = KeyContext(
            contextId = contextId,
            scope = scope,
            appId = appId,
            atenaId = atenaId,
            contract = contract,
            relationId = relationId,
            accountId = accountId
        ).also { it.lastRevocationEpoch = revocationEpoch }
        persist()
    }

    fun findContext(contextId: String): KeyContext? = contexts[contextId]

    fun createContext(
        scope: String,
        appId: String,
        atenaId: String,
        contract: String,
        relationId: String? = null,
        accountId: String? = null,
        contextId: String = defaultContextId(scope, appId, atenaId, contract, relationId, accountId),
        provenance: KeyProvenance = KeyProvenance.PAIRING_DIRECT,
        now: Long = clock.now()
    ): KeyContext {
        require(contextId.isNotBlank()) { "contextId required" }
        contexts[contextId]?.let { return it }
        val keyId = newKeyId()
        val key = KeyRecord(
            contextId = contextId,
            generation = 1L,
            keyId = keyId,
            keyBytes = CryptoRandom.bytes(32),
            successionBytes = CryptoRandom.bytes(32),
            provenance = provenance,
            createdAt = now,
            activatedAt = now,
            syncAllowed = provenance.canWriteCurrent,
            historyOnly = !provenance.canWriteCurrent
        )
        val ctx = KeyContext(contextId, scope, appId, atenaId, contract, relationId, accountId)
        ctx.generations[1L] = key
        ctx.currentGeneration = 1L
        ctx.knownLatestGeneration = 1L
        ctx.nonces[keyId] = NonceState.fresh()
        ctx.lastRevocationEpoch = revocationEpoch
        contexts[contextId] = ctx
        persist()
        return ctx
    }

    /** Imports a context from a vault/pairing bundle (e.g. manual Hub recovery). */
    fun importContext(
        scope: String,
        appId: String,
        atenaId: String,
        contract: String,
        generation: Long,
        key: ByteArray,
        succession: ByteArray?,
        provenance: KeyProvenance,
        activatedAt: Long,
        contextId: String = defaultContextId(scope, appId, atenaId, contract, null, null),
        relationId: String? = null,
        accountId: String? = null,
        now: Long = clock.now(),
        knownLatestGeneration: Long = generation
    ): KeyRecord {
        require(contextId.isNotBlank()) { "contextId required" }
        val keyId = newKeyId()
        val record = KeyRecord(
            contextId = contextId,
            generation = generation,
            keyId = keyId,
            keyBytes = key.copyOf(),
            successionBytes = succession?.copyOf(),
            provenance = provenance,
            createdAt = now,
            activatedAt = activatedAt,
            syncAllowed = provenance.canWriteCurrent,
            historyOnly = !provenance.canWriteCurrent
        )
        val ctx = contexts.getOrPut(contextId) {
            KeyContext(contextId, scope, appId, atenaId, contract, relationId, accountId).also {
                it.lastRevocationEpoch = revocationEpoch
            }
        }
        ctx.generations[generation] = record
        ctx.currentGeneration = maxOf(ctx.currentGeneration, generation)
        ctx.knownLatestGeneration = maxOf(ctx.knownLatestGeneration, knownLatestGeneration)
        ctx.nonces[keyId] = NonceState.fresh()
        persist()
        return record
    }

    fun records(contextId: String): List<KeyRecord> = context(contextId).generations.values.toList()

    fun currentRecord(contextId: String): KeyRecord {
        val ctx = context(contextId)
        return ctx.generations[ctx.currentGeneration]
            ?: throw AtenaSecurityException("no key for current generation")
    }

    fun currentGeneration(contextId: String): Long = context(contextId).currentGeneration

    fun recoveryRecord(contextId: String, fromGeneration: Long): RecoveryRecord? =
        context(contextId).recoveryRecords["$contextId:$fromGeneration:${fromGeneration + 1}"]

    /**
     * Seals K_g (+ T_g for direct grants) for one authorized device using HPKE
     * auth and signs the envelope with the local Ed25519 identity key.
     */
    fun sealKeyForDevice(
        contextId: String,
        recipientCertificate: DeviceCertificate,
        grant: GrantRecord,
        provenance: KeyProvenance = KeyProvenance.DIRECT_GRANT,
        now: Long = clock.now(),
        expiresAt: Long = 0L,
        verifier: SecurityVerifier? = null
    ): KeyEnvelope {
        val ctx = context(contextId)
        if (ctx.revokedLocal) throw AtenaSecurityException("local device is revoked")
        if (verifier != null) {
            verifier.verifyCertificate(recipientCertificate, now)
            verifier.authorize(grant, KeyCapability.READ, ctx.appId, ctx.atenaId, ctx.contract, now)
            if (verifier.isRevoked(recipientCertificate.identityId, recipientCertificate.deviceId)) {
                throw AtenaSecurityException("recipient is revoked")
            }
        }
        if (grant.granteeIdentityId != recipientCertificate.identityId ||
            grant.granteeDeviceId != recipientCertificate.deviceId
        ) {
            throw AtenaSecurityException("grant does not belong to recipient")
        }
        if (provenance != KeyProvenance.DIRECT_GRANT && provenance != KeyProvenance.PAIRING_DIRECT) {
            throw AtenaSecurityException("key envelope cannot carry $provenance")
        }
        val key = currentRecord(contextId)
        if (!key.provenance.canWriteCurrent || key.historyOnly) {
            throw AtenaSecurityException("current key is read-only")
        }
        val succession = key.successionKey()
            ?: throw AtenaSecurityException("current key has no succession capability")
        val bundle = KeyBundleDto(
            keyId = key.keyId,
            generation = key.generation,
            key = Encoding.b64(key.contentKey()),
            succession = Encoding.b64(succession),
            provenance = provenance.name,
            syncAllowed = true,
            historyOnly = false
        )
        val effectiveRevocationEpoch = maxOf(revocationEpoch, verifier?.revocationEpoch ?: 0L)
        val base = KeyEnvelope(
            contextId = contextId,
            generation = key.generation,
            keyId = key.keyId,
            recipientIdentityId = recipientCertificate.identityId,
            recipientDeviceId = recipientCertificate.deviceId,
            senderIdentityId = device.identityId,
            senderDeviceId = device.deviceId,
            grantId = grant.grantId,
            provenance = provenance,
            authorityEpoch = maxOf(grant.authorityEpoch, verifier?.authorityEpoch ?: grant.authorityEpoch),
            revocationEpoch = effectiveRevocationEpoch,
            issuedAt = now,
            expiresAt = expiresAt,
            suite = SecurityPolicy.SUITE
        )
        val recipientKey = X25519PublicKey.fromEncoded(recipientCertificate.kexPublicKey)
        val plaintext = SecurityJson.encodeToString(KeyBundleDto.serializer(), bundle).toByteArray(Charsets.UTF_8)
        val sealed = Hpke.sealAuth(
            sender = device.agreementKeyPair(),
            recipient = recipientKey,
            info = base.hpkeInfo(),
            aad = base.aad(),
            plaintext = plaintext
        )
        val filled = base.copy(
            encapsulation = Encoding.b64(sealed.encapsulation),
            ciphertext = Encoding.b64(sealed.ciphertext)
        )
        return filled.withSignature(device.sign(filled.signingBytes()))
    }

    /** Verifies and opens a sealed key envelope addressed to the local device. */
    fun openKeyEnvelope(
        contextId: String,
        envelope: KeyEnvelope,
        grant: GrantRecord,
        senderCertificate: DeviceCertificate,
        verifier: SecurityVerifier,
        now: Long = clock.now()
    ): KeyRecord {
        val ctx = contexts.getOrPut(contextId) {
            KeyContext(
                contextId = contextId,
                scope = grant.scope,
                appId = grant.appId,
                atenaId = grant.atenaId,
                contract = grant.contract,
                relationId = null,
                accountId = grant.accountId.takeIf { it.isNotBlank() }
            ).also { it.lastRevocationEpoch = revocationEpoch }
        }
        if (ctx.revokedLocal) throw AtenaSecurityException("local device is revoked")
        if (envelope.version != SecurityPolicy.KEY_ENVELOPE_VERSION) throw AtenaSecurityException("unsupported key envelope version")
        if (envelope.suite != SecurityPolicy.SUITE) throw AtenaSecurityException("unsupported suite")
        if (envelope.contextId != contextId) throw AtenaSecurityException("key envelope context mismatch")
        if (envelope.recipientIdentityId != device.identityId || envelope.recipientDeviceId != device.deviceId) {
            throw AtenaSecurityException("key envelope addressed to another device")
        }
        if (envelope.senderIdentityId != senderCertificate.identityId || envelope.senderDeviceId != senderCertificate.deviceId) {
            throw AtenaSecurityException("key envelope sender mismatch")
        }
        val verifiedSender = verifier.verifyCertificate(senderCertificate, now)
        if (verifier.isRevoked(verifiedSender.identityId, verifiedSender.deviceId)) {
            throw AtenaSecurityException("key envelope sender is revoked")
        }
        if (envelope.revocationEpoch < maxOf(revocationEpoch, verifier.revocationEpoch)) {
            throw AtenaSecurityException("stale key envelope revocation epoch")
        }
        if (grant.granteeIdentityId != device.identityId || grant.granteeDeviceId != device.deviceId) {
            throw AtenaSecurityException("grant does not belong to local device")
        }
        if (grant.grantId != envelope.grantId) throw AtenaSecurityException("key envelope grant mismatch")
        if ((grant.appId != "*" && ctx.appId != "*" && grant.appId != ctx.appId) ||
            (grant.atenaId != "*" && ctx.atenaId != "*" && grant.atenaId != ctx.atenaId) ||
            (grant.contract != "*" && ctx.contract != "*" && grant.contract != ctx.contract)
        ) {
            throw AtenaSecurityException("key envelope context does not match grant")
        }
        verifier.authorize(grant, KeyCapability.READ, ctx.appId, ctx.atenaId, ctx.contract, now)
        if (verifier.revocationEpochFor(device.identityId) > envelope.revocationEpoch) {
            throw AtenaSecurityException("grant predates latest revocation epoch")
        }
        val senderKey = Ed25519PublicKey.fromEncoded(verifiedSender.signPublicKey)
        if (!senderKey.verify(envelope.signingBytes(), Encoding.unb64(envelope.signature))) {
            throw AtenaSecurityException("invalid key envelope signature")
        }
        val plaintext = Hpke.openAuth(
            recipient = device.agreementKeyPair(),
            sender = X25519PublicKey.fromEncoded(verifiedSender.kexPublicKey),
            encapsulation = Encoding.unb64(envelope.encapsulation),
            info = envelope.hpkeInfo(),
            aad = envelope.aad(),
            ciphertext = Encoding.unb64(envelope.ciphertext)
        )
        val bundle = runCatching {
            SecurityJson.decodeFromString(KeyBundleDto.serializer(), plaintext.toString(Charsets.UTF_8))
        }.getOrElse { throw AtenaSecurityException("invalid key bundle") }
        if (bundle.keyId != envelope.keyId || bundle.generation != envelope.generation) {
            throw AtenaSecurityException("key bundle metadata mismatch")
        }
        val provenance = KeyProvenance.parse(bundle.provenance)
        if (provenance != envelope.provenance) throw AtenaSecurityException("key provenance mismatch")
        if (provenance != KeyProvenance.DIRECT_GRANT && provenance != KeyProvenance.PAIRING_DIRECT) {
            throw AtenaSecurityException("invalid provenance in key envelope")
        }
        if (bundle.succession == null) throw AtenaSecurityException("direct grant missing succession capability")
        val keyBytes = Encoding.unb64(bundle.key)
        val succession = Encoding.unb64(bundle.succession)
        if (keyBytes.size != 32 || succession.size != 32) throw AtenaSecurityException("invalid key material size")
        val record = KeyRecord(
            contextId = contextId,
            generation = bundle.generation,
            keyId = bundle.keyId,
            keyBytes = keyBytes,
            successionBytes = succession,
            provenance = provenance,
            createdAt = now,
            activatedAt = now,
            syncAllowed = true,
            historyOnly = false
        )
        val existing = ctx.generations[record.generation]
        if (existing != null) {
            if (!existing.sameMaterial(record)) throw AtenaSecurityException("conflicting key for generation")
            return existing
        }
        ctx.generations[record.generation] = record
        ctx.nonces[record.keyId] = NonceState.fresh()
        if (record.generation > ctx.currentGeneration) ctx.currentGeneration = record.generation
        ctx.knownLatestGeneration = maxOf(ctx.knownLatestGeneration, record.generation)
        ctx.lastRevocationEpoch = maxOf(ctx.lastRevocationEpoch, envelope.revocationEpoch)
        persist()
        return record
    }

    /** Seals a payload with the current context key and reserves a fresh nonce. */
    fun sealData(
        contextId: String,
        plaintext: ByteArray,
        header: EnvelopeHeader,
        verifier: SecurityVerifier? = null,
        now: Long = clock.now()
    ): SecureEnvelope {
        val ctx = context(contextId)
        if (ctx.revokedLocal || verifier?.isRevoked(device.identityId, device.deviceId) == true) {
            throw AtenaSecurityException("local device is revoked")
        }
        val key = currentRecord(contextId)
        if (!key.syncAllowed || key.historyOnly || !key.provenance.canWriteCurrent) {
            throw AtenaSecurityException("current key is read-only")
        }
        val knownRevocationEpoch = maxOf(revocationEpoch, verifier?.revocationEpoch ?: 0L, ctx.lastRevocationEpoch)
        if (header.revocationEpoch < knownRevocationEpoch) {
            throw AtenaSecurityException("stale revocation epoch in header")
        }
        val normalizedHeader = header.copy(
            appId = ctx.appId,
            atenaId = ctx.atenaId,
            contract = ctx.contract,
            originDeviceId = if (header.originDeviceId.isBlank()) device.deviceId else header.originDeviceId,
            securityProfile = SecurityProfile.SECURE.name,
            securityVersion = SecurityPolicy.ENVELOPE_VERSION,
            revocationEpoch = maxOf(header.revocationEpoch, knownRevocationEpoch),
            policyEpoch = maxOf(header.policyEpoch, SecurityPolicy.POLICY_VERSION.toLong())
        )
        val nonceState = ctx.nonces[key.keyId] ?: NonceState.fresh()
        val (nonce, nextState) = nonceState.reserve()
        ctx.nonces[key.keyId] = nextState
        // Persist the burned counter before the ciphertext exists, so a crash
        // can never reuse it.
        persist()
        val base = SecureEnvelope(
            contextId = contextId,
            keyId = key.keyId,
            generation = key.generation,
            nonce = Encoding.b64(nonce),
            header = normalizedHeader,
            ciphertext = "",
            signature = "",
            senderIdentityId = device.identityId,
            senderDeviceId = device.deviceId
        )
        val ciphertext = AesGcm.seal(key.contentKey(), nonce, plaintext, base.aad())
        val filled = base.copy(ciphertext = Encoding.b64(ciphertext))
        return filled.withSignature(device.sign(filled.signingBytes()))
    }

    /** Opens a payload envelope after signature, epoch and key checks. */
    fun openData(
        contextId: String,
        envelope: SecureEnvelope,
        senderCertificate: DeviceCertificate,
        verifier: SecurityVerifier,
        minimumGeneration: Long = 1L,
        now: Long = clock.now()
    ): ByteArray {
        val ctx = context(contextId)
        if (envelope.format != SecurityPolicy.ENVELOPE_FORMAT) throw AtenaSecurityException("unsupported envelope format")
        if (envelope.version < SecurityPolicy.ENVELOPE_VERSION) throw AtenaSecurityException("security downgrade rejected")
        if (envelope.suite != SecurityPolicy.SUITE) throw AtenaSecurityException("unsupported suite")
        if (envelope.contextId != contextId) throw AtenaSecurityException("envelope context mismatch")
        if (envelope.generation < minimumGeneration) throw AtenaSecurityException("generation rollback rejected")
        if (envelope.senderIdentityId != senderCertificate.identityId || envelope.senderDeviceId != senderCertificate.deviceId) {
            throw AtenaSecurityException("envelope sender mismatch")
        }
        val sender = verifier.verifyCertificate(senderCertificate, now)
        if (verifier.isRevoked(sender.identityId, sender.deviceId)) {
            throw AtenaSecurityException("sender is revoked")
        }
        val knownRevocationEpoch = maxOf(revocationEpoch, verifier.revocationEpoch, ctx.lastRevocationEpoch)
        if (envelope.header.revocationEpoch < knownRevocationEpoch) {
            throw AtenaSecurityException("envelope predates revocation epoch")
        }
        if (envelope.header.securityProfile != SecurityProfile.SECURE.name) {
            throw AtenaSecurityException("security downgrade rejected")
        }
        if (envelope.header.securityVersion < SecurityPolicy.ENVELOPE_VERSION) {
            throw AtenaSecurityException("security downgrade rejected")
        }
        if (envelope.header.policyEpoch < SecurityPolicy.POLICY_VERSION) {
            throw AtenaSecurityException("security policy rollback rejected")
        }
        if (envelope.header.expiresAt > 0L && now > envelope.header.expiresAt) {
            throw AtenaSecurityException("envelope expired")
        }
        val senderKey = Ed25519PublicKey.fromEncoded(sender.signPublicKey)
        if (!senderKey.verify(envelope.signingBytes(), Encoding.unb64(envelope.signature))) {
            throw AtenaSecurityException("invalid envelope signature")
        }
        val key = ctx.generations[envelope.generation]
        if (key == null || key.keyId != envelope.keyId) {
            throw AtenaSecurityException("recovery required for generation ${envelope.generation}")
        }
        if (key.contextId != contextId) throw AtenaSecurityException("key context mismatch")
        val nonce = Encoding.unb64(envelope.nonce)
        if (nonce.size != 12) throw AtenaSecurityException("invalid nonce")
        return AesGcm.open(key.contentKey(), nonce, Encoding.unb64(envelope.ciphertext), envelope.aad())
    }

    /** Opens a current/historical envelope; current writes must use minimumGeneration=current. */
    fun openCurrentData(
        contextId: String,
        envelope: SecureEnvelope,
        senderCertificate: DeviceCertificate,
        verifier: SecurityVerifier,
        now: Long = clock.now()
    ): ByteArray = openData(contextId, envelope, senderCertificate, verifier, currentGeneration(contextId), now)

    // --- Rotation -----------------------------------------------------------

    fun rotationDue(contextId: String, now: Long = clock.now(), events: List<SecurityEvent> = emptyList()): Boolean {
        val record = currentRecord(contextId)
        if (events.any { it.earlyRotation }) return true
        return now >= record.rotationDueAt
    }

    fun maybeRotate(
        contextId: String,
        events: List<SecurityEvent> = emptyList(),
        recipients: List<Pair<DeviceCertificate, GrantRecord>> = emptyList(),
        verifier: SecurityVerifier? = null,
        now: Long = clock.now()
    ): RotationOutcome? {
        if (!rotationDue(contextId, now, events)) return null
        val reason = events.firstOrNull { it.earlyRotation }?.name ?: "SCHEDULED_60_DAYS"
        return rotate(contextId, reason, recipients, verifier, now)
    }

    fun rotate(
        contextId: String,
        reason: String = "SCHEDULED_60_DAYS",
        recipients: List<Pair<DeviceCertificate, GrantRecord>> = emptyList(),
        verifier: SecurityVerifier? = null,
        now: Long = clock.now()
    ): RotationOutcome {
        val ctx = context(contextId)
        if (ctx.revokedLocal || verifier?.isRevoked(device.identityId, device.deviceId) == true) {
            throw AtenaSecurityException("local device is revoked")
        }
        ctx.pendingRotation?.let { pending ->
            resumePendingRotation(ctx)
            val applied = currentRecord(contextId)
            if (applied.generation == pending.successorKey.generation) {
                val envelopes = recipients.map { (certificate, grant) ->
                    sealKeyForDevice(contextId, certificate, grant, KeyProvenance.DIRECT_GRANT, now, 0L, verifier)
                }
                return RotationOutcome(
                    pending.commit,
                    pending.recoveryRecord,
                    envelopes,
                    applied
                )
            }
        }
        val current = currentRecord(contextId)
        if (!current.provenance.canWriteCurrent || current.historyOnly) {
            throw AtenaSecurityException("current key is read-only")
        }
        val succession = current.successionKey()
            ?: throw AtenaSecurityException("current key has no succession capability")
        val nextGeneration = current.generation + 1L
        val nextKeyId = newKeyId()
        val nextKeyBytes = CryptoRandom.bytes(32)
        val nextSuccession = CryptoRandom.bytes(32)
        val activatedAt = now
        val expiresAt = activatedAt + SecurityPolicy.RECOVERY_WINDOW_DAYS * SecurityPolicy.DAY_MS
        val attemptId = CryptoRandom.id(16)
        val opId = "rotate:" + contextId + ":" + attemptId
        val proposal = RotationProposal(
            contextId = contextId,
            opId = opId,
            attemptId = attemptId,
            baseGeneration = current.generation,
            targetGeneration = nextGeneration,
            issuerIdentityId = device.identityId,
            issuerDeviceId = device.deviceId,
            authorityEpoch = verifier?.authorityEpoch ?: authority?.epoch ?: 1L,
            createdAt = now
        ).let { it.copy(signature = Encoding.b64(device.sign(it.signingBytes()))) }
        val commit = RotationCommit(
            contextId = contextId,
            opId = opId,
            attemptId = attemptId,
            generation = nextGeneration,
            keyId = nextKeyId,
            baseGeneration = current.generation,
            issuerIdentityId = device.identityId,
            issuerDeviceId = device.deviceId,
            authorityEpoch = proposal.authorityEpoch,
            activatedAt = activatedAt
        ).let { it.copy(signature = Encoding.b64(device.sign(it.signingBytes()))) }
        val recoveryRecord = buildRecoveryRecord(
            contextId = contextId,
            from = current,
            succession = succession,
            toGeneration = nextGeneration,
            toKeyId = nextKeyId,
            successorKeyBytes = nextKeyBytes,
            successorActivatedAt = activatedAt,
            expiresAt = expiresAt,
            now = now
        )
        val successor = KeyRecord(
            contextId = contextId,
            generation = nextGeneration,
            keyId = nextKeyId,
            keyBytes = nextKeyBytes,
            successionBytes = nextSuccession,
            provenance = KeyProvenance.DIRECT_GRANT,
            createdAt = now,
            activatedAt = activatedAt,
            syncAllowed = true,
            historyOnly = false,
            rotationReason = reason
        )
        val prior = currentRecord(contextId)
        ctx.pendingRotation = PendingRotationDto(proposal, commit, successor.toDto(), recoveryRecord)
        persist()
        resumePendingRotation(ctx)
        val envelopes = recipients.map { (certificate, grant) ->
            sealKeyForDevice(contextId, certificate, grant, KeyProvenance.DIRECT_GRANT, now, 0L, verifier)
        }
        return RotationOutcome(commit, recoveryRecord, envelopes, prior.let { currentRecord(contextId) })
    }

    /** Applies a pending rotation intent after a crash or restart. Idempotent. */
    fun resumePendingRotation(contextId: String): KeyRecord? = resumePendingRotation(context(contextId))

    private fun resumePendingRotation(ctx: KeyContext): KeyRecord? {
        val pending = ctx.pendingRotation ?: return null
        val existing = ctx.generations[pending.successorKey.generation]
        if (existing != null) {
            if (existing.keyId != pending.successorKey.keyId) {
                throw AtenaSecurityException("pending rotation conflicts with current key")
            }
            ctx.rotationCommits.putIfAbsent(pending.commit.opId, pending.commit)
            ctx.recoveryRecords.putIfAbsent(pending.recoveryRecord.recordId, pending.recoveryRecord)
            ctx.pendingRotation = null
            persist()
            return existing
        }
        val current = currentRecord(ctx.contextId)
        if (pending.commit.baseGeneration != current.generation) {
            throw AtenaSecurityException("pending rotation base generation mismatch")
        }
        val successor = KeyRecord.fromDto(pending.successorKey)
        ctx.generations[current.generation] = current.asHistoryOnly()
        ctx.generations[successor.generation] = successor
        ctx.nonces[successor.keyId] = NonceState.fresh()
        ctx.currentGeneration = maxOf(ctx.currentGeneration, successor.generation)
        ctx.knownLatestGeneration = maxOf(ctx.knownLatestGeneration, successor.generation)
        ctx.rotationCommits[pending.commit.opId] = pending.commit
        ctx.recoveryRecords[pending.recoveryRecord.recordId] = pending.recoveryRecord
        ctx.pendingRotation = null
        persist()
        return successor
    }

    /** Accepts a rotation commit from another authorized device and adopts its key envelope. */
    fun applyForeignRotation(
        contextId: String,
        commit: RotationCommit,
        keyEnvelope: KeyEnvelope?,
        grant: GrantRecord?,
        senderCertificate: DeviceCertificate?,
        verifier: SecurityVerifier,
        now: Long = clock.now()
    ): KeyRecord {
        val ctx = context(contextId)
        if (commit.contextId != contextId) throw AtenaSecurityException("rotation commit context mismatch")
        if (commit.signature.isBlank()) throw AtenaSecurityException("rotation commit not signed")
        val issuerCert = senderCertificate ?: verifier.certificate(commit.issuerIdentityId)
            ?: throw AtenaSecurityException("unknown rotation commit issuer")
        val verifiedIssuer = verifier.verifyCertificate(issuerCert, now)
        if (verifiedIssuer.identityId != commit.issuerIdentityId || verifiedIssuer.deviceId != commit.issuerDeviceId) {
            throw AtenaSecurityException("rotation commit issuer mismatch")
        }
        if (verifier.isRevoked(verifiedIssuer.identityId, verifiedIssuer.deviceId)) {
            throw AtenaSecurityException("rotation commit issuer is revoked")
        }
        if (!Ed25519PublicKey.fromEncoded(verifiedIssuer.signPublicKey).verify(commit.signingBytes(), Encoding.unb64(commit.signature))) {
            throw AtenaSecurityException("invalid rotation commit signature")
        }
        if (commit.generation <= ctx.currentGeneration) {
            val existing = ctx.generations[commit.generation]
            if (existing != null && existing.keyId == commit.keyId) return existing
            throw AtenaSecurityException("rotation generation rollback")
        }
        if (commit.generation != ctx.currentGeneration + 1) {
            throw AtenaSecurityException("rotation generation gap")
        }
        if (commit.authorityEpoch < (verifier.authorityEpoch)) throw AtenaSecurityException("stale rotation authority epoch")
        val record = if (keyEnvelope != null) {
            val g = grant ?: throw AtenaSecurityException("grant required to open rotation envelope")
            openKeyEnvelope(contextId, keyEnvelope, g, verifiedIssuer, verifier, now)
        } else {
            throw AtenaSecurityException("rotation key envelope required")
        }
        if (record.generation != commit.generation || record.keyId != commit.keyId) {
            throw AtenaSecurityException("rotation commit key mismatch")
        }
        ctx.rotationCommits[commit.opId] = commit
        ctx.lastRevocationEpoch = maxOf(ctx.lastRevocationEpoch, verifier.revocationEpoch)
        persist()
        return record
    }

    // --- One-generation recovery -------------------------------------------

    private fun buildRecoveryRecord(
        contextId: String,
        from: KeyRecord,
        succession: ByteArray,
        toGeneration: Long,
        toKeyId: String,
        successorKeyBytes: ByteArray,
        successorActivatedAt: Long,
        expiresAt: Long,
        now: Long
    ): RecoveryRecord {
        val nonce = CryptoRandom.bytes(12)
        val base = RecoveryRecord(
            contextId = contextId,
            fromGeneration = from.generation,
            fromKeyId = from.keyId,
            toGeneration = toGeneration,
            toKeyId = toKeyId,
            successorActivatedAt = successorActivatedAt,
            expiresAt = expiresAt,
            nonce = Encoding.b64(nonce),
            ciphertext = "",
            issuerIdentityId = device.identityId,
            issuerDeviceId = device.deviceId,
            issuedAt = now
        )
        val recoveryKey = Hkdf.derive(succession, recoverySalt(contextId), base.hkdfInfo(), 32)
        val ciphertext = AesGcm.seal(recoveryKey, nonce, successorKeyBytes, base.aad())
        val filled = base.copy(ciphertext = Encoding.b64(ciphertext))
        return filled.withSignature(device.sign(filled.signingBytes()))
    }

    /**
     * Recovers only the immediately next generation using T_g. The recovered
     * key is AUTO_RECOVERY: readable, read-only, and without T_{g+1}, so it can
     * never chain into the following generation.
     */
    fun recoverNextGeneration(
        contextId: String,
        record: RecoveryRecord,
        verifier: SecurityVerifier,
        now: Long = clock.now()
    ): KeyRecord {
        val ctx = context(contextId)
        if (ctx.revokedLocal) throw AtenaSecurityException("local device is revoked")
        val current = currentRecord(contextId)
        if (record.contextId != contextId) throw AtenaSecurityException("recovery record context mismatch")
        if (record.version != SecurityPolicy.RECOVERY_RECORD_VERSION) throw AtenaSecurityException("unsupported recovery record")
        if (record.toGeneration != record.fromGeneration + 1L) {
            throw AtenaSecurityException("recovery must advance exactly one generation")
        }
        if (!verifyRecoveryRecordSignature(record, verifier, now)) {
            throw AtenaSecurityException("invalid recovery record signature")
        }
        // Idempotent retransmission of an already consumed record resumes state.
        val consumed = ctx.consumedRecoveries[record.recordId]
        if (consumed != null) {
            if (record.toKeyId != consumed.toKeyId) throw AtenaSecurityException("recovery record already consumed")
            val existing = ctx.generations[consumed.toGeneration]
            if (existing != null && existing.keyId == consumed.toKeyId) return existing
            throw AtenaSecurityException("recovery record already consumed")
        }
        if (record.fromGeneration != current.generation) {
            if (record.fromGeneration < current.generation) {
                throw AtenaSecurityException("generation rollback recovery rejected")
            }
            throw AtenaSecurityException("recovery requires the current generation")
        }
        if (record.fromKeyId != current.keyId) throw AtenaSecurityException("recovery base key mismatch")
        if (ctx.knownLatestGeneration > record.fromGeneration + 1L) {
            throw AtenaSecurityException("lost more than one generation; pairing or manual recovery required")
        }
        if (ctx.generations.containsKey(record.toGeneration)) {
            throw AtenaSecurityException("recovery generation already exists")
        }
        if (now > record.expiresAt) throw AtenaSecurityException("recovery window expired")
        if (record.successorActivatedAt <= 0L) throw AtenaSecurityException("invalid recovery activation")
        val succession = current.successionKey()
            ?: throw AtenaSecurityException("no succession capability; automatic recovery chain blocked")
        val recoveryKey = Hkdf.derive(succession, recoverySalt(contextId), record.hkdfInfo(), 32)
        val nonce = runCatching { Encoding.unb64(record.nonce) }.getOrElse { throw AtenaSecurityException("invalid recovery nonce") }
        if (nonce.size != 12) throw AtenaSecurityException("invalid recovery nonce")
        val keyBytes = try {
            AesGcm.open(recoveryKey, nonce, Encoding.unb64(record.ciphertext), record.aad())
        } catch (e: AtenaSecurityException) {
            throw AtenaSecurityException("invalid recovery record authentication", e)
        }
        if (keyBytes.size != 32) throw AtenaSecurityException("invalid recovered key size")
        val recovered = KeyRecord(
            contextId = contextId,
            generation = record.toGeneration,
            keyId = record.toKeyId,
            keyBytes = keyBytes,
            successionBytes = null,
            provenance = KeyProvenance.AUTO_RECOVERY,
            createdAt = now,
            activatedAt = record.successorActivatedAt,
            syncAllowed = false,
            historyOnly = true
        )
        ctx.generations[recovered.generation] = recovered
        ctx.nonces[recovered.keyId] = NonceState.fresh()
        ctx.currentGeneration = recovered.generation
        ctx.knownLatestGeneration = maxOf(ctx.knownLatestGeneration, recovered.generation)
        ctx.consumedRecoveries[record.recordId] = ConsumedRecoveryDto(
            recordId = record.recordId,
            toGeneration = recovered.generation,
            toKeyId = recovered.keyId,
            consumedAt = now
        )
        persist()
        return recovered
    }

    private fun verifyRecoveryRecordSignature(record: RecoveryRecord, verifier: SecurityVerifier, now: Long): Boolean {
        if (record.signature.isBlank()) return false
        val sig = Encoding.unb64(record.signature)
        val bytes = record.signingBytes()
        if (record.issuerIdentityId == verifier.pinned.authorityId) {
            return verifier.pinned.publicKey().verify(bytes, sig)
        }
        val cert = verifier.certificate(record.issuerIdentityId) ?: return false
        val verified = runCatching { verifier.verifyCertificate(cert, now) }.getOrNull() ?: return false
        if (verifier.isRevoked(verified.identityId, verified.deviceId)) return false
        return Ed25519PublicKey.fromEncoded(verified.signPublicKey).verify(bytes, sig)
    }

    fun recordConsumedRecovery(contextId: String, recordId: String): ConsumedRecoveryDto? =
        context(contextId).consumedRecoveries[recordId]

    // --- Revocation and status ---------------------------------------------

    fun applyRevocation(
        revocation: RevocationRecord,
        verifier: SecurityVerifier,
        affectedContexts: Set<String>? = null,
        now: Long = clock.now()
    ): RevocationImpact {
        verifier.applyRevocation(revocation, now)
        revocationEpoch = maxOf(revocationEpoch, verifier.revocationEpoch)
        val localRevoked = revocation.targetIdentityId == device.identityId ||
            revocation.targetDeviceId == device.deviceId
        var needsRotation = false
        val targets = affectedContexts ?: contexts.keys
        for (contextId in targets) {
            val ctx = contexts[contextId] ?: continue
            ctx.lastRevocationEpoch = maxOf(ctx.lastRevocationEpoch, revocation.epoch)
            if (localRevoked) {
                ctx.revokedLocal = true
            } else if (revocation.targetDeviceId.isNotBlank()) {
                ctx.revokedDevices.add(revocation.targetDeviceId)
                needsRotation = true
            } else if (revocation.targetIdentityId.isNotBlank()) {
                ctx.revokedDevices.add(revocation.targetIdentityId)
                needsRotation = true
            }
        }
        persist()
        return RevocationImpact(localRevoked, needsRotation, revocationEpoch)
    }

    fun markLocalRevoked(contextId: String) {
        val ctx = context(contextId)
        ctx.revokedLocal = true
        persist()
    }

    fun registerKnownRevocationEpoch(epoch: Long) {
        if (epoch > revocationEpoch) {
            revocationEpoch = epoch
            persist()
        }
    }

    fun observeLatestGeneration(contextId: String, generation: Long) {
        val ctx = context(contextId)
        if (generation > ctx.knownLatestGeneration) {
            ctx.knownLatestGeneration = generation
            persist()
        }
    }

    fun securityState(contextId: String, now: Long = clock.now()): SecurityState {
        val ctx = context(contextId)
        if (ctx.revokedLocal) return SecurityState.DEVICE_REVOKED
        val current = ctx.generations[ctx.currentGeneration] ?: return SecurityState.AUTHORIZATION_REQUIRED
        if (current.provenance == KeyProvenance.AUTO_RECOVERY) return SecurityState.RECOVERY_REQUIRED
        if (now >= current.rotationDueAt) return SecurityState.KEY_EXPIRED
        return SecurityState.SECURE
    }

    fun currentKeyInfo(contextId: String): KeyRecord = currentRecord(contextId)

    fun isLocalRevoked(contextId: String): Boolean = context(contextId).revokedLocal

    fun keyGenerationCount(contextId: String): Int = context(contextId).generations.size

    // --- Persistence / vault material --------------------------------------

    internal fun stateDto(): KeyringStateDto = KeyringStateDto(
        device = device.exportSeeds(),
        contexts = contexts.values.map { it.toDto() }
    )

    private fun restore(state: KeyringStateDto) {
        contexts.clear()
        for (dto in state.contexts) {
            val ctx = KeyContext(
                contextId = dto.contextId,
                scope = dto.scope,
                appId = dto.appId,
                atenaId = dto.atenaId,
                contract = dto.contract,
                relationId = dto.relationId,
                accountId = dto.accountId
            )
            for (keyDto in dto.generations) {
                val rec = KeyRecord.fromDto(keyDto)
                ctx.generations[rec.generation] = rec
            }
            ctx.currentGeneration = dto.currentGeneration
            ctx.knownLatestGeneration = dto.knownLatestGeneration
            ctx.nonces.putAll(dto.nonces)
            ctx.recoveryRecords.putAll(dto.recoveryRecords)
            ctx.consumedRecoveries.putAll(dto.consumedRecoveries)
            ctx.rotationCommits.putAll(dto.rotationCommits)
            ctx.lastRevocationEpoch = dto.lastRevocationEpoch
            ctx.revokedLocal = dto.revokedLocal
            ctx.revokedDevices.addAll(dto.revokedDevices)
            ctx.pendingRotation = dto.pendingRotation
            contexts[ctx.contextId] = ctx
        }
    }

    internal fun persist() {
        val target = store ?: return
        val bytes = SecurityJson.encodeToString(KeyringStateDto.serializer(), stateDto()).toByteArray(Charsets.UTF_8)
        target.save(bytes)
    }

    internal fun exportVaultContexts(): List<VaultContextMaterial> = contexts.values.map { ctx ->
        VaultContextMaterial(
            contextId = ctx.contextId,
            scope = ctx.scope,
            appId = ctx.appId,
            atenaId = ctx.atenaId,
            contract = ctx.contract,
            relationId = ctx.relationId,
            accountId = ctx.accountId,
            currentGeneration = ctx.currentGeneration,
            keys = ctx.generations.values.map { key ->
                VaultKeyMaterial(
                    generation = key.generation,
                    keyId = key.keyId,
                    key = Encoding.b64(key.contentKey()),
                    succession = key.successionKey()?.let(Encoding::b64),
                    provenance = key.provenance.name,
                    activatedAt = key.activatedAt,
                    createdAt = key.createdAt
                )
            },
            recoveryRecords = ctx.recoveryRecords.values.toList()
        )
    }

    internal fun importVaultContext(material: VaultContextMaterial, now: Long) {
        val ctx = contexts.getOrPut(material.contextId) {
            KeyContext(
                contextId = material.contextId,
                scope = material.scope,
                appId = material.appId,
                atenaId = material.atenaId,
                contract = material.contract,
                relationId = material.relationId,
                accountId = material.accountId
            ).also { it.lastRevocationEpoch = revocationEpoch }
        }
        for (key in material.keys) {
            if (ctx.generations.containsKey(key.generation)) continue
            val provenance = KeyProvenance.parse(key.provenance)
            val record = KeyRecord(
                contextId = material.contextId,
                generation = key.generation,
                keyId = key.keyId,
                keyBytes = Encoding.unb64(key.key),
                successionBytes = key.succession?.let(Encoding::unb64),
                provenance = provenance,
                createdAt = key.createdAt,
                activatedAt = key.activatedAt,
                syncAllowed = provenance.canWriteCurrent,
                historyOnly = !provenance.canWriteCurrent
            )
            ctx.generations[key.generation] = record
            ctx.nonces[key.keyId] = NonceState.fresh()
        }
        for (record in material.recoveryRecords) {
            ctx.recoveryRecords[record.recordId] = record
        }
        ctx.currentGeneration = maxOf(ctx.currentGeneration, material.currentGeneration)
        ctx.knownLatestGeneration = maxOf(ctx.knownLatestGeneration, material.currentGeneration)
        persist()
    }

    private fun defaultContextId(
        scope: String,
        appId: String,
        atenaId: String,
        contract: String,
        relationId: String?,
        accountId: String?
    ): String = when (scope.uppercase()) {
        "EMBEDDED" -> {
            val pair = relationId?.split("|")?.takeIf { it.size == 2 }
                ?: throw AtenaSecurityException("relationId required for embedded context")
            ContextIds.embedded(appId, atenaId, contract, pair[0], pair[1])
        }
        "SYNC" -> ContextIds.syncContent(appId, atenaId, contract)
        "HUB" -> ContextIds.hubContent(accountId ?: throw AtenaSecurityException("accountId required for hub context"), appId, atenaId, contract)
        else -> throw AtenaSecurityException("unknown scope: $scope")
    }

    private fun newKeyId(): String = "key_" + Encoding.hex(CryptoRandom.bytes(16))

    private fun recoverySalt(contextId: String): ByteArray =
        Encoding.sha256("atena/v2/recovery-salt|$contextId".toByteArray(Charsets.UTF_8))

    companion object {
        fun load(
            device: DeviceIdentity,
            clock: SecurityClock = SecurityClock.System,
            authority: IdentityAuthority? = null,
            store: KeyringPersistence? = null,
            initialRevocationEpoch: Long = 0L
        ): Keyring = Keyring(device, clock, authority, store, initialRevocationEpoch)
    }
}
