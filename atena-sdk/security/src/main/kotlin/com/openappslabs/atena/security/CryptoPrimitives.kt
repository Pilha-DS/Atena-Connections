/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.security

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.hpke.HPKE
import org.bouncycastle.crypto.params.Argon2Parameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.GCMBlockCipher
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

    fun encodeText(element: JsonElement): String = compact.encodeToString(JsonElement.serializer(), sort(element))

    fun encode(element: JsonElement): ByteArray = encodeText(element).toByteArray(Charsets.UTF_8)

    private fun sort(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.entries.sortedBy { it.key }.associate { it.key to sort(it.value) })
        is JsonArray -> JsonArray(element.map(::sort))
        is JsonNull -> element
        is JsonPrimitive -> element
    }
}

/** Ed25519 signing key pair. The private seed never leaves this module's vault/storage path. */
class Ed25519KeyPair private constructor(
    private val seed: ByteArray,
    val publicBytes: ByteArray
) {
    val publicKey: Ed25519PublicKey get() = Ed25519PublicKey(publicBytes.copyOf())

    fun sign(message: ByteArray): ByteArray {
        val signer = Ed25519Signer()
        signer.init(true, Ed25519PrivateKeyParameters(seed, 0))
        signer.update(message, 0, message.size)
        return signer.generateSignature()
    }

    internal fun seedForStorage(): ByteArray = seed.copyOf()

    companion object {
        fun generate(): Ed25519KeyPair {
            val privateKey = Ed25519PrivateKeyParameters(SecureRandom())
            return Ed25519KeyPair(privateKey.encoded, privateKey.generatePublicKey().encoded)
        }

        fun fromSeed(seed: ByteArray): Ed25519KeyPair {
            if (seed.size != 32) throw AtenaSecurityException("invalid ed25519 seed")
            val priv = Ed25519PrivateKeyParameters(seed, 0)
            return Ed25519KeyPair(seed.copyOf(), priv.generatePublicKey().encoded)
        }
    }
}

class Ed25519PublicKey(private val raw: ByteArray) {
    fun rawBytes(): ByteArray = raw.copyOf()

    fun encoded(): String = Encoding.b64(raw)

    fun verify(message: ByteArray, signature: ByteArray): Boolean = try {
        val verifier = Ed25519Signer()
        verifier.init(false, Ed25519PublicKeyParameters(raw, 0))
        verifier.update(message, 0, message.size)
        verifier.verifySignature(signature)
    } catch (_: Exception) {
        false
    }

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

    internal fun privateParams(): X25519PrivateKeyParameters = X25519PrivateKeyParameters(privateBytes, 0)

    internal fun toBcKeyPair(): AsymmetricCipherKeyPair =
        AsymmetricCipherKeyPair(X25519PublicKeyParameters(publicBytes, 0), privateParams())

    companion object {
        fun generate(): X25519KeyPair {
            val priv = X25519PrivateKeyParameters(SecureRandom())
            return X25519KeyPair(priv.encoded, priv.generatePublicKey().encoded)
        }

        fun fromPrivate(raw: ByteArray): X25519KeyPair {
            if (raw.size != 32) throw AtenaSecurityException("invalid x25519 private key")
            val priv = X25519PrivateKeyParameters(raw, 0)
            return X25519KeyPair(raw.copyOf(), priv.generatePublicKey().encoded)
        }
    }
}

class X25519PublicKey(private val raw: ByteArray) {
    fun rawBytes(): ByteArray = raw.copyOf()

    fun encoded(): String = Encoding.b64(raw)

    internal fun params(): X25519PublicKeyParameters = X25519PublicKeyParameters(raw, 0)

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
    private val hpke = HPKE(
        HPKE.mode_base,
        HPKE.kem_X25519_SHA256,
        HPKE.kdf_HKDF_SHA256,
        HPKE.aead_AES_GCM256
    )
    private val hpkeAuth = HPKE(
        HPKE.mode_auth,
        HPKE.kem_X25519_SHA256,
        HPKE.kdf_HKDF_SHA256,
        HPKE.aead_AES_GCM256
    )

    fun sealBase(recipient: X25519PublicKey, info: ByteArray, aad: ByteArray, plaintext: ByteArray): HpkeSealed {
        return try {
            val ctx = hpke.setupBaseS(recipient.params(), info)
            // BouncyCastle HPKE takes (aad, plaintext).
            HpkeSealed(ctx.encapsulation, ctx.seal(aad, plaintext))
        } catch (e: Exception) {
            throw AtenaSecurityException("hpke seal failed", e)
        }
    }

    fun openBase(recipient: X25519KeyPair, encapsulation: ByteArray, info: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray {
        return try {
            val ctx = hpke.setupBaseR(encapsulation, recipient.toBcKeyPair(), info)
            ctx.open(aad, ciphertext)
        } catch (e: Exception) {
            throw AtenaSecurityException("hpke open failed", e)
        }
    }

    fun sealAuth(sender: X25519KeyPair, recipient: X25519PublicKey, info: ByteArray, aad: ByteArray, plaintext: ByteArray): HpkeSealed {
        return try {
            val ctx = hpkeAuth.setupAuthS(recipient.params(), info, sender.toBcKeyPair())
            HpkeSealed(ctx.encapsulation, ctx.seal(aad, plaintext))
        } catch (e: Exception) {
            throw AtenaSecurityException("hpke auth seal failed", e)
        }
    }

    fun openAuth(
        recipient: X25519KeyPair,
        sender: X25519PublicKey,
        encapsulation: ByteArray,
        info: ByteArray,
        aad: ByteArray,
        ciphertext: ByteArray
    ): ByteArray {
        return try {
            val ctx = hpkeAuth.setupAuthR(encapsulation, recipient.toBcKeyPair(), info, sender.params())
            ctx.open(aad, ciphertext)
        } catch (e: Exception) {
            throw AtenaSecurityException("hpke auth open failed", e)
        }
    }

    /** Exports channel key material from an authenticated context. */
    fun openAuthExport(
        recipient: X25519KeyPair,
        sender: X25519PublicKey,
        encapsulation: ByteArray,
        info: ByteArray,
        exporterContext: ByteArray,
        length: Int = 32
    ): ByteArray {
        return try {
            val ctx = hpkeAuth.setupAuthR(encapsulation, recipient.toBcKeyPair(), info, sender.params())
            ctx.export(exporterContext, length)
        } catch (e: Exception) {
            throw AtenaSecurityException("hpke auth export failed", e)
        }
    }

    fun sealAuthExport(
        sender: X25519KeyPair,
        recipient: X25519PublicKey,
        info: ByteArray,
        exporterContext: ByteArray,
        length: Int = 32
    ): Pair<ByteArray, ByteArray> {
        return try {
            val ctx = hpkeAuth.setupAuthS(recipient.params(), info, sender.toBcKeyPair())
            ctx.encapsulation to ctx.export(exporterContext, length)
        } catch (e: Exception) {
            throw AtenaSecurityException("hpke auth export failed", e)
        }
    }
}

object Hkdf {
    fun derive(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int = 32): ByteArray {
        val generator = HKDFBytesGenerator(SHA256Digest())
        generator.init(HKDFParameters(ikm, salt, info))
        val out = ByteArray(length)
        generator.generateBytes(out, 0, length)
        return out
    }

    fun derive(ikm: ByteArray, salt: ByteArray, info: String, length: Int = 32): ByteArray =
        derive(ikm, salt, info.toByteArray(Charsets.UTF_8), length)
}

object AesGcm {
    fun seal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
        require(key.size == 32) { "AES-256-GCM requires a 32-byte key" }
        require(nonce.size == 12) { "AES-GCM nonce must be 96 bits" }
        return try {
            val cipher = GCMBlockCipher(AESEngine.newInstance())
            cipher.init(true, AEADParameters(KeyParameter(key), 128, nonce, aad))
            val out = ByteArray(cipher.getOutputSize(plaintext.size))
            var len = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
            len += cipher.doFinal(out, len)
            out.copyOf(len)
        } catch (e: Exception) {
            throw AtenaSecurityException("aead seal failed", e)
        }
    }

    fun open(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray {
        require(key.size == 32) { "AES-256-GCM requires a 32-byte key" }
        require(nonce.size == 12) { "AES-GCM nonce must be 96 bits" }
        return try {
            val cipher = GCMBlockCipher(AESEngine.newInstance())
            cipher.init(false, AEADParameters(KeyParameter(key), 128, nonce, aad))
            val out = ByteArray(cipher.getOutputSize(ciphertext.size))
            var len = cipher.processBytes(ciphertext, 0, ciphertext.size, out, 0)
            len += cipher.doFinal(out, len)
            out.copyOf(len)
        } catch (e: Exception) {
            throw AtenaSecurityException("aead authentication failed", e)
        }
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
        val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withSalt(salt)
            .withSecret(secret)
            .withMemoryAsKB(memoryKb)
            .withIterations(iterations)
            .withParallelism(parallelism)
            .build()
        val generator = Argon2BytesGenerator()
        generator.init(params)
        val out = ByteArray(length)
        generator.generateBytes(passphrase, out)
        return out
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
