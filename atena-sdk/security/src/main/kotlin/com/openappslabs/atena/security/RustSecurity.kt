/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.security

import com.openappslabs.atena.core.generated.AtenaCoreException
import com.openappslabs.atena.core.generated.HpkeExport
import com.openappslabs.atena.core.generated.HpkeSealed
import com.openappslabs.atena.core.generated.aesGcmOpen as rustAesGcmOpen
import com.openappslabs.atena.core.generated.aesGcmSeal as rustAesGcmSeal
import com.openappslabs.atena.core.generated.argon2idDerive as rustArgon2idDerive
import com.openappslabs.atena.core.generated.canonicalJson as rustCanonicalJson
import com.openappslabs.atena.core.generated.ed25519Generate as rustEd25519Generate
import com.openappslabs.atena.core.generated.ed25519PublicKey as rustEd25519PublicKey
import com.openappslabs.atena.core.generated.ed25519Sign as rustEd25519Sign
import com.openappslabs.atena.core.generated.ed25519Verify as rustEd25519Verify
import com.openappslabs.atena.core.generated.envelopeIsV2 as rustEnvelopeIsV2
import com.openappslabs.atena.core.generated.hkdfSha256 as rustHkdfSha256
import com.openappslabs.atena.core.generated.hpkeOpenAuth as rustHpkeOpenAuth
import com.openappslabs.atena.core.generated.hpkeOpenAuthExport as rustHpkeOpenAuthExport
import com.openappslabs.atena.core.generated.hpkeOpenBase as rustHpkeOpenBase
import com.openappslabs.atena.core.generated.hpkeSealAuth as rustHpkeSealAuth
import com.openappslabs.atena.core.generated.hpkeSealAuthExport as rustHpkeSealAuthExport
import com.openappslabs.atena.core.generated.hpkeSealBase as rustHpkeSealBase
import com.openappslabs.atena.core.generated.validateIncomingEnvelope as rustValidateIncomingEnvelope
import com.openappslabs.atena.core.generated.x25519Generate as rustX25519Generate
import com.openappslabs.atena.core.generated.x25519PublicKey as rustX25519PublicKey
import java.nio.ByteBuffer

/**
 * Internal adapter between the public Kotlin security primitives and the Rust
 * core. Every operation is a single coarse-grained call; byte arrays cross the
 * boundary through direct buffers without an intermediate heap copy.
 */
internal object RustSecurity {

    private fun direct(bytes: ByteArray): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(bytes.size)
        buffer.put(bytes)
        buffer.flip()
        return buffer
    }

    private inline fun <T> translate(message: String, block: () -> T): T = try {
        block()
    } catch (error: AtenaCoreException) {
        throw AtenaSecurityException(message, error)
    }

    fun ed25519Generate(): ByteArray = translate("ed25519 key generation failed") {
        rustEd25519Generate()
    }

    fun ed25519PublicKey(seed: ByteArray): ByteArray {
        if (seed.size != 32) throw AtenaSecurityException("invalid ed25519 seed")
        return translate("ed25519 public key failed") {
            rustEd25519PublicKey(direct(seed))
        }
    }

    fun ed25519Sign(seed: ByteArray, message: ByteArray): ByteArray =
        translate("ed25519 sign failed") {
            rustEd25519Sign(direct(seed), direct(message))
        }

    fun ed25519Verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean = try {
        rustEd25519Verify(direct(publicKey), direct(message), direct(signature))
    } catch (_: Throwable) {
        false
    }

    fun x25519Generate(): ByteArray = translate("x25519 key generation failed") {
        rustX25519Generate()
    }

    fun x25519PublicKey(privateKey: ByteArray): ByteArray {
        if (privateKey.size != 32) throw AtenaSecurityException("invalid x25519 private key")
        return translate("x25519 public key failed") {
            rustX25519PublicKey(direct(privateKey))
        }
    }

    fun hpkeSealBase(
        recipientPublic: ByteArray,
        info: ByteArray,
        aad: ByteArray,
        plaintext: ByteArray
    ): HpkeSealed = translate("hpke seal failed") {
        rustHpkeSealBase(direct(recipientPublic), direct(info), direct(aad), direct(plaintext))
    }

    fun hpkeOpenBase(
        recipientPrivate: ByteArray,
        encapsulation: ByteArray,
        info: ByteArray,
        aad: ByteArray,
        ciphertext: ByteArray
    ): ByteArray = translate("hpke open failed") {
        rustHpkeOpenBase(
            direct(recipientPrivate),
            direct(encapsulation),
            direct(info),
            direct(aad),
            direct(ciphertext)
        )
    }

    fun hpkeSealAuth(
        senderPrivate: ByteArray,
        recipientPublic: ByteArray,
        info: ByteArray,
        aad: ByteArray,
        plaintext: ByteArray
    ): HpkeSealed = translate("hpke auth seal failed") {
        rustHpkeSealAuth(
            direct(senderPrivate),
            direct(recipientPublic),
            direct(info),
            direct(aad),
            direct(plaintext)
        )
    }

    fun hpkeOpenAuth(
        recipientPrivate: ByteArray,
        senderPublic: ByteArray,
        encapsulation: ByteArray,
        info: ByteArray,
        aad: ByteArray,
        ciphertext: ByteArray
    ): ByteArray = translate("hpke auth open failed") {
        rustHpkeOpenAuth(
            direct(recipientPrivate),
            direct(senderPublic),
            direct(encapsulation),
            direct(info),
            direct(aad),
            direct(ciphertext)
        )
    }

    fun hpkeOpenAuthExport(
        recipientPrivate: ByteArray,
        senderPublic: ByteArray,
        encapsulation: ByteArray,
        info: ByteArray,
        exporterContext: ByteArray,
        length: Int
    ): ByteArray = translate("hpke auth export failed") {
        rustHpkeOpenAuthExport(
            direct(recipientPrivate),
            direct(senderPublic),
            direct(encapsulation),
            direct(info),
            direct(exporterContext),
            length
        )
    }

    fun hpkeSealAuthExport(
        senderPrivate: ByteArray,
        recipientPublic: ByteArray,
        info: ByteArray,
        exporterContext: ByteArray,
        length: Int
    ): HpkeExport = translate("hpke auth export failed") {
        rustHpkeSealAuthExport(
            direct(senderPrivate),
            direct(recipientPublic),
            direct(info),
            direct(exporterContext),
            length
        )
    }

    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray =
        translate("hkdf failed") {
            rustHkdfSha256(direct(ikm), direct(salt), direct(info), length)
        }

    fun aesGcmSeal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray =
        translate("aead seal failed") {
            rustAesGcmSeal(direct(key), direct(nonce), direct(plaintext), direct(aad))
        }

    fun aesGcmOpen(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray =
        translate("aead authentication failed") {
            rustAesGcmOpen(direct(key), direct(nonce), direct(ciphertext), direct(aad))
        }

    fun canonicalJson(input: String): String = translate("canonical JSON failed") {
        rustCanonicalJson(input)
    }

    fun envelopeIsV2(dataJson: String?): Boolean = try {
        rustEnvelopeIsV2(dataJson)
    } catch (_: Throwable) {
        false
    }

    fun validateIncomingEnvelope(
        existingProfile: String,
        existingVersion: Int,
        incomingProfile: String,
        incomingVersion: Int,
        dataJson: String?
    ): String? = translate("envelope validation failed") {
        rustValidateIncomingEnvelope(
            existingProfile,
            existingVersion,
            incomingProfile,
            incomingVersion,
            dataJson
        )
    }

    fun argon2idDerive(
        passphrase: ByteArray,
        salt: ByteArray,
        secret: ByteArray,
        memoryKb: Int,
        iterations: Int,
        parallelism: Int,
        length: Int
    ): ByteArray = translate("argon2id derivation failed") {
        rustArgon2idDerive(
            direct(passphrase),
            direct(salt),
            direct(secret),
            memoryKb,
            iterations,
            parallelism,
            length
        )
    }
}
