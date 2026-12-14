/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.android

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.openappslabs.atena.security.AtenaSecurityException
import com.openappslabs.atena.security.KeyProtector
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore protector: the local storage wrapping key never leaves the
 * Keystore. AES-256-GCM wraps the Security Core state with a versioned format.
 */
class AndroidKeystoreKeyProtector(
    private val alias: String = "atena.security.wrap.v1"
) : KeyProtector {

    override val name: String = "android-keystore"

    override fun wrap(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        cipher.updateAAD(AAD)
        val iv = cipher.iv
        if (iv.size != IV_SIZE) throw AtenaSecurityException("unexpected keystore IV size")
        val encrypted = cipher.doFinal(plaintext)
        return byteArrayOf(VERSION) + iv + encrypted
    }

    override fun unwrap(wrapped: ByteArray): ByteArray {
        if (wrapped.size < 1 + IV_SIZE + TAG_BITS / 8) throw AtenaSecurityException("invalid wrapped key")
        if (wrapped[0] != VERSION) throw AtenaSecurityException("unsupported protector version")
        val iv = wrapped.copyOfRange(1, 1 + IV_SIZE)
        val encrypted = wrapped.copyOfRange(1 + IV_SIZE, wrapped.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(AAD)
        return try {
            cipher.doFinal(encrypted)
        } catch (e: Exception) {
            throw AtenaSecurityException("wrapped key authentication failed", e)
        }
    }

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_SIZE = 12
        private const val TAG_BITS = 128
        private const val VERSION: Byte = 1
        private val AAD = "atena/v2/key-protector-v1".toByteArray(Charsets.UTF_8)
    }
}
