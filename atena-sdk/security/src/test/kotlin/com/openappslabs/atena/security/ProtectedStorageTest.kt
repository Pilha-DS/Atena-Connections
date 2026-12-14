package com.openappslabs.atena.security

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class ProtectedStorageTest {
    @Test
    fun `protected state store writes atomically with 0600 and detects tampering`() {
        val dir = Files.createTempDirectory("atena-protected-state")
        val protector = AesGcmKeyProtector(CryptoRandom.bytes(32))
        val store = ProtectedStateStore(dir, protector)
        val v1 = store.save("keyring", "state-1".toByteArray())
        assertEquals(1L, v1)
        assertContentEquals("state-1".toByteArray(), store.load("keyring"))
        val file = dir.resolve("keyring.state")
        val perms = Files.getPosixFilePermissions(file)
        assertEquals("rw-------", PosixFilePermissions.toString(perms))
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)))

        // Digest/tamper detection.
        val original = Files.readString(file)
        Files.writeString(file, original.replace("\"version\":1", "\"version\":2"))
        assertSecurityFailure { store.load("keyring") }
        Files.writeString(file, original)

        // Corrupt wrapped bytes are rejected by integrity digest.
        val parsed = SecurityJson.decodeFromString(StoredRecord.serializer(), original)
        val broken = parsed.copy(wrapped = Encoding.b64("broken".toByteArray()))
        Files.writeString(file, SecurityJson.encodeToString(StoredRecord.serializer(), broken))
        assertSecurityFailure { store.load("keyring") }
    }

    @Test
    fun `monotonic versions and rollback witness reject old state`() {
        val dir = Files.createTempDirectory("atena-protected-state-rollback")
        val protector = AesGcmKeyProtector(CryptoRandom.bytes(32))
        val witness = InMemoryRollbackWitness()
        val store = ProtectedStateStore(dir, protector, witness)
        store.save("keyring", "v1".toByteArray())
        store.save("keyring", "v2".toByteArray())
        assertEquals(2L, witness.latest("keyring"))
        assertContentEquals("v2".toByteArray(), store.load("keyring"))

        // Saving an explicitly lower version is refused.
        assertFailsWith<AtenaSecurityException> { store.save("keyring", "v1-again".toByteArray(), version = 1L) }

        // Replacing the file with a valid older record is caught by the witness.
        val oldDir = Files.createTempDirectory("atena-protected-old")
        val oldStore = ProtectedStateStore(oldDir, protector)
        oldStore.save("keyring", "old".toByteArray())
        Files.copy(oldDir.resolve("keyring.state"), dir.resolve("keyring.state"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        val freshStore = ProtectedStateStore(dir, protector, witness)
        assertSecurityFailure { freshStore.load("keyring") }
    }

    @Test
    fun `key protector rejects wrong wrapping key and accepts platform aes protector`() {
        val key = CryptoRandom.bytes(32)
        val protector = AesGcmKeyProtector(key)
        val wrapped = protector.wrap("secret".toByteArray())
        assertContentEquals("secret".toByteArray(), protector.unwrap(wrapped))
        assertSecurityFailure { AesGcmKeyProtector(CryptoRandom.bytes(32)).unwrap(wrapped) }
        assertFailsWith<AtenaSecurityException> { AesGcmKeyProtector(ByteArray(16)) }
    }
}
