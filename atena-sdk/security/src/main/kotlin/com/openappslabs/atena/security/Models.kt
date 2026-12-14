/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.security

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** Versioned internal security policy. Apps cannot override these values. */
object SecurityPolicy {
    const val POLICY_VERSION: Int = 1
    const val ROTATION_DAYS: Long = 60L
    const val RECOVERY_WINDOW_DAYS: Long = 30L
    const val DAY_MS: Long = 24L * 60L * 60L * 1000L
    const val ENVELOPE_VERSION: Int = 2
    const val ENVELOPE_FORMAT: String = "atena-envelope-v2"
    const val SUITE: String = "X25519-HKDF-SHA256-AES256GCM"
    const val TAKEOVER_WINDOW_MS: Long = 15L * 60L * 1000L
    const val KEY_ENVELOPE_VERSION: Int = 1
    const val RECOVERY_RECORD_VERSION: Int = 1
}

/** Transport lifecycle is untouched; this is the security state shown alongside it. */
enum class SecurityState {
    SECURE,
    AUTHORIZATION_REQUIRED,
    KEY_EXPIRED,
    RECOVERY_REQUIRED,
    DEVICE_REVOKED,
    PAIRING_REQUIRED
}

enum class SecurityProfile(val rank: Int) {
    LEGACY(0),
    MIGRATING(1),
    SECURE(2);

    companion object {
        fun parse(value: String?): SecurityProfile = when (value?.uppercase()) {
            null, "", "LEGACY" -> LEGACY
            "MIGRATING" -> MIGRATING
            "SECURE" -> SECURE
            else -> throw AtenaSecurityException("unknown security profile: $value")
        }
    }
}

enum class KeyProvenance(val canSucceed: Boolean, val canWriteCurrent: Boolean) {
    PAIRING_DIRECT(true, true),
    DIRECT_GRANT(true, true),
    AUTO_RECOVERY(false, false),
    SNAPSHOT_SYNC(true, true);

    companion object {
        fun parse(value: String): KeyProvenance = entries.firstOrNull { it.name == value }
            ?: throw AtenaSecurityException("unknown key provenance: $value")
    }
}

enum class KeyCapability {
    READ,
    WRITE,
    HISTORY,
    AUTHORIZE,
    RECOVERY;

    companion object {
        fun parseAll(values: List<String>): Set<KeyCapability> = values.map { raw ->
            val normalized = raw.trim().uppercase()
            entries.firstOrNull { it.name == normalized }
                ?: throw AtenaSecurityException("unknown capability: $raw")
        }.toSet()
    }
}

/**
 * UNIVERSAL is the loosest policy, INDIVIDUAL the most restrictive. The
 * effective policy is always the most restrictive of developer, user, device
 * and grant policies, so no layer can loosen another.
 */
enum class AuthorizationPolicy(val restrictiveness: Int) {
    UNIVERSAL(0),
    USER_CHOICE(1),
    INDIVIDUAL(2);

    companion object {
        fun effective(developer: AuthorizationPolicy, user: AuthorizationPolicy?, grant: AuthorizationPolicy?): AuthorizationPolicy {
            val resolvedUser = when (developer) {
                UNIVERSAL -> user ?: UNIVERSAL
                USER_CHOICE -> user ?: INDIVIDUAL
                INDIVIDUAL -> INDIVIDUAL
            }
            return listOf(developer, resolvedUser, grant ?: developer).maxBy { it.restrictiveness }
        }
    }
}

internal val SecurityJson = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
}

private fun canonicalOf(serialized: String): ByteArray {
    val element = SecurityJson.parseToJsonElement(serialized)
    return CanonicalJson.encode(element)
}

@Serializable
data class DeviceCertificate(
    val version: Int = 1,
    val identityId: String = "",
    val deviceId: String = "",
    val signPublicKey: String = "",
    val kexPublicKey: String = "",
    val authorityId: String = "",
    val authorityEpoch: Long = 1L,
    val issuerDeviceId: String = "",
    val issuerIdentityId: String = "",
    val capabilities: List<String> = emptyList(),
    val policy: AuthorizationPolicy = AuthorizationPolicy.UNIVERSAL,
    val issuedAt: Long = 0L,
    val expiresAt: Long = 0L,
    val signature: String = ""
) {
    fun signingBytes(): ByteArray = canonicalOf(SecurityJson.encodeToString(serializer(), copy(signature = "")))

    fun hasCapability(capability: KeyCapability): Boolean =
        capabilities.any { it.equals(capability.name, ignoreCase = true) }

    fun withSignature(value: ByteArray): DeviceCertificate = copy(signature = Encoding.b64(value))
}

@Serializable
data class GrantRecord(
    val version: Int = 1,
    val grantId: String = "",
    val opId: String = "",
    val accountId: String = "",
    val appId: String = "*",
    val atenaId: String = "*",
    val contract: String = "*",
    val scope: String = "HUB",
    val granteeIdentityId: String = "",
    val granteeDeviceId: String = "",
    val issuerIdentityId: String = "",
    val issuerDeviceId: String = "",
    val capabilities: List<String> = emptyList(),
    val policy: AuthorizationPolicy = AuthorizationPolicy.UNIVERSAL,
    val authorityEpoch: Long = 1L,
    val revocationEpoch: Long = 0L,
    val issuedAt: Long = 0L,
    val expiresAt: Long = 0L,
    val signature: String = ""
) {
    fun signingBytes(): ByteArray = canonicalOf(SecurityJson.encodeToString(serializer(), copy(signature = "")))

    fun withSignature(value: ByteArray): GrantRecord = copy(signature = Encoding.b64(value))

    fun has(capability: KeyCapability): Boolean =
        capabilities.any { it.equals(capability.name, ignoreCase = true) }

    fun covers(context: String?): Boolean = scope == "*" || context == null || scope == "*" ||
        scope.equals(context, ignoreCase = true)
}

@Serializable
data class RevocationRecord(
    val version: Int = 1,
    val revocationId: String = "",
    val opId: String = "",
    val accountId: String = "",
    val targetIdentityId: String = "",
    val targetDeviceId: String = "",
    val grantId: String = "",
    val epoch: Long = 0L,
    val reason: String = "",
    val issuedAt: Long = 0L,
    val issuerIdentityId: String = "",
    val issuerDeviceId: String = "",
    val signature: String = ""
) {
    fun signingBytes(): ByteArray = canonicalOf(SecurityJson.encodeToString(serializer(), copy(signature = "")))

    fun withSignature(value: ByteArray): RevocationRecord = copy(signature = Encoding.b64(value))
}

@Serializable
data class KeyEnvelope(
    val version: Int = SecurityPolicy.KEY_ENVELOPE_VERSION,
    val contextId: String = "",
    val generation: Long = 0L,
    val keyId: String = "",
    val recipientIdentityId: String = "",
    val recipientDeviceId: String = "",
    val senderIdentityId: String = "",
    val senderDeviceId: String = "",
    val grantId: String = "",
    val provenance: KeyProvenance = KeyProvenance.DIRECT_GRANT,
    val authorityEpoch: Long = 1L,
    val revocationEpoch: Long = 0L,
    val issuedAt: Long = 0L,
    val expiresAt: Long = 0L,
    val suite: String = SecurityPolicy.SUITE,
    val encapsulation: String = "",
    val ciphertext: String = "",
    val signature: String = ""
) {
    fun signingBytes(): ByteArray = canonicalOf(SecurityJson.encodeToString(serializer(), copy(signature = "")))

    fun aad(): ByteArray = CanonicalJson.encode(
        SecurityJson.parseToJsonElement(
            SecurityJson.encodeToString(
                serializer(),
                copy(encapsulation = "", ciphertext = "", signature = "")
            )
        )
    )

    fun hpkeInfo(): ByteArray = "atena/v2/key-envelope|$contextId|$generation|$keyId|$recipientIdentityId|$grantId|$provenance|$authorityEpoch|$revocationEpoch".toByteArray(Charsets.UTF_8)

    fun withSignature(value: ByteArray): KeyEnvelope = copy(signature = Encoding.b64(value))
}

@Serializable
data class EnvelopeHeader(
    val appId: String = "",
    val atenaId: String = "",
    val contract: String = "",
    val updatedAt: Long = 0L,
    val originDeviceId: String = "",
    val revision: Long = 0L,
    val opId: String = "",
    val sequence: Long = 0L,
    val securityProfile: String = SecurityProfile.SECURE.name,
    val securityVersion: Int = SecurityPolicy.ENVELOPE_VERSION,
    val policyEpoch: Long = 1L,
    val revocationEpoch: Long = 0L,
    val expiresAt: Long = 0L,
    val contentKind: String = "snapshot"
)

@Serializable
data class SecureEnvelope(
    val format: String = SecurityPolicy.ENVELOPE_FORMAT,
    val version: Int = SecurityPolicy.ENVELOPE_VERSION,
    val suite: String = SecurityPolicy.SUITE,
    val contextId: String = "",
    val keyId: String = "",
    val generation: Long = 1L,
    val nonce: String = "",
    val header: EnvelopeHeader = EnvelopeHeader(),
    val ciphertext: String = "",
    val signature: String = "",
    val senderIdentityId: String = "",
    val senderDeviceId: String = ""
) {
    fun unsignedForSignature(): SecureEnvelope = copy(signature = "")

    fun signingBytes(): ByteArray = canonicalOf(SecurityJson.encodeToString(serializer(), unsignedForSignature()))

    /** AAD authenticates every envelope field except the ciphertext bytes and signature. */
    fun aad(): ByteArray = CanonicalJson.encode(
        SecurityJson.parseToJsonElement(
            SecurityJson.encodeToString(
                serializer(),
                copy(ciphertext = "", signature = "")
            )
        )
    )

    fun withSignature(value: ByteArray): SecureEnvelope = copy(signature = Encoding.b64(value))
}

@Serializable
data class RecoveryRecord(
    val version: Int = SecurityPolicy.RECOVERY_RECORD_VERSION,
    val contextId: String = "",
    val fromGeneration: Long = 0L,
    val fromKeyId: String = "",
    val toGeneration: Long = 0L,
    val toKeyId: String = "",
    val successorActivatedAt: Long = 0L,
    val expiresAt: Long = 0L,
    val nonce: String = "",
    val ciphertext: String = "",
    val issuerIdentityId: String = "",
    val issuerDeviceId: String = "",
    val issuedAt: Long = 0L,
    val signature: String = ""
) {
    val recordId: String get() = "${contextId}:${fromGeneration}:$toGeneration"

    fun signingBytes(): ByteArray = canonicalOf(SecurityJson.encodeToString(serializer(), copy(signature = "")))

    fun aad(): ByteArray = "atena/v2/recovery-record|$contextId|$fromGeneration|$fromKeyId|$toGeneration|$toKeyId|$successorActivatedAt|$expiresAt|$issuerIdentityId|$issuerDeviceId".toByteArray(Charsets.UTF_8)

    fun hkdfInfo(): ByteArray = "atena/v2/recovery-link|$contextId|$fromGeneration|$toGeneration|$fromKeyId|$toKeyId".toByteArray(Charsets.UTF_8)

    fun withSignature(value: ByteArray): RecoveryRecord = copy(signature = Encoding.b64(value))
}

@Serializable
data class RotationProposal(
    val version: Int = 1,
    val contextId: String = "",
    val opId: String = "",
    val attemptId: String = "",
    val baseGeneration: Long = 0L,
    val targetGeneration: Long = 0L,
    val issuerIdentityId: String = "",
    val issuerDeviceId: String = "",
    val authorityEpoch: Long = 1L,
    val createdAt: Long = 0L,
    val signature: String = ""
) {
    fun signingBytes(): ByteArray = canonicalOf(SecurityJson.encodeToString(serializer(), copy(signature = "")))

    fun withSignature(value: ByteArray): RotationProposal = copy(signature = Encoding.b64(value))
}

@Serializable
data class RotationCommit(
    val version: Int = 1,
    val contextId: String = "",
    val opId: String = "",
    val attemptId: String = "",
    val generation: Long = 0L,
    val keyId: String = "",
    val baseGeneration: Long = 0L,
    val issuerIdentityId: String = "",
    val issuerDeviceId: String = "",
    val authorityEpoch: Long = 1L,
    val activatedAt: Long = 0L,
    val signature: String = ""
) {
    fun signingBytes(): ByteArray = canonicalOf(SecurityJson.encodeToString(serializer(), copy(signature = "")))

    fun withSignature(value: ByteArray): RotationCommit = copy(signature = Encoding.b64(value))
}

/** Result of validating a stream payload before storing it. */
object EnvelopeValidator {
    private val requiredEnvelopeFields = setOf(
        "format", "version", "suite", "contextId", "keyId", "generation", "nonce", "header", "ciphertext", "signature"
    )

    fun isV2(data: JsonElement?): Boolean {
        val obj: JsonObject = (data as? JsonObject) ?: return false
        if (!requiredEnvelopeFields.all { it in obj }) return false
        fun str(key: String): String? = (obj[key] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
        fun num(key: String): Long? = (obj[key] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()
        if (str("format") != SecurityPolicy.ENVELOPE_FORMAT) return false
        if ((num("version") ?: 0L) < SecurityPolicy.ENVELOPE_VERSION) return false
        if (str("suite") != SecurityPolicy.SUITE) return false
        if (str("contextId").isNullOrBlank() || str("keyId").isNullOrBlank()) return false
        if ((num("generation") ?: 0L) < 1L) return false
        val nonce = str("nonce") ?: return false
        val cipher = str("ciphertext") ?: return false
        val sig = str("signature") ?: return false
        val header = obj["header"] as? JsonObject ?: return false
        if (header.isEmpty()) return false
        return runCatching {
            Encoding.unb64(nonce).size == 12 && Encoding.unb64(cipher).isNotEmpty() && Encoding.unb64(sig).size == 64
        }.getOrDefault(false)
    }

    /**
     * Rejects downgrades once a stream is SECURE and requires a structurally
     * valid v2 envelope for secure writes. The server never decrypts anything.
     */
    fun validateIncoming(
        existingProfile: SecurityProfile,
        existingVersion: Int,
        incomingProfile: SecurityProfile,
        incomingVersion: Int,
        data: JsonElement?
    ): String? {
        if (existingProfile == SecurityProfile.SECURE) {
            if (incomingProfile != SecurityProfile.SECURE) return "security downgrade rejected"
            if (incomingVersion < SecurityPolicy.ENVELOPE_VERSION) return "security downgrade rejected"
            if (!isV2(data)) return "security downgrade rejected"
        } else if (incomingProfile == SecurityProfile.SECURE) {
            if (incomingVersion < SecurityPolicy.ENVELOPE_VERSION || !isV2(data)) return "invalid secure envelope"
        }
        if (incomingProfile == SecurityProfile.LEGACY && existingProfile == SecurityProfile.MIGRATING) {
            // MIGRATING accepts legacy reads, but a new write must not drop the profile silently.
            if (incomingVersion > 0) return "security downgrade rejected"
        }
        return null
    }
}

fun JsonObject.stringOrNull(key: String): String? =
    (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content

fun JsonElement.asObjectOrNull(): JsonObject? = this as? JsonObject

fun JsonElement.asObject(): JsonObject = jsonObject
