/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.security

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * Platform SPI that wraps the local storage key. Android implements it with
 * Android Keystore; desktop/Linux supplies a restricted file protector or a
 * system keyring protector.
 */
interface KeyProtector {
    val name: String
    fun wrap(plaintext: ByteArray): ByteArray
    fun unwrap(wrapped: ByteArray): ByteArray
}

/** Keyed AES-256-GCM protector; the platform layer owns the 32-byte wrapping key. */
class AesGcmKeyProtector(private val wrappingKey: ByteArray) : KeyProtector {
    init {
        if (wrappingKey.size != 32) throw AtenaSecurityException("key protector needs a 32-byte wrapping key")
    }

    override val name: String = "aes-256-gcm"

    override fun wrap(plaintext: ByteArray): ByteArray {
        val nonce = CryptoRandom.bytes(12)
        val cipher = AesGcm.seal(wrappingKey, nonce, plaintext, PROTECTOR_AAD)
        return byteArrayOf(1) + nonce + cipher
    }

    override fun unwrap(wrapped: ByteArray): ByteArray {
        if (wrapped.size < 1 + 12 + 16) throw AtenaSecurityException("invalid wrapped key")
        if (wrapped[0] != 1.toByte()) throw AtenaSecurityException("unsupported protector version")
        val nonce = wrapped.copyOfRange(1, 13)
        val cipher = wrapped.copyOfRange(13, wrapped.size)
        return AesGcm.open(wrappingKey, nonce, cipher, PROTECTOR_AAD)
    }

    companion object {
        private val PROTECTOR_AAD = "atena/v2/key-protector-v1".toByteArray(Charsets.UTF_8)
    }
}

/** Optional external anti-rollback anchor (peer checkpoint, OS witness, TPM...). */
interface RollbackWitness {
    fun latest(component: String): Long?
    fun observe(component: String, version: Long)
}

class InMemoryRollbackWitness : RollbackWitness {
    private val versions = HashMap<String, Long>()

    override fun latest(component: String): Long? = versions[component]

    override fun observe(component: String, version: Long) {
        val current = versions[component] ?: 0L
        if (version > current) versions[component] = version
    }
}

@Serializable
data class StoredRecord(
    val format: String = "atena-protected-state-v1",
    val version: Long,
    val protector: String,
    val wrapped: String,
    val wrappedSha256: String
)

/**
 * Atomic authenticated local state: encrypted by [protector], with a digest,
 * restricted permissions and monotonic version checked against a witness.
 */
class ProtectedStateStore(
    val directory: Path,
    private val protector: KeyProtector,
    private val witness: RollbackWitness? = null
) {
    private val knownVersions = HashMap<String, Long>()

    init {
        Files.createDirectories(directory)
        runCatching {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"))
        }
    }

    fun exists(component: String): Boolean = Files.exists(fileFor(component))

    fun save(component: String, payload: ByteArray, version: Long? = null): Long {
        val existing = runCatching { readRecord(component) }.getOrNull()
        val nextVersion = version ?: ((existing?.version ?: 0L) + 1L)
        val minimumVersion = maxOf(existing?.version ?: 0L, knownVersions[component] ?: 0L, witness?.latest(component) ?: 0L)
        if (nextVersion <= minimumVersion) {
            throw AtenaSecurityException("state version is not monotonic")
        }
        val wrapped = protector.wrap(payload)
        val record = StoredRecord(
            version = nextVersion,
            protector = protector.name,
            wrapped = Encoding.b64(wrapped),
            wrappedSha256 = recordDigest(component, nextVersion, protector.name, wrapped)
        )
        val file = fileFor(component)
        val tmp = Files.createTempFile(directory, ".$component-", ".tmp")
        try {
            runCatching { Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------")) }
            val bytes = SecurityJson.encodeToString(StoredRecord.serializer(), record).toByteArray(Charsets.UTF_8)
            FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { channel ->
                channel.write(ByteBuffer.wrap(bytes))
                channel.force(true)
            }
            runCatching {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }.recoverCatching {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
            }.getOrThrow()
            runCatching { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")) }
            runCatching {
                FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
            }
        } finally {
            runCatching { Files.deleteIfExists(tmp) }
        }
        knownVersions[component] = nextVersion
        witness?.observe(component, nextVersion)
        return nextVersion
    }

    fun load(component: String, minVersion: Long = 1L): ByteArray {
        val record = readRecord(component)
        if (record.format != "atena-protected-state-v1") throw AtenaSecurityException("unsupported protected state format")
        if (record.version < minVersion) throw AtenaSecurityException("state rollback rejected")
        val known = maxOf(knownVersions[component] ?: 0L, witness?.latest(component) ?: 0L)
        if (record.version < known) throw AtenaSecurityException("state rollback rejected")
        if (record.protector != protector.name) throw AtenaSecurityException("state protector mismatch")
        val wrapped = Encoding.unb64(record.wrapped)
        val expectedDigest = recordDigest(component, record.version, record.protector, wrapped)
        if (!Encoding.constantTimeEquals(expectedDigest.toByteArray(Charsets.UTF_8), record.wrappedSha256.toByteArray(Charsets.UTF_8))) {
            throw AtenaSecurityException("state integrity check failed")
        }
        val payload = protector.unwrap(wrapped)
        knownVersions[component] = maxOf(knownVersions[component] ?: 0L, record.version)
        witness?.observe(component, record.version)
        return payload
    }

    fun latestVersion(component: String): Long? =
        runCatching { readRecord(component).version }.getOrNull()

    private fun readRecord(component: String): StoredRecord {
        val file = fileFor(component)
        if (!Files.exists(file)) throw AtenaSecurityException("protected state not found")
        val text = Files.readString(file)
        return try {
            SecurityJson.decodeFromString(StoredRecord.serializer(), text)
        } catch (e: Exception) {
            throw AtenaSecurityException("corrupt protected state", e)
        }
    }

    private fun recordDigest(component: String, version: Long, protectorName: String, wrapped: ByteArray): String {
        val metadata = "atena/v2/protected-state|$component|$version|$protectorName|"
        return Encoding.sha256Hex(metadata.toByteArray(Charsets.UTF_8) + wrapped)
    }

    private fun fileFor(component: String): Path {
        if (component.isBlank() || component.any { !it.isLetterOrDigit() && it != '-' && it != '_' }) {
            throw AtenaSecurityException("invalid state component name")
        }
        return directory.resolve("$component.state")
    }
}

/** Keyring persistence backed by [ProtectedStateStore], with monotonic versions. */
class ProtectedKeyringPersistence(
    private val store: ProtectedStateStore,
    private val component: String = "keyring"
) : KeyringPersistence {
    override fun load(): ByteArray? {
        if (!store.exists(component)) return null
        return store.load(component)
    }

    override fun save(state: ByteArray) {
        store.save(component, state)
    }
}
