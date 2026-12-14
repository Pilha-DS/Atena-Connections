/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.security

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
private data class StoredAuthority(
    val accountId: String,
    val epoch: Long,
    val rootSeed: String
)

@Serializable
private data class StoredIdentity(
    val identity: IdentitySeeds
)

/** Protected persistence for the root authority key; the seed never leaves the module in clear. */
class ProtectedAuthorityStore(
    private val store: ProtectedStateStore,
    private val component: String = "authority"
) {
    fun exists(): Boolean = store.exists(component)

    fun loadOrCreate(accountId: String, epoch: Long = 1L, now: Long = System.currentTimeMillis()): IdentityAuthority {
        if (!store.exists(component)) {
            val authority = IdentityAuthority.create(accountId, epoch)
            save(authority)
            return authority
        }
        val raw = store.load(component)
        val stored = runCatching {
            SecurityJson.decodeFromString(StoredAuthority.serializer(), raw.toString(Charsets.UTF_8))
        }.getOrElse { throw AtenaSecurityException("corrupt authority state", it) }
        if (stored.accountId != accountId) throw AtenaSecurityException("authority account mismatch")
        return IdentityAuthority.fromRootSeed(stored.accountId, Encoding.unb64(stored.rootSeed), stored.epoch)
    }

    fun save(authority: IdentityAuthority) {
        val data = StoredAuthority(
            accountId = authority.accountId,
            epoch = authority.epoch,
            rootSeed = Encoding.b64(authority.rootSeedForVault())
        )
        store.save(component, SecurityJson.encodeToString(StoredAuthority.serializer(), data).toByteArray(Charsets.UTF_8))
    }
}

/** Protected persistence for the universal device identity key pairs. */
class ProtectedIdentityStore(
    private val store: ProtectedStateStore,
    private val component: String = "identity"
) {
    fun exists(): Boolean = store.exists(component)

    fun load(): DeviceIdentity? {
        if (!store.exists(component)) return null
        val raw = store.load(component)
        val stored = runCatching {
            SecurityJson.decodeFromString(StoredIdentity.serializer(), raw.toString(Charsets.UTF_8))
        }.getOrElse { throw AtenaSecurityException("corrupt identity state", it) }
        return DeviceIdentity.fromSeeds(stored.identity)
    }

    fun loadOrCreate(deviceId: String): DeviceIdentity {
        load()?.let { existing ->
            if (existing.deviceId != deviceId) throw AtenaSecurityException("protected identity belongs to another device")
            return existing
        }
        val created = DeviceIdentity.generate(deviceId)
        save(created)
        return created
    }

    fun save(identity: DeviceIdentity) {
        val data = StoredIdentity(identity.exportSeeds())
        store.save(component, SecurityJson.encodeToString(StoredIdentity.serializer(), data).toByteArray(Charsets.UTF_8))
    }
}

/**
 * File-backed protector for JVM/desktop environments. The 32-byte wrapping
 * key is created atomically with 0600 permissions; Android should supply an
 * Android Keystore protector instead.
 */
class FileBackedKeyProtector(
    private val keyFile: java.nio.file.Path
) : KeyProtector {
    private val delegate: AesGcmKeyProtector by lazy { AesGcmKeyProtector(loadOrCreateKey()) }

    override val name: String = "aes-256-gcm-file"

    override fun wrap(plaintext: ByteArray): ByteArray = delegate.wrap(plaintext)

    override fun unwrap(wrapped: ByteArray): ByteArray = delegate.unwrap(wrapped)

    private fun loadOrCreateKey(): ByteArray {
        val parent = keyFile.toAbsolutePath().parent
        if (parent != null) java.nio.file.Files.createDirectories(parent)
        if (java.nio.file.Files.exists(keyFile)) {
            val bytes = java.nio.file.Files.readAllBytes(keyFile)
            if (bytes.size != 32) throw AtenaSecurityException("invalid wrapping key file")
            return bytes
        }
        val generated = CryptoRandom.bytes(32)
        val tmp = java.nio.file.Files.createTempFile(parent, ".atena-key-", ".tmp")
        try {
            runCatching {
                java.nio.file.Files.setPosixFilePermissions(
                    tmp,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")
                )
            }
            java.nio.file.Files.write(tmp, generated)
            runCatching {
                java.nio.file.Files.setPosixFilePermissions(
                    tmp,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")
                )
            }
            runCatching {
                java.nio.file.Files.move(
                    tmp,
                    keyFile,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE
                )
            }.recoverCatching {
                java.nio.file.Files.move(tmp, keyFile)
            }.getOrThrow()
        } finally {
            runCatching { java.nio.file.Files.deleteIfExists(tmp) }
        }
        return generated
    }
}
