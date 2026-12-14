package com.openappslabs.atena.security

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class VaultTest {
    private fun payload(world: TestWorld, revocationEpoch: Long = 0L): VaultPayload =
        buildVaultPayload(world.accountId, world.authority, world.keyringA, revocationEpoch, world.clock.now())

    @Test
    fun `vault seals with client secret and rejects wrong secret account or tampering`() {
        val world = TestWorld()
        val secret = RecoverySecret.generate()
        val vault = RecoveryVault.create(payload(world), secret, now = world.clock.now())
        assertEquals("atena-recovery-vault-v1", vault.format)
        assertEquals(1L, vault.version)
        assertTrue(vault.ciphertext.isNotEmpty())

        val opened = RecoveryVault.open(
            vault, secret, expectedAccountId = world.accountId,
            expectedAuthorityId = world.authority.authorityId, now = world.clock.now()
        )
        assertEquals(world.authority.authorityId, opened.authorityId)
        assertEquals(world.contextId, opened.contexts.single().contextId)
        assertEquals(1L, opened.contexts.single().currentGeneration)

        val wrongSecret = RecoverySecret.generate()
        val errorWrong = assertFailsWith<AtenaSecurityException> {
            RecoveryVault.open(vault, wrongSecret, expectedAccountId = world.accountId)
        }
        assertEquals("vault authentication failed", errorWrong.message)
        assertSecurityFailure {
            RecoveryVault.open(vault, secret, expectedAccountId = "another-account")
        }
        assertSecurityFailure {
            val tampered = Encoding.unb64(vault.ciphertext).also { it[0] = (it[0].toInt() xor 1).toByte() }
            RecoveryVault.open(vault.copy(ciphertext = Encoding.b64(tampered)), secret, expectedAccountId = world.accountId)
        }
        assertSecurityFailure {
            RecoveryVault.open(vault.copy(version = 2L), secret, expectedAccountId = world.accountId)
        }
        assertSecurityFailure {
            RecoveryVault.open(vault.copy(vaultId = "vault_other"), secret, expectedAccountId = world.accountId)
        }
        assertSecurityFailure {
            RecoveryVault.open(vault, secret, expectedAccountId = world.accountId, expectedAuthorityId = "auth_other")
        }
    }

    @Test
    fun `optional passphrase uses argon2id and is mandatory when configured`() {
        val world = TestWorld()
        val secret = RecoverySecret.generate()
        val kdf = VaultKdfConfig(memoryKb = 64, iterations = 2, parallelism = 1)
        val vault = RecoveryVault.create(
            payload(world), secret, passphrase = "minha frase", kdfConfig = kdf, now = world.clock.now()
        )
        assertEquals(VaultKdfMode.ARGON2ID_HKDF_SHA256.name, vault.kdf.mode)
        val opened = RecoveryVault.open(
            vault, secret, passphrase = "minha frase", expectedAccountId = world.accountId, now = world.clock.now()
        )
        assertEquals(world.accountId, opened.accountId)
        assertSecurityFailure {
            RecoveryVault.open(vault, secret, passphrase = "frase errada", expectedAccountId = world.accountId)
        }
        assertSecurityFailure {
            RecoveryVault.open(vault, secret, passphrase = null, expectedAccountId = world.accountId)
        }
    }

    @Test
    fun `vault update is monotonic and old copies are rejected by checkpoints`() {
        val world = TestWorld()
        val secret = RecoverySecret.generate()
        val v1 = RecoveryVault.create(payload(world), secret, now = world.clock.now())
        world.clock.advanceDays(60)
        world.keyringA.rotate(world.contextId, verifier = world.verifierA, now = world.clock.now())
        val v2 = RecoveryVault.update(v1, payload(world), secret, now = world.clock.now())
        assertEquals(v1.vaultId, v2.vaultId)
        assertEquals(2L, v2.version)
        assertNotEquals(v1.nonce, v2.nonce)
        assertNotEquals(v1.ciphertext, v2.ciphertext)

        val state = VaultClientState()
        RecoveryVault.open(v2, secret, expectedAccountId = world.accountId, state = state, now = world.clock.now())
        assertEquals(2L, state.checkpoint(v1.vaultId)?.version)
        assertSecurityFailure {
            RecoveryVault.open(v1, secret, expectedAccountId = world.accountId, minVersion = 2L, now = world.clock.now())
        }
        assertSecurityFailure {
            RecoveryVault.open(v1, secret, expectedAccountId = world.accountId, state = state, now = world.clock.now())
        }
        // Old vault does not restore generation 2 keys.
        val opened = RecoveryVault.open(v2, secret, expectedAccountId = world.accountId, state = state, now = world.clock.now())
        assertTrue(opened.contexts.single().keys.any { it.generation == 2L })
        val oldOpened = RecoveryVault.open(v1, secret, expectedAccountId = world.accountId, now = world.clock.now())
        assertEquals(1L, oldOpened.contexts.single().currentGeneration)

        // Authority epoch rollback is rejected.
        assertSecurityFailure {
            RecoveryVault.open(
                v2.copy(authorityEpoch = 1L), secret, expectedAccountId = world.accountId,
                minAuthorityEpoch = 2L, now = world.clock.now()
            )
        }
    }

    @Test
    fun `manual recovery restores keys but revocations remain valid`() {
        val world = TestWorld()
        world.deliverCurrentKeyToB()
        // Revoke B before the vault is created: recovery must not reissue its grant.
        val revocation = world.revokeB(epoch = 1L)
        val secret = RecoverySecret.generate()
        val vault = RecoveryVault.create(
            payload(world, revocationEpoch = world.verifierA.revocationEpoch),
            secret,
            now = world.clock.now()
        )

        val newDevice = DeviceIdentity.generate("recovered-device")
        val recoveredVerifier = SecurityVerifier(world.pinned)
        recoveredVerifier.applyRevocation(revocation, world.clock.now())
        recoveredVerifier.registerCertificate(world.certA, world.clock.now())
        val recoveredRing = Keyring(newDevice, world.clock, world.authority, InMemoryKeyringPersistence())
        val coordinator = RecoveryCoordinator(recoveredVerifier, recoveredRing)
        val state = VaultClientState()
        val result = coordinator.recover(vault, secret, state = state, now = world.clock.now())
        assertEquals(world.accountId, result.payload.accountId)
        assertEquals(world.authority.authorityId, result.authority.authorityId)
        assertEquals(world.contextId, recoveredRing.contextIds().single())
        assertEquals(1L, recoveredRing.currentGeneration(world.contextId))
        assertEquals(1L, state.checkpoint(vault.vaultId)?.version)

        // Revoked grant stays rejected; vault restores key possession, not permission.
        assertSecurityFailure {
            recoveredVerifier.authorize(world.grantB, KeyCapability.READ, world.appId, world.atenaId, world.contract, world.clock.now())
        }
        assertSecurityFailure {
            recoveredVerifier.registerCertificate(
                world.authority.issueCertificate(
                    subject = world.deviceB,
                    capabilities = setOf(KeyCapability.READ),
                    policy = AuthorizationPolicy.UNIVERSAL,
                    issuedAt = world.clock.now()
                ),
                world.clock.now()
            )
        }
        // A new grant issued after the revocation must carry the new epoch.
        val freshGrant = world.authority.signGrant(
            GrantRecord(
                grantId = "grant-recovered",
                opId = "op-grant-recovered",
                accountId = world.accountId,
                appId = world.appId,
                atenaId = world.atenaId,
                contract = world.contract,
                scope = "HUB",
                granteeIdentityId = newDevice.identityId,
                granteeDeviceId = newDevice.deviceId,
                capabilities = listOf("READ", "WRITE", "HISTORY"),
                authorityEpoch = world.authority.epoch,
                revocationEpoch = recoveredVerifier.revocationEpoch,
                issuedAt = world.clock.now()
            )
        )
        assertNotNull(recoveredVerifier.registerGrant(freshGrant, world.clock.now()))
    }

    @Test
    fun `old vault copy cannot bypass newer revocations`() {
        val world = TestWorld()
        val secret = RecoverySecret.generate()
        val oldVault = RecoveryVault.create(payload(world, revocationEpoch = 0L), secret, now = world.clock.now())
        val revocation = world.revokeB(epoch = 1L)

        val verifier = SecurityVerifier(world.pinned)
        verifier.registerCertificate(world.certA, world.clock.now())
        verifier.applyRevocation(revocation, world.clock.now())
        val ring = Keyring(DeviceIdentity.generate("new-device"), world.clock, world.authority, InMemoryKeyringPersistence())
        val coordinator = RecoveryCoordinator(verifier, ring)
        assertSecurityFailure { coordinator.recover(oldVault, secret, now = world.clock.now()) }

        // A vault updated with the current revocation epoch is accepted.
        val newVault = RecoveryVault.update(
            oldVault, payload(world, revocationEpoch = verifier.revocationEpoch),
            secret, now = world.clock.now()
        )
        val accepted = coordinator.recover(newVault, secret, now = world.clock.now())
        assertEquals(world.contextId, accepted.payload.contexts.single().contextId)
    }

    @Test
    fun `vault substitution across accounts fails and failure is uniform`() {
        val world = TestWorld()
        val secret = RecoverySecret.generate()
        val vault = RecoveryVault.create(payload(world), secret, now = world.clock.now())
        val errors = (1..5).map { index ->
            assertFailsWith<AtenaSecurityException> {
                RecoveryVault.open(
                    vault.copy(accountId = "other-account-$index"), secret,
                    expectedAccountId = "other-account-$index", now = world.clock.now()
                )
            }.message
        }
        assertEquals(1, errors.toSet().size)
        assertEquals("vault authentication failed", errors.first())

        val foreignWorld = TestWorld(accountId = "acc_2")
        val foreign = RecoveryVault.create(payload(foreignWorld), secret, now = world.clock.now())
        assertSecurityFailure {
            RecoveryVault.open(foreign, secret, expectedAccountId = world.accountId)
        }
    }
}
