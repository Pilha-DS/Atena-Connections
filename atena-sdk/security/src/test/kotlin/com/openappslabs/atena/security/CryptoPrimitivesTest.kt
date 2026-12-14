package com.openappslabs.atena.security

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CryptoPrimitivesTest {
    @Test
    fun `ed25519 matches RFC 8032 test vector 1`() {
        val seed = Encoding.unhex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
        val expectedPublic = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
        val expectedSignature =
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"
        val key = Ed25519KeyPair.fromSeed(seed)
        assertEquals(expectedPublic, Encoding.hex(key.publicBytes))
        val signature = key.sign(ByteArray(0))
        assertEquals(expectedSignature, Encoding.hex(signature))
        assertTrue(key.publicKey.verify(ByteArray(0), signature))
        assertFalse(key.publicKey.verify("tampered".toByteArray(), signature))
    }

    @Test
    fun `x25519 and hpke base and auth roundtrip defend against tampering`() {
        val sender = X25519KeyPair.generate()
        val recipient = X25519KeyPair.generate()
        val info = "context-info".toByteArray()
        val aad = "context-aad".toByteArray()
        val plaintext = "segredo de conteudo".toByteArray()

        val base = Hpke.sealBase(recipient.publicKey, info, aad, plaintext)
        assertContentEquals(
            plaintext,
            Hpke.openBase(recipient, base.encapsulation, info, aad, base.ciphertext)
        )
        assertSecurityFailure {
            Hpke.openBase(recipient, base.encapsulation, info, "other-aad".toByteArray(), base.ciphertext)
        }

        val auth = Hpke.sealAuth(sender, recipient.publicKey, info, aad, plaintext)
        assertContentEquals(
            plaintext,
            Hpke.openAuth(recipient, sender.publicKey, auth.encapsulation, info, aad, auth.ciphertext)
        )
        assertSecurityFailure {
            val wrong = X25519KeyPair.generate()
            Hpke.openAuth(recipient, wrong.publicKey, auth.encapsulation, info, aad, auth.ciphertext)
        }
        assertNotEquals(Encoding.hex(sender.publicBytes), Encoding.hex(sender.privateForStorage()))
    }

    @Test
    fun `hkdf matches RFC 5869 test case 1`() {
        val ikm = ByteArray(22) { 0x0b }
        val salt = Encoding.unhex("000102030405060708090a0b0c")
        val info = Encoding.unhex("f0f1f2f3f4f5f6f7f8f9")
        val expected =
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"
        assertEquals(expected, Encoding.hex(Hkdf.derive(ikm, salt, info, 42)))
    }

    @Test
    fun `aes gcm roundtrip rejects altered ciphertext and aad`() {
        val key = CryptoRandom.bytes(32)
        val nonce = CryptoRandom.bytes(12)
        val aad = "aad".toByteArray()
        val cipher = AesGcm.seal(key, nonce, "payload".toByteArray(), aad)
        assertContentEquals("payload".toByteArray(), AesGcm.open(key, nonce, cipher, aad))

        val tampered = cipher.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertFailsWith<AtenaSecurityException> { AesGcm.open(key, nonce, tampered, aad) }
        assertFailsWith<AtenaSecurityException> { AesGcm.open(key, nonce, cipher, "other".toByteArray()) }
    }

    @Test
    fun `argon2id is deterministic and keyed by the recovery secret`() {
        val salt = CryptoRandom.bytes(16)
        val secret = CryptoRandom.bytes(32)
        val a = Argon2id.derive("passphrase".toCharArray(), salt, secret, memoryKb = 64, iterations = 2, parallelism = 1)
        val b = Argon2id.derive("passphrase".toCharArray(), salt, secret, memoryKb = 64, iterations = 2, parallelism = 1)
        val c = Argon2id.derive("passphrase".toCharArray(), salt, CryptoRandom.bytes(32), memoryKb = 64, iterations = 2, parallelism = 1)
        assertContentEquals(a, b)
        assertNotEquals(Encoding.hex(a), Encoding.hex(c))
        assertEquals(32, a.size)
    }

    @Test
    fun `canonical json sorts keys independent of insertion order`() {
        val first = SecurityJson.parseToJsonElement("""{"b":1,"a":{"d":2,"c":[3,{"z":1,"y":2}]}}""")
        val second = SecurityJson.parseToJsonElement("""{"a":{"c":[3,{"y":2,"z":1}],"d":2},"b":1}""")
        assertEquals(CanonicalJson.encodeText(first), CanonicalJson.encodeText(second))
        assertEquals("""{"a":{"c":[3,{"y":2,"z":1}],"d":2},"b":1}""", CanonicalJson.encodeText(first))
    }

    @Test
    fun `nonce reservation never repeats and exhausts cleanly`() {
        var state = NonceState.fresh()
        val seen = HashSet<String>()
        repeat(1_000) {
            val (nonce, next) = state.reserve()
            assertTrue(seen.add(Encoding.hex(nonce)))
            assertEquals(12, nonce.size)
            state = next
        }
        assertFailsWith<AtenaSecurityException> {
            NonceState(prefix = state.prefix, counter = 0x1_0000_0000L).reserve()
        }
    }

    @Test
    fun `recovery secret parses normalized form and redacts toString`() {
        val secret = RecoverySecret.generate()
        val encoded = secret.encoded()
        assertTrue(encoded.startsWith("ATENA-REC-"))
        assertContentEquals(secret.raw(), RecoverySecret.parse(encoded.lowercase().replace("-", " ")).raw())
        assertEquals("RecoverySecret(REDACTED)", secret.toString())
        assertFailsWith<AtenaSecurityException> { RecoverySecret.parse("ATENA-REC-1234") }
    }
}
