/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.security

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Runtime security failure with a stable, non-secret message. */
class AtenaSecurityException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Injectable clock so security deadlines are deterministic in tests. */
fun interface SecurityClock {
    fun now(): Long

    companion object {
        val System: SecurityClock = SecurityClock { java.lang.System.currentTimeMillis() }
    }
}

object CryptoRandom {
    private val random = SecureRandom()

    fun bytes(count: Int): ByteArray {
        require(count > 0) { "count must be positive" }
        val out = ByteArray(count)
        random.nextBytes(out)
        return out
    }

    fun id(bytes: Int = 16): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes(bytes))
}

object Encoding {
    private val b64 = Base64.getEncoder()
    private val b64d = Base64.getDecoder()

    fun b64(bytes: ByteArray): String = b64.encodeToString(bytes)

    fun unb64(value: String): ByteArray = try {
        b64d.decode(value)
    } catch (e: IllegalArgumentException) {
        throw AtenaSecurityException("invalid base64", e)
    }

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    fun unhex(value: String): ByteArray {
        if (value.length % 2 != 0) throw AtenaSecurityException("invalid hex")
        return try {
            ByteArray(value.length / 2) { i -> value.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        } catch (e: NumberFormatException) {
            throw AtenaSecurityException("invalid hex", e)
        }
    }

    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    fun sha256Hex(bytes: ByteArray): String = hex(sha256(bytes))

    fun sha256Hex(value: String): String = sha256Hex(value.toByteArray(Charsets.UTF_8))

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)
}

/**
 * Canonical JSON: keys sorted lexicographically, no insignificant whitespace,
 * arrays kept in order. Signatures and AADs always bind these bytes, so two
 * implementations never sign different encodings of the same object.
 */
object CanonicalJson {
    private val compact = Json { encodeDefaults = true }

    fun encodeText(element: JsonElement): String =
        RustSecurity.canonicalJson(compact.encodeToString(JsonElement.serializer(), element))

    fun encode(element: JsonElement): ByteArray = encodeText(element).toByteArray(Charsets.UTF_8)
}

/** Ed25519 signing key pair. The private seed never leaves this module's vault/storage path. */
class Ed25519KeyPair private constructor(
    private val seed: ByteArray,
    val publicBytes: ByteArray
) {
    val publicKey: Ed25519PublicKey get() = Ed25519PublicKey(publicBytes.copyOf())

    fun sign(message: ByteArray): ByteArray = RustSecurity.ed25519Sign(seed, message)

    internal fun seedForStorage(): ByteArray = seed.copyOf()

    companion object {
        fun generate(): Ed25519KeyPair {
            val seed = RustSecurity.ed25519Generate()
            return Ed25519KeyPair(seed, RustSecurity.ed25519PublicKey(seed))
        }

        fun fromSeed(seed: ByteArray): Ed25519KeyPair {
            if (seed.size != 32) throw AtenaSecurityException("invalid ed25519 seed")
            return Ed25519KeyPair(seed.copyOf(), RustSecurity.ed25519PublicKey(seed))
        }
    }
}

class Ed25519PublicKey(private val raw: ByteArray) {
    fun rawBytes(): ByteArray = raw.copyOf()

    fun encoded(): String = Encoding.b64(raw)

    fun verify(message: ByteArray, signature: ByteArray): Boolean =
        RustSecurity.ed25519Verify(raw, message, signature)

    companion object {
        fun fromEncoded(value: String): Ed25519PublicKey = Ed25519PublicKey(Encoding.unb64(value))
        fun fromRaw(raw: ByteArray): Ed25519PublicKey = Ed25519PublicKey(raw.copyOf())
    }
}

/** X25519 key agreement pair. Independent from the Ed25519 identity keys. */
class X25519KeyPair private constructor(
    private val privateBytes: ByteArray,
    val publicBytes: ByteArray
) {
    val publicKey: X25519PublicKey get() = X25519PublicKey(publicBytes.copyOf())

    internal fun privateForStorage(): ByteArray = privateBytes.copyOf()

    internal fun privateBytes(): ByteArray = privateBytes

    companion object {
        fun generate(): X25519KeyPair {
            val privateKey = RustSecurity.x25519Generate()
            return X25519KeyPair(privateKey, RustSecurity.x25519PublicKey(privateKey))
        }

        fun fromPrivate(raw: ByteArray): X25519KeyPair {
            if (raw.size != 32) throw AtenaSecurityException("invalid x25519 private key")
            return X25519KeyPair(raw.copyOf(), RustSecurity.x25519PublicKey(raw))
        }
    }
}

class X25519PublicKey(private val raw: ByteArray) {
    fun rawBytes(): ByteArray = raw.copyOf()

    fun encoded(): String = Encoding.b64(raw)

    internal fun rawForRust(): ByteArray = raw

    companion object {
        fun fromEncoded(value: String): X25519PublicKey = X25519PublicKey(Encoding.unb64(value))
        fun fromRaw(raw: ByteArray): X25519PublicKey = X25519PublicKey(raw.copyOf())
    }
}

data class HpkeSealed(
    val encapsulation: ByteArray,
    val ciphertext: ByteArray
) {
    override fun equals(other: Any?): Boolean = other is HpkeSealed &&
        encapsulation.contentEquals(other.encapsulation) && ciphertext.contentEquals(other.ciphertext)

    override fun hashCode(): Int = 31 * encapsulation.contentHashCode() + ciphertext.contentHashCode()
}

/**
 * RFC 9180 HPKE with DHKEM(X25519, HKDF-SHA256), HKDF-SHA256 and AES-256-GCM.
 * Auth mode additionally authenticates the sender's static X25519 key; the
 * sender's Ed25519 certificate authenticates that key.
 */
object Hpke {
    fun sealBase(recipient: X25519PublicKey, info: ByteArray, aad: ByteArray, plaintext: ByteArray): HpkeSealed {
        val sealed = RustSecurity.hpkeSealBase(recipient.rawForRust(), info, aad, plaintext)
        return HpkeSealed(sealed.encapsulation, sealed.ciphertext)
    }

    fun openBase(recipient: X25519KeyPair, encapsulation: ByteArray, info: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray =
        RustSecurity.hpkeOpenBase(recipient.privateBytes(), encapsulation, info, aad, ciphertext)

    fun sealAuth(sender: X25519KeyPair, recipient: X25519PublicKey, info: ByteArray, aad: ByteArray, plaintext: ByteArray): HpkeSealed {
        val sealed = RustSecurity.hpkeSealAuth(
            sender.privateBytes(),
            recipient.rawForRust(),
            info,
            aad,
            plaintext
        )
        return HpkeSealed(sealed.encapsulation, sealed.ciphertext)
    }

    fun openAuth(
        recipient: X25519KeyPair,
        sender: X25519PublicKey,
        encapsulation: ByteArray,
        info: ByteArray,
        aad: ByteArray,
        ciphertext: ByteArray
    ): ByteArray = RustSecurity.hpkeOpenAuth(
        recipient.privateBytes(),
        sender.rawForRust(),
        encapsulation,
        info,
        aad,
        ciphertext
    )

    /** Exports channel key material from an authenticated context. */
    fun openAuthExport(
        recipient: X25519KeyPair,
        sender: X25519PublicKey,
        encapsulation: ByteArray,
        info: ByteArray,
        exporterContext: ByteArray,
        length: Int = 32
    ): ByteArray = RustSecurity.hpkeOpenAuthExport(
        recipient.privateBytes(),
        sender.rawForRust(),
        encapsulation,
        info,
        exporterContext,
        length
    )

    fun sealAuthExport(
        sender: X25519KeyPair,
        recipient: X25519PublicKey,
        info: ByteArray,
        exporterContext: ByteArray,
        length: Int = 32
    ): Pair<ByteArray, ByteArray> {
        val result = RustSecurity.hpkeSealAuthExport(
            sender.privateBytes(),
            recipient.rawForRust(),
            info,
            exporterContext,
            length
        )
        return result.encapsulation to result.exported
    }
}

object Hkdf {
    fun derive(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int = 32): ByteArray =
        RustSecurity.hkdfSha256(ikm, salt, info, length)

    fun derive(ikm: ByteArray, salt: ByteArray, info: String, length: Int = 32): ByteArray =
        derive(ikm, salt, info.toByteArray(Charsets.UTF_8), length)
}

object AesGcm {
    fun seal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
        require(key.size == 32) { "AES-256-GCM requires a 32-byte key" }
        require(nonce.size == 12) { "AES-GCM nonce must be 96 bits" }
        return RustSecurity.aesGcmSeal(key, nonce, plaintext, aad)
    }

    fun open(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray {
        require(key.size == 32) { "AES-256-GCM requires a 32-byte key" }
        require(nonce.size == 12) { "AES-GCM nonce must be 96 bits" }
        return RustSecurity.aesGcmOpen(key, nonce, ciphertext, aad)
    }
}

/** Argon2id is used only for optional low-entropy user passphrases. */
object Argon2id {
    fun derive(
        passphrase: CharArray,
        salt: ByteArray,
        secret: ByteArray,
        memoryKb: Int,
        iterations: Int,
        parallelism: Int,
        length: Int = 32
    ): ByteArray {
        require(salt.size in 8..64) { "Argon2 salt must be 8..64 bytes" }
        require(memoryKb >= 8) { "Argon2 memory too small" }
        require(iterations >= 1) { "Argon2 iterations must be >= 1" }
        require(parallelism in 1..16) { "invalid Argon2 parallelism" }
        return RustSecurity.argon2idDerive(
            String(passphrase).toByteArray(Charsets.UTF_8),
            salt,
            secret,
            memoryKb,
            iterations,
            parallelism,
            length
        )
    }
}

/** Persisted nonce prefix + monotonic counter; 96-bit nonce = 8-byte prefix + 4-byte counter. */
@Serializable
data class NonceState(
    val prefix: String,
    val counter: Long = 0L
) {
    fun reserve(): Pair<ByteArray, NonceState> {
        if (counter > 0xFFFF_FFFFL) throw AtenaSecurityException("nonce counter exhausted")
        val prefixBytes = Encoding.unhex(prefix)
        if (prefixBytes.size != 8) throw AtenaSecurityException("invalid nonce prefix")
        val counterBytes = ByteArray(4)
        counterBytes[0] = ((counter ushr 24) and 0xFF).toByte()
        counterBytes[1] = ((counter ushr 16) and 0xFF).toByte()
        counterBytes[2] = ((counter ushr 8) and 0xFF).toByte()
        counterBytes[3] = (counter and 0xFF).toByte()
        return (prefixBytes + counterBytes) to copy(counter = counter + 1)
    }

    companion object {
        fun fresh(): NonceState = NonceState(Encoding.hex(CryptoRandom.bytes(8)), 0L)
    }
}

/** SAS/fingerprint helper shown to the user during pairing. */
fun shortAuthenticationString(bytes: ByteArray): String {
    val digest = Encoding.sha256(bytes)
    val number = ((digest[0].toInt() and 0xFF).toLong() shl 16 or
        ((digest[1].toInt() and 0xFF).toLong() shl 8) or
        (digest[2].toInt() and 0xFF).toLong()) % 1_000_000L
    return number.toString().padStart(6, '0').chunked(3).joinToString(" ")
}
