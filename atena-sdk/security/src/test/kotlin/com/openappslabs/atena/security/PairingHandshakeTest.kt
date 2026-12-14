package com.openappslabs.atena.security

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PairingHandshakeTest {
    @Test
    fun `mutual handshake authenticates both sides and derives an isolated channel key`() {
        val world = TestWorld()
        val contextId = ContextIds.syncChannel("sync-a", "sync-b")
        val offer = MutualHandshake.createOffer(world.deviceA, world.certA, contextId, world.clock.now())
        val (accept, channelB) = MutualHandshake.accept(
            offer, world.deviceB, world.certB, world.verifierB, world.clock.now()
        )
        val channelA = MutualHandshake.complete(
            offer, accept, world.deviceA, world.certA, world.verifierA, world.clock.now()
        )
        assertContentEquals(channelA.rawKey(), channelB.rawKey())
        assertEquals(channelA.sas, channelB.sas)
        assertEquals(7, channelA.sas.length)
        assertEquals(world.deviceB.identityId, channelA.peerIdentityId)
        assertEquals(world.deviceA.identityId, channelB.peerIdentityId)

        val nonce = CryptoRandom.bytes(12)
        val sealed = channelA.seal("frame".toByteArray(), nonce, "aad".toByteArray())
        assertContentEquals("frame".toByteArray(), channelB.open(sealed, nonce, "aad".toByteArray()))

        // Fresh handshake uses a fresh export/key and SAS.
        val offer2 = MutualHandshake.createOffer(world.deviceA, world.certA, contextId, world.clock.now())
        val (accept2, channelB2) = MutualHandshake.accept(offer2, world.deviceB, world.certB, world.verifierB, world.clock.now())
        val channelA2 = MutualHandshake.complete(offer2, accept2, world.deviceA, world.certA, world.verifierA, world.clock.now())
        assertFalse(channelA.rawKey().contentEquals(channelA2.rawKey()))
        assertContentEquals(channelA2.rawKey(), channelB2.rawKey())
    }

    @Test
    fun `handshake rejects tampering wrong version revoked peer and invalid transcript`() {
        val world = TestWorld()
        val contextId = ContextIds.syncChannel("sync-a", "sync-b")
        val offer = MutualHandshake.createOffer(world.deviceA, world.certA, contextId, world.clock.now())
        assertSecurityFailure {
            MutualHandshake.accept(offer.copy(nonce = Encoding.b64(CryptoRandom.bytes(16))), world.deviceB, world.certB, world.verifierB, world.clock.now())
        }
        assertSecurityFailure {
            MutualHandshake.accept(offer.copy(version = 1), world.deviceB, world.certB, world.verifierB, world.clock.now())
        }
        val (accept, _) = MutualHandshake.accept(offer, world.deviceB, world.certB, world.verifierB, world.clock.now())
        assertSecurityFailure {
            MutualHandshake.complete(offer, accept.copy(contextId = "other-ctx"), world.deviceA, world.certA, world.verifierA, world.clock.now())
        }
        assertSecurityFailure {
            val otherOffer = MutualHandshake.createOffer(world.deviceA, world.certA, "another-ctx", world.clock.now())
            MutualHandshake.complete(otherOffer, accept, world.deviceA, world.certA, world.verifierA, world.clock.now())
        }
        assertSecurityFailure {
            MutualHandshake.complete(offer, accept.copy(encapsulation = Encoding.b64(CryptoRandom.bytes(32))), world.deviceA, world.certA, world.verifierA, world.clock.now())
        }

        val revocation = world.revokeB(epoch = 1L)
        world.keyringB.applyRevocation(revocation, world.verifierB, now = world.clock.now())
        assertSecurityFailure {
            MutualHandshake.accept(offer, world.deviceB, world.certB, world.verifierB, world.clock.now())
        }
    }

    @Test
    fun `local pairing without hub issues certificate and app-scoped grants after sas`() {
        val world = TestWorld()
        val newcomer = DeviceIdentity.generate("new-phone")
        val pairingContext = ContextIds.embedded(world.appId, world.atenaId, world.contract, world.deviceA.identityId, newcomer.identityId)
        val offer = LocalPairing.createOffer(world.deviceA, pairingContext, world.clock.now())
        val qr = LocalPairing.encodeQr(offer)
        val scanned = LocalPairing.parseQr(qr)
        assertEquals(offer, scanned)
        LocalPairing.validateOffer(scanned, world.clock.now())

        val requestState = LocalPairing.createRequest(scanned, newcomer, world.clock.now())
        val template = GrantRecord(
            grantId = "grant-pair-new",
            opId = "op-grant-pair-new",
            accountId = world.accountId,
            appId = world.appId,
            atenaId = world.atenaId,
            contract = world.contract,
            scope = "EMBEDDED",
            capabilities = listOf("READ", "WRITE", "HISTORY"),
            authorityEpoch = world.authority.epoch,
            revocationEpoch = 0L
        )

        // Wrong SAS is rejected before a certificate is issued.
        assertSecurityFailure {
            LocalPairing.approve(
                offer, requestState.request, world.authority, world.deviceA, world.certA, world.verifierA,
                confirmedSas = "000 000", capabilities = setOf(KeyCapability.READ, KeyCapability.WRITE),
                policy = AuthorizationPolicy.UNIVERSAL, grantTemplates = listOf(template), now = world.clock.now()
            )
        }

        val approval = LocalPairing.approve(
            offer, requestState.request, world.authority, world.deviceA, world.certA, world.verifierA,
            confirmedSas = requestState.sas, capabilities = setOf(KeyCapability.READ, KeyCapability.WRITE),
            policy = AuthorizationPolicy.UNIVERSAL, grantTemplates = listOf(template), now = world.clock.now()
        )
        assertEquals(requestState.sas, approval.sas)
        val result = LocalPairing.complete(
            scanned, requestState, approval.response, newcomer, world.clock.now()
        )
        assertEquals(requestState.sas, result.sas)
        assertEquals(newcomer.identityId, result.certificate.identityId)
        assertEquals(world.authority.authorityId, result.pinnedAuthority.authorityId)
        assertEquals(1, result.grants.size)
        assertTrue(result.verifier.authorize(
            result.grants.single(), KeyCapability.WRITE, world.appId, world.atenaId, world.contract, world.clock.now()
        ).grantId == "grant-pair-new")
        assertEquals(world.certA.signPublicKey, result.verifier.certificate(world.deviceA.identityId)?.signPublicKey)

        // Pairing without an app grant does not grant access to all apps.
        val world2 = TestWorld()
        val newcomer2 = DeviceIdentity.generate("new-tablet")
        val offer2 = LocalPairing.createOffer(world2.deviceA, pairingContext, world2.clock.now())
        val request2 = LocalPairing.createRequest(offer2, newcomer2, world2.clock.now())
        val approval2 = LocalPairing.approve(
            offer2, request2.request, world2.authority, world2.deviceA, world2.certA, world2.verifierA,
            confirmedSas = request2.sas, capabilities = setOf(KeyCapability.READ),
            policy = AuthorizationPolicy.UNIVERSAL, grantTemplates = emptyList(), now = world2.clock.now()
        )
        val result2 = LocalPairing.complete(offer2, request2, approval2.response, newcomer2, world2.clock.now())
        assertTrue(result2.grants.isEmpty())
    }

    @Test
    fun `local pairing rejects tampered qr wrong sas and tampered bundle`() {
        val world = TestWorld()
        val newcomer = DeviceIdentity.generate("new-phone")
        val pairingContext = ContextIds.embedded(world.appId, world.atenaId, world.contract, world.deviceA.identityId, newcomer.identityId)
        val offer = LocalPairing.createOffer(world.deviceA, pairingContext, world.clock.now())
        val qr = LocalPairing.encodeQr(offer)
        assertSecurityFailure { LocalPairing.parseQr("not-a-qr") }
        assertSecurityFailure { LocalPairing.validateOffer(offer.copy(oobSecret = Encoding.b64(CryptoRandom.bytes(32))), world.clock.now()) }
        world.clock.advanceMillis(6 * 60 * 1000)
        assertSecurityFailure { LocalPairing.validateOffer(offer, world.clock.now()) }

        val world2 = TestWorld()
        val freshOffer = LocalPairing.createOffer(world2.deviceA, pairingContext, world2.clock.now())
        val requestState = LocalPairing.createRequest(freshOffer, newcomer, world2.clock.now())
        val approval = LocalPairing.approve(
            freshOffer, requestState.request, world2.authority, world2.deviceA, world2.certA, world2.verifierA,
            confirmedSas = requestState.sas, capabilities = setOf(KeyCapability.READ),
            policy = AuthorizationPolicy.UNIVERSAL, grantTemplates = emptyList(), now = world2.clock.now()
        )
        // Request from another offer cannot be approved with this offer.
        val otherOffer = LocalPairing.createOffer(world2.deviceA, pairingContext, world2.clock.now())
        val otherRequest = LocalPairing.createRequest(otherOffer, newcomer, world2.clock.now())
        assertSecurityFailure {
            LocalPairing.approve(
                freshOffer, otherRequest.request, world2.authority, world2.deviceA, world2.certA, world2.verifierA,
                confirmedSas = otherRequest.sas, capabilities = setOf(KeyCapability.READ),
                policy = AuthorizationPolicy.UNIVERSAL, grantTemplates = emptyList(), now = world2.clock.now()
            )
        }
        // Tampered response bundle ciphertext fails authentication.
        val raw = Encoding.unb64(approval.response.ciphertext).also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertSecurityFailure {
            LocalPairing.complete(
                freshOffer, requestState, approval.response.copy(ciphertext = Encoding.b64(raw)), newcomer, world2.clock.now()
            )
        }
        // Tampered response metadata signature fails.
        assertSecurityFailure {
            LocalPairing.complete(
                freshOffer, requestState, approval.response.copy(contextId = "other"), newcomer, world2.clock.now()
            )
        }
        assertNotNull(LocalPairing.parseQr(qr))
    }
}
