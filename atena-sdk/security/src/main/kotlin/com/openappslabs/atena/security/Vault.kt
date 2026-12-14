/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.security

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/**
 * 256-bit client-generated recovery secret. It is shown once to the user and
 * never sent to the Hub; toString is redacted so it cannot leak into logs.
 */
class RecoverySecret private constructor(private val bytes: ByteArray) {
    fun encoded(): String {
        val hex = Encoding.hex(bytes).uppercase()
        return "ATENA-REC-" + hex.chunked(4).joinToString("-")
    }

    internal fun raw(): ByteArray = bytes.copyOf()

    override fun toString(): String = "RecoverySecret(REDACTED)"

    companion object {
        fun generate(): RecoverySecret = RecoverySecret(CryptoRandom.bytes(32))

        fun parse(value: String): RecoverySecret {
            val cleaned = value.trim().replace("-", "").replace(" ", "").replace("\n", "")
            val body = when {
                cleaned.startsWith("ATENAREC", ignoreCase = true) -> cleaned.substring(8)
                else -> cleaned
            }
            if (!body.matches(Regex("[0-9a-fA-F]{64}"))) {
                throw AtenaSecurityException("invalid recovery secret")
            }
            return RecoverySecret(Encoding.unhex(body.lowercase()))
        }
    }
}

@Serializable
data class VaultKeyMaterial(
    val generation: Long,
    val keyId: String,
    val key: String,
    val succession: String? = null,
    val provenance: String,
    val activatedAt: Long,
    val createdAt: Long
)

@Serializable
data class VaultContextMaterial(
    val contextId: String,
    val scope: String,
    val appId: String,
    val atenaId: String,
    val contract: String,
    val relationId: String? = null,
    val accountId: String? = null,
    val currentGeneration: Long,
    val keys: List<VaultKeyMaterial> = emptyList(),
    val recoveryRecords: List<RecoveryRecord> = emptyList()
)

/** Plaintext inside the encrypted vault; never leaves the client in clear. */
@Serializable
data class VaultPayload(
    val version: Int = 1,
    val accountId: String = "",
    val authorityId: String = "",
    val authorityPublicKey: String = "",
    val authoritySeed: String = "",
    val authorityEpoch: Long = 1L,
    val policyVersion: Int = SecurityPolicy.POLICY_VERSION,
    val revocationEpoch: Long = 0L,
    val createdAt: Long = 0L,
    val contexts: List<VaultContextMaterial> = emptyList()
)

@Serializable
data class VaultKdfParams(
    val mode: String = VaultKdfMode.HKDF_SHA256.name,
    val version: Int = 1,
    val salt: String = "",
    val memoryKb: Int = 0,
    val iterations: Int = 0,
    val parallelism: Int = 0
)

enum class VaultKdfMode {
    HKDF_SHA256,
    ARGON2ID_HKDF_SHA256
}

/** Calibrated Argon2id cost for optional passphrases; tests may lower it explicitly. */
data class VaultKdfConfig(
    val memoryKb: Int = 64 * 1024,
    val iterations: Int = 3,
    val parallelism: Int = 1
)

@Serializable
data class EncryptedVault(
    val format: String = "atena-recovery-vault-v1",
    val accountId: String = "",
    val vaultId: String = "",
    val version: Long = 1L,
    val authorityEpoch: Long = 1L,
    val policyVersion: Int = SecurityPolicy.POLICY_VERSION,
    val kdf: VaultKdfParams = VaultKdfParams(),
    val nonce: String = "",
    val ciphertext: String = "",
    val payloadSha256: String = "",
    val createdAt: Long = 0L
)

@Serializable
data class VaultCheckpoint(
    val accountId: String = "",
    val vaultId: String = "",
    val version: Long = 0L,
    val authorityEpoch: Long = 0L,
    val payloadSha256: String = "",
    val updatedAt: Long = 0L
)

/** Client-side anti-rollback checkpoint for vaults. */
class VaultClientState {
    private val checkpoints = LinkedHashMap<String, VaultCheckpoint>()

    fun checkpoint(vaultId: String): VaultCheckpoint? = checkpoints[vaultId]

    fun accept(vault: EncryptedVault, now: Long): VaultCheckpoint {
        val existing = checkpoints[vault.vaultId]
        if (existing != null) {
            if (vault.version < existing.version) throw AtenaSecurityException("vault rollback rejected")
            if (vault.authorityEpoch < existing.authorityEpoch) throw AtenaSecurityException("vault authority epoch rollback")
        }
        val other = checkpoints.values.maxByOrNull { it.version }
        if (other != null && other.vaultId != vault.vaultId) {
            if (vault.authorityEpoch < other.authorityEpoch) {
                throw AtenaSecurityException("vault authority epoch rollback")
            }
        }
        val checkpoint = VaultCheckpoint(
            accountId = vault.accountId,
            vaultId = vault.vaultId,
            version = vault.version,
            authorityEpoch = vault.authorityEpoch,
            payloadSha256 = vault.payloadSha256,
            updatedAt = now
        )
        checkpoints[vault.vaultId] = checkpoint
        return checkpoint
    }
}

data class RecoveryResult(
    val payload: VaultPayload,
    val authority: IdentityAuthority,
    val checkpoint: VaultCheckpoint
)

/** Client-side sealing/opening of the recovery vault. The Hub only stores [EncryptedVault]. */
object RecoveryVault {
    private const val FORMAT = "atena-recovery-vault-v1"

    fun create(
        payload: VaultPayload,
        secret: RecoverySecret,
        passphrase: String? = null,
        vaultId: String = "vault_" + Encoding.hex(CryptoRandom.bytes(16)),
        version: Long = 1L,
        authorityEpoch: Long = payload.authorityEpoch,
        policyVersion: Int = SecurityPolicy.POLICY_VERSION,
        now: Long = System.currentTimeMillis(),
        kdfConfig: VaultKdfConfig = VaultKdfConfig()
    ): EncryptedVault = seal(
        payload = payload,
        secret = secret,
        passphrase = passphrase,
        vaultId = vaultId,
        version = version,
        authorityEpoch = authorityEpoch,
        policyVersion = policyVersion,
        now = now,
        kdfConfig = kdfConfig,
        revocations = payload.revocationEpoch
    )

    fun update(
        existing: EncryptedVault,
        payload: VaultPayload,
        secret: RecoverySecret,
        passphrase: String? = null,
        now: Long = System.currentTimeMillis(),
        kdfConfig: VaultKdfConfig = VaultKdfConfig()
    ): EncryptedVault {
        if (existing.format != FORMAT) throw AtenaSecurityException("unsupported vault format")
        if (payload.accountId != existing.accountId) throw AtenaSecurityException("vault account mismatch")
        return seal(
            payload = payload,
            secret = secret,
            passphrase = passphrase,
            vaultId = existing.vaultId,
            version = existing.version + 1L,
            authorityEpoch = maxOf(payload.authorityEpoch, existing.authorityEpoch),
            policyVersion = maxOf(SecurityPolicy.POLICY_VERSION, existing.policyVersion),
            now = now,
            kdfConfig = kdfConfig,
            revocations = payload.revocationEpoch
        )
    }

    private fun seal(
        payload: VaultPayload,
        secret: RecoverySecret,
        passphrase: String?,
        vaultId: String,
        version: Long,
        authorityEpoch: Long,
        policyVersion: Int,
        now: Long,
        kdfConfig: VaultKdfConfig,
        revocations: Long
    ): EncryptedVault {
        if (payload.accountId.isBlank()) throw AtenaSecurityException("vault account required")
        if (payload.authorityId.isBlank() || payload.authoritySeed.isBlank()) {
            throw AtenaSecurityException("vault authority material required")
        }
        val salt = CryptoRandom.bytes(16)
        val nonce = CryptoRandom.bytes(12)
        val kdf = if (passphrase.isNullOrEmpty()) {
            VaultKdfParams(
                mode = VaultKdfMode.HKDF_SHA256.name,
                version = 1,
                salt = Encoding.b64(salt)
            )
        } else {
            VaultKdfParams(
                mode = VaultKdfMode.ARGON2ID_HKDF_SHA256.name,
                version = 1,
                salt = Encoding.b64(salt),
                memoryKb = kdfConfig.memoryKb,
                iterations = kdfConfig.iterations,
                parallelism = kdfConfig.parallelism
            )
        }
        val normalizedPayload = payload.copy(
            authorityEpoch = authorityEpoch,
            policyVersion = policyVersion,
            revocationEpoch = revocations
        )
        val plaintext = SecurityJson.encodeToString(VaultPayload.serializer(), normalizedPayload).toByteArray(Charsets.UTF_8)
        val key = deriveVaultKey(
            secret = secret,
            passphrase = passphrase,
            accountId = payload.accountId,
            vaultId = vaultId,
            kdf = kdf
        )
        val aad = vaultAad(FORMAT, payload.accountId, vaultId, version, authorityEpoch, policyVersion, kdf)
        val cipher = AesGcm.seal(key, nonce, plaintext, aad)
        return EncryptedVault(
            format = FORMAT,
            accountId = payload.accountId,
            vaultId = vaultId,
            version = version,
            authorityEpoch = authorityEpoch,
            policyVersion = policyVersion,
            kdf = kdf,
            nonce = Encoding.b64(nonce),
            ciphertext = Encoding.b64(cipher),
            payloadSha256 = Encoding.sha256Hex(plaintext),
            createdAt = now
        )
    }

    fun open(
        vault: EncryptedVault,
        secret: RecoverySecret,
        passphrase: String? = null,
        expectedAccountId: String,
        minVersion: Long = 1L,
        minAuthorityEpoch: Long = 1L,
        expectedAuthorityId: String? = null,
        state: VaultClientState? = null,
        now: Long = System.currentTimeMillis()
    ): VaultPayload {
        if (vault.format != FORMAT) throw AtenaSecurityException("vault authentication failed")
        if (vault.accountId.isBlank() || vault.accountId != expectedAccountId) {
            throw AtenaSecurityException("vault authentication failed")
        }
        if (vault.version < minVersion) throw AtenaSecurityException("vault version rollback rejected")
        if (vault.authorityEpoch < minAuthorityEpoch) throw AtenaSecurityException("vault authority epoch rollback")
        val usePassphrase = vault.kdf.mode == VaultKdfMode.ARGON2ID_HKDF_SHA256.name
        if (usePassphrase && passphrase.isNullOrEmpty()) {
            throw AtenaSecurityException("vault authentication failed")
        }
        if (!usePassphrase && vault.kdf.mode != VaultKdfMode.HKDF_SHA256.name) {
            throw AtenaSecurityException("vault authentication failed")
        }
        val payload = try {
            val key = deriveVaultKey(secret, passphrase, vault.accountId, vault.vaultId, vault.kdf)
            val nonce = Encoding.unb64(vault.nonce)
            if (nonce.size != 12) throw AtenaSecurityException("invalid vault nonce")
            val aad = vaultAad(
                vault.format, vault.accountId, vault.vaultId, vault.version,
                vault.authorityEpoch, vault.policyVersion, vault.kdf
            )
            val plaintext = AesGcm.open(key, nonce, Encoding.unb64(vault.ciphertext), aad)
            if (!Encoding.constantTimeEquals(Encoding.sha256(plaintext), Encoding.unhex(vault.payloadSha256))) {
                throw AtenaSecurityException("vault hash mismatch")
            }
            SecurityJson.decodeFromString(VaultPayload.serializer(), plaintext.toString(Charsets.UTF_8))
        } catch (e: AtenaSecurityException) {
            // Deliberately indistinguishable failure for wrong secret vs tampering.
            throw AtenaSecurityException("vault authentication failed", e)
        } catch (e: Exception) {
            throw AtenaSecurityException("vault authentication failed", e)
        }
        if (payload.accountId != vault.accountId) throw AtenaSecurityException("vault authentication failed")
        if (expectedAuthorityId != null && payload.authorityId != expectedAuthorityId) {
            throw AtenaSecurityException("vault authority mismatch")
        }
        if (payload.policyVersion != vault.policyVersion) throw AtenaSecurityException("vault policy mismatch")
        if (payload.revocationEpoch > vault.authorityEpoch + 1_000_000L) {
            throw AtenaSecurityException("vault revocation epoch out of range")
        }
        state?.accept(vault, now)
        return payload
    }

    private fun deriveVaultKey(
        secret: RecoverySecret,
        passphrase: String?,
        accountId: String,
        vaultId: String,
        kdf: VaultKdfParams
    ): ByteArray {
        val salt = try {
            Encoding.unb64(kdf.salt)
        } catch (e: Exception) {
            throw AtenaSecurityException("vault authentication failed", e)
        }
        if (salt.size < 16) throw AtenaSecurityException("vault authentication failed")
        return when (kdf.mode) {
            VaultKdfMode.HKDF_SHA256.name ->
                Hkdf.derive(secret.raw(), salt, "atena/v2/vault:$accountId:$vaultId", 32)
            VaultKdfMode.ARGON2ID_HKDF_SHA256.name -> {
                if (passphrase.isNullOrEmpty()) throw AtenaSecurityException("vault authentication failed")
                val prekey = Hkdf.derive(secret.raw(), salt, "atena/v2/vault-passphrase-secret:$accountId:$vaultId", 32)
                Argon2id.derive(
                    passphrase.toCharArray(),
                    salt,
                    secret = prekey,
                    memoryKb = kdf.memoryKb,
                    iterations = kdf.iterations,
                    parallelism = kdf.parallelism,
                    length = 32
                )
            }
            else -> throw AtenaSecurityException("vault authentication failed")
        }
    }

    private fun vaultAad(
        format: String,
        accountId: String,
        vaultId: String,
        version: Long,
        authorityEpoch: Long,
        policyVersion: Int,
        kdf: VaultKdfParams
    ): ByteArray = (
        "atena/v2/vault-aad|$format|$accountId|$vaultId|$version|$authorityEpoch|$policyVersion|" +
            "${kdf.mode}|${kdf.version}|${kdf.salt}|${kdf.memoryKb}|${kdf.iterations}|${kdf.parallelism}"
        ).toByteArray(Charsets.UTF_8)
}

/** Builds the vault payload from the live authority/keyring without exposing keys to apps. */
fun buildVaultPayload(
    accountId: String,
    authority: IdentityAuthority,
    keyring: Keyring,
    revocationEpoch: Long = 0L,
    now: Long = System.currentTimeMillis()
): VaultPayload = VaultPayload(
    accountId = accountId,
    authorityId = authority.authorityId,
    authorityPublicKey = authority.rootPublicKeyEncoded,
    authoritySeed = Encoding.b64(authority.rootSeedForVault()),
    authorityEpoch = authority.epoch,
    policyVersion = SecurityPolicy.POLICY_VERSION,
    revocationEpoch = revocationEpoch,
    createdAt = now,
    contexts = keyring.exportVaultContexts()
)

/** Restores keyring contexts from an opened vault. Revocations remain enforced by the verifier. */
fun restoreKeyringFromVault(keyring: Keyring, payload: VaultPayload, now: Long = System.currentTimeMillis()): List<String> {
    val imported = ArrayList<String>()
    for (context in payload.contexts) {
        keyring.importVaultContext(context, now)
        imported.add(context.contextId)
    }
    if (payload.revocationEpoch > 0L) keyring.registerKnownRevocationEpoch(payload.revocationEpoch)
    return imported
}

/** Manual recovery coordinator: local secret + opened vault + pinned root validation. */
class RecoveryCoordinator(
    private val verifier: SecurityVerifier,
    private val keyring: Keyring
) {
    fun recover(
        vault: EncryptedVault,
        secret: RecoverySecret,
        passphrase: String? = null,
        minVersion: Long = 1L,
        minAuthorityEpoch: Long = 1L,
        state: VaultClientState? = null,
        now: Long = System.currentTimeMillis()
    ): RecoveryResult {
        val payload = RecoveryVault.open(
            vault = vault,
            secret = secret,
            passphrase = passphrase,
            expectedAccountId = verifier.pinned.accountId,
            minVersion = minVersion,
            minAuthorityEpoch = maxOf(minAuthorityEpoch, verifier.revocationEpoch),
            expectedAuthorityId = verifier.pinned.authorityId,
            state = state,
            now = now
        )
        if (payload.authorityPublicKey != verifier.pinned.rootPublicKey) {
            throw AtenaSecurityException("vault authority key does not match pinned root")
        }
        if (payload.revocationEpoch < verifier.revocationEpoch) {
            throw AtenaSecurityException("vault predates known revocations")
        }
        val authority = IdentityAuthority.fromRootSeed(
            payload.accountId,
            Encoding.unb64(payload.authoritySeed),
            payload.authorityEpoch
        )
        if (authority.authorityId != verifier.pinned.authorityId) {
            throw AtenaSecurityException("vault authority mismatch")
        }
        restoreKeyringFromVault(keyring, payload, now)
        val checkpoint = state?.accept(vault, now) ?: VaultCheckpoint(
            accountId = vault.accountId,
            vaultId = vault.vaultId,
            version = vault.version,
            authorityEpoch = vault.authorityEpoch,
            payloadSha256 = vault.payloadSha256,
            updatedAt = now
        )
        return RecoveryResult(payload, authority, checkpoint)
    }
}
