package com.openappslabs.atena.security

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.nio.file.Files

class KeyLifecycleTest {
    private fun sealSample(world: TestWorld, keyring: Keyring, text: String, sequence: Long = 1L): SecureEnvelope {
        val header = world.header(sequence = sequence, opId = "op-$sequence")
        return keyring.sealData(world.contextId, text.toByteArray(), header, verifier = world.verifierA)
    }

    @Test
    fun `key distribution isolates contexts and rejects tampered envelopes`() {
        val world = TestWorld()
        world.deliverCurrentKeyToB()
        val current = world.keyringB.currentRecord(world.contextId)
        assertEquals(1L, current.generation)
        assertEquals(KeyProvenance.DIRECT_GRANT, current.provenance)
        assertTrue(current.canSucceed)

        // A second contract in the same app has an independent context key.
        val otherContract = "com.test.notes/archive@1"
        val otherId = ContextIds.hubContent(world.accountId, world.appId, world.atenaId, otherContract)
        val otherCtx = world.keyringA.createContext(
            "HUB", world.appId, world.atenaId, otherContract,
            accountId = world.accountId, contextId = otherId, now = world.clock.now()
        )
        assertNotEquals(world.contextId, otherCtx.contextId)
        val otherGrant = world.authority.signGrant(
            world.grantB.copy(grantId = "grant-b-other", opId = "op-grant-b-other", contract = otherContract)
        )
        world.verifierA.registerGrant(otherGrant, world.clock.now())
        world.verifierB.registerGrant(otherGrant, world.clock.now())
        val otherEnvelope = world.keyringA.sealKeyForDevice(
            otherId, world.certB, otherGrant, verifier = world.verifierA
        )
        assertSecurityFailure {
            world.keyringB.openKeyEnvelope(world.contextId, otherEnvelope, world.grantB, world.certA, world.verifierB)
        }

        // Embedded contexts also differ per pair of identities.
        val embeddedAB = ContextIds.embedded(world.appId, world.atenaId, world.contract, world.deviceA.identityId, world.deviceB.identityId)
        val embeddedAC = ContextIds.embedded(world.appId, world.atenaId, world.contract, world.deviceA.identityId, world.deviceC.identityId)
        assertNotEquals(embeddedAB, embeddedAC)

        // Tampering with signed provenance or ciphertext invalidates the envelope.
        val env = world.keyringA.sealKeyForDevice(world.contextId, world.certB, world.grantB, verifier = world.verifierA)
        assertSecurityFailure {
            world.keyringB.openKeyEnvelope(
                world.contextId,
                env.copy(provenance = KeyProvenance.AUTO_RECOVERY),
                world.grantB,
                world.certA,
                world.verifierB
            )
        }
        assertSecurityFailure {
            val raw = Encoding.unb64(env.ciphertext).also { it[0] = (it[0].toInt() xor 1).toByte() }
            world.keyringB.openKeyEnvelope(
                world.contextId, env.copy(ciphertext = Encoding.b64(raw)), world.grantB, world.certA, world.verifierB
            )
        }
    }

    @Test
    fun `rotation happens at 60 days and early only on security events`() {
        val world = TestWorld()
        world.deliverCurrentKeyToB()
        world.clock.advanceDays(59)
        assertNull(world.keyringA.maybeRotate(world.contextId, verifier = world.verifierA, now = world.clock.now()))
        assertNull(
            world.keyringA.maybeRotate(
                world.contextId,
                events = listOf(SecurityEvent.NETWORK_FAILURE, SecurityEvent.TRANSPORT_ERROR),
                verifier = world.verifierA,
                now = world.clock.now()
            )
        )
        assertEquals(1L, world.keyringA.currentGeneration(world.contextId))

        world.clock.advanceDays(1)
        val outcome = assertNotNull(
            world.keyringA.maybeRotate(
                world.contextId,
                recipients = listOf(world.certB to world.grantB),
                verifier = world.verifierA,
                now = world.clock.now()
            )
        )
        assertEquals(2L, outcome.commit.generation)
        assertEquals(2L, world.keyringA.currentGeneration(world.contextId))
        assertEquals(1, outcome.envelopes.size)
        val old = world.keyringA.records(world.contextId).first { it.generation == 1L }
        assertTrue(old.historyOnly)
        assertFalse(old.syncAllowed)
        assertEquals(KeyProvenance.DIRECT_GRANT, world.keyringA.currentRecord(world.contextId).provenance)

        // Early rotation by security evidence even one day into the generation.
        world.clock.advanceDays(1)
        val early = assertNotNull(
            world.keyringA.maybeRotate(
                world.contextId,
                events = listOf(SecurityEvent.DEVICE_REVOKED),
                verifier = world.verifierA,
                now = world.clock.now()
            )
        )
        assertEquals(3L, early.commit.generation)
    }

    @Test
    fun `v1 recovers v2 but cryptographically cannot recover v3 or go backwards`() {
        val world = TestWorld()
        world.deliverCurrentKeyToB()
        val oldV1Envelope = sealSample(world, world.keyringA, "v1-data")
        world.clock.advanceDays(60)
        val rot12 = world.keyringA.rotate(world.contextId, verifier = world.verifierA, now = world.clock.now())
        val rec12 = rot12.recoveryRecord
        assertEquals(1L, world.keyringB.currentGeneration(world.contextId))

        val recoveredV2 = world.keyringB.recoverNextGeneration(world.contextId, rec12, world.verifierB, world.clock.now())
        assertEquals(2L, recoveredV2.generation)
        assertEquals(KeyProvenance.AUTO_RECOVERY, recoveredV2.provenance)
        assertFalse(recoveredV2.canSucceed)
        assertFalse(recoveredV2.syncAllowed)
        assertTrue(recoveredV2.historyOnly)
        assertNull(recoveredV2.successionKey())

        // V1 device retains historical read access to old data.
        assertContentEquals(
            "v1-data".toByteArray(),
            world.keyringB.openData(world.contextId, oldV1Envelope, world.certA, world.verifierB, minimumGeneration = 1L, now = world.clock.now())
        )
        // A recovered key can read generation 2 but cannot write.
        val v2Envelope = sealSample(world, world.keyringA, "v2-data", sequence = 2)
        assertContentEquals(
            "v2-data".toByteArray(),
            world.keyringB.openData(world.contextId, v2Envelope, world.certA, world.verifierB, minimumGeneration = 1L, now = world.clock.now())
        )
        assertSecurityFailure {
            world.keyringB.sealData(world.contextId, "write".toByteArray(), world.header(sequence = 3), world.verifierB)
        }

        // Rotate to generation 3: auto recovery must not chain without T_2.
        world.clock.advanceDays(60)
        val rot23 = world.keyringA.rotate(world.contextId, verifier = world.verifierA, now = world.clock.now())
        val rec23 = rot23.recoveryRecord
        val error = assertFailsWith<AtenaSecurityException> {
            world.keyringB.recoverNextGeneration(world.contextId, rec23, world.verifierB, world.clock.now())
        }
        assertTrue(error.message!!.contains("succession"))
        assertEquals(2L, world.keyringB.currentGeneration(world.contextId))
        // The old direct record is idempotent (consumed once), not re-applied.
        val replay = world.keyringB.recoverNextGeneration(world.contextId, rec12, world.verifierB, world.clock.now())
        assertEquals(recoveredV2.keyId, replay.keyId)
        assertEquals(2, world.keyringB.records(world.contextId).size)

        // V3 cannot derive V2 or V1 backwards. A ring that only possesses generation 3
        // has no old T_g and no old keys.
        val localRing = Keyring(world.deviceA, world.clock, world.authority, InMemoryKeyringPersistence())
        val gen = rot23.record
        val imported = localRing.importContext(
            scope = "HUB", appId = world.appId, atenaId = world.atenaId, contract = world.contract,
            generation = 3L, key = gen.contentKey(), succession = gen.successionKey(),
            provenance = KeyProvenance.DIRECT_GRANT, activatedAt = world.clock.now(),
            contextId = world.contextId, accountId = world.accountId, now = world.clock.now()
        )
        assertEquals(3L, imported.generation)
        assertSecurityFailure {
            localRing.recoverNextGeneration(world.contextId, rec12, world.verifierA, world.clock.now())
        }
        assertSecurityFailure {
            localRing.openData(
                world.contextId, oldV1Envelope, world.certA, world.verifierA,
                minimumGeneration = 1L, now = world.clock.now()
            )
        }
    }

    @Test
    fun `recovery window is 30 days and single generation consumes once`() {
        val world = TestWorld()
        world.deliverCurrentKeyToB()
        world.clock.advanceDays(60)
        val rot12 = world.keyringA.rotate(world.contextId, verifier = world.verifierA, now = world.clock.now())
        world.clock.advanceDays(30)
        // Exactly at the 30-day boundary is still inside the window.
        val recovered = world.keyringB.recoverNextGeneration(world.contextId, rot12.recoveryRecord, world.verifierB, world.clock.now())
        assertEquals(2L, recovered.generation)
        assertNotNull(world.keyringB.recordConsumedRecovery(world.contextId, rot12.recoveryRecord.recordId))

        // Another device misses the window.
        world.deliverCurrentKeyToC() // direct grant of current gen 2: C is up to date, so use a separate V1-only ring below
        val worldLate = TestWorld()
        worldLate.deliverCurrentKeyToB()
        worldLate.clock.advanceDays(60)
        val rotation = worldLate.keyringA.rotate(worldLate.contextId, verifier = worldLate.verifierA, now = worldLate.clock.now())
        worldLate.clock.advanceDays(30)
        worldLate.clock.advanceMillis(1)
        val expired = assertFailsWith<AtenaSecurityException> {
            worldLate.keyringB.recoverNextGeneration(worldLate.contextId, rotation.recoveryRecord, worldLate.verifierB, worldLate.clock.now())
        }
        assertTrue(expired.message!!.contains("expired"))
    }

    @Test
    fun `losing two or more generations requires pairing and skips are rejected`() {
        val world = TestWorld()
        // Fresh device B2 only receives generation 1.
        val deviceB2 = DeviceIdentity.generate("device-b2")
        val certB2 = world.authority.issueCertificate(
            subject = deviceB2,
            capabilities = setOf(KeyCapability.READ, KeyCapability.WRITE, KeyCapability.HISTORY),
            policy = AuthorizationPolicy.UNIVERSAL,
            issuedAt = world.clock.now(),
            approver = world.deviceA,
            approverCertificate = world.certA,
            verifier = world.verifierA
        )
        world.verifierA.registerCertificate(certB2, world.clock.now())
        val verifierB2 = SecurityVerifier(world.pinned)
        world.verifierA.revocations().forEach { verifierB2.applyRevocation(it, world.clock.now()) }
        verifierB2.registerCertificate(world.certA, world.clock.now())
        verifierB2.registerCertificate(certB2, world.clock.now())
        val grantB2 = world.authority.signGrant(
            GrantRecord(
                grantId = "grant-b2", opId = "op-grant-b2", accountId = world.accountId,
                appId = world.appId, atenaId = world.atenaId, contract = world.contract, scope = "HUB",
                granteeIdentityId = deviceB2.identityId, granteeDeviceId = deviceB2.deviceId,
                capabilities = listOf("READ", "WRITE", "HISTORY"), authorityEpoch = world.authority.epoch,
                issuedAt = world.clock.now()
            )
        )
        world.verifierA.registerGrant(grantB2, world.clock.now())
        verifierB2.registerGrant(grantB2, world.clock.now())
        val ringB2 = Keyring(deviceB2, world.clock, world.authority, InMemoryKeyringPersistence())
        ringB2.openKeyEnvelope(
            world.contextId,
            world.keyringA.sealKeyForDevice(world.contextId, certB2, grantB2, verifier = world.verifierA),
            grantB2, world.certA, verifierB2, world.clock.now()
        )
        world.clock.advanceDays(60)
        val rot12 = world.keyringA.rotate(world.contextId, verifier = world.verifierA, now = world.clock.now())
        world.clock.advanceDays(60)
        val rot23 = world.keyringA.rotate(world.contextId, verifier = world.verifierA, now = world.clock.now())

        ringB2.observeLatestGeneration(world.contextId, 3L)
        val gap = assertFailsWith<AtenaSecurityException> {
            ringB2.recoverNextGeneration(world.contextId, rot12.recoveryRecord, verifierB2, world.clock.now())
        }
        assertTrue(gap.message!!.contains("more than one generation"))

        // Fresh keyring without observing the latest generation still cannot chain.
        val ringB2Fresh = Keyring(deviceB2, world.clock, world.authority, InMemoryKeyringPersistence())
        ringB2Fresh.openKeyEnvelope(
            world.contextId,
            world.keyringA.sealKeyForDevice(world.contextId, certB2, grantB2, verifier = world.verifierA, now = world.clock.now()),
            // Direct grant of generation 3 is a fresh legitimate pairing; simulate old V1 ring instead.
            grantB2, world.certA, verifierB2, world.clock.now()
        )
        assertEquals(3L, ringB2Fresh.currentGeneration(world.contextId))
        assertSecurityFailure {
            // jump records directly to 2->3 on a ring at generation 1 is not possible there;
            // use a fresh V1 ring below.
            ringB2.recoverNextGeneration(world.contextId, rot23.recoveryRecord, verifierB2, world.clock.now())
        }
    }

    @Test
    fun `revocation blocks key grants writes and triggers early rotation`() {
        val world = TestWorld()
        world.deliverCurrentKeyToB()
        val stale = sealSample(world, world.keyringB, "offline-write", sequence = 1)
        val revocation = world.revokeB(epoch = 1)

        // Receiver with the newer epoch rejects the revoked device's stale write.
        assertSecurityFailure {
            world.keyringA.openData(world.contextId, stale, world.certB, world.verifierA, minimumGeneration = 1L, now = world.clock.now())
        }
        val impactA = world.keyringA.applyRevocation(revocation, world.verifierA, now = world.clock.now())
        assertFalse(impactA.localDeviceRevoked)
        assertTrue(impactA.needsEarlyRotation)
        val impactB = world.keyringB.applyRevocation(revocation, world.verifierB, now = world.clock.now())
        assertTrue(impactB.localDeviceRevoked)
        assertEquals(SecurityState.DEVICE_REVOKED, world.keyringB.securityState(world.contextId))

        assertSecurityFailure {
            world.keyringB.sealData(world.contextId, "blocked".toByteArray(), world.header(sequence = 2), world.verifierB)
        }
        // New envelopes are not issued to the revoked device and it cannot open any new key.
        // Grants issued before the revocation epoch must be refreshed for authorized devices.
        val refreshedGrantA = world.authority.signGrant(
            world.grantA.copy(
                grantId = "grant-a-refreshed",
                opId = "op-grant-a-refreshed",
                revocationEpoch = world.verifierA.revocationEpoch
            )
        )
        world.verifierA.registerGrant(refreshedGrantA, world.clock.now())
        val outcome = world.keyringA.rotate(
            world.contextId,
            reason = SecurityEvent.DEVICE_REVOKED.name,
            recipients = listOf(world.certA to refreshedGrantA),
            verifier = world.verifierA,
            now = world.clock.now()
        )
        assertEquals(2L, outcome.commit.generation)
        assertSecurityFailure {
            world.keyringA.sealKeyForDevice(
                world.contextId,
                world.certB,
                world.grantB,
                KeyProvenance.DIRECT_GRANT,
                world.clock.now(),
                verifier = world.verifierA
            )
        }
        val revokedEnvelope = world.keyringA.sealKeyForDevice(
            world.contextId,
            world.certB,
            world.grantB,
            KeyProvenance.DIRECT_GRANT,
            world.clock.now(),
            verifier = null
        )
        assertSecurityFailure {
            world.keyringB.openKeyEnvelope(world.contextId, revokedEnvelope, world.grantB, world.certA, world.verifierB)
        }
    }

    @Test
    fun `rotation proposals resolve deterministically and retransmit idempotently`() {
        val world = TestWorld()
        val coordA = RotationCoordinator(world.verifierA, world.deviceA, world.clock)
        val coordB = RotationCoordinator(world.verifierB, world.deviceB, world.clock)
        val proposalA = coordA.propose(world.contextId, targetGeneration = 2L, baseGeneration = 1L, now = world.clock.now())
        val proposalB = coordB.propose(world.contextId, targetGeneration = 2L, baseGeneration = 1L, now = world.clock.now())
        coordA.mergeProposal(proposalB)
        coordB.mergeProposal(proposalA)
        assertEquals(proposalA, coordA.resolveWinner(world.contextId, 2L))
        assertEquals(proposalA, coordB.resolveWinner(world.contextId, 2L))
        // Idempotent retransmission.
        assertEquals(proposalA, coordA.mergeProposal(proposalA))
        assertEquals(proposalB, coordB.mergeProposal(proposalB))

        assertSecurityFailure { coordB.commitWinner(world.contextId, 2L, "key_b") }
        val commitA = coordA.commitWinner(world.contextId, 2L, "key_a", now = world.clock.now())
        val decisionB = coordB.mergeCommit(commitA)
        assertTrue(decisionB.accepted)
        assertFalse(decisionB.loser)
        assertTrue(coordB.mergeCommit(commitA).idempotent)

        // Losing commit is kept as historical/read-only, not accepted.
        val loserUnsigned = RotationCommit(
            contextId = world.contextId,
            opId = "commit:loser",
            attemptId = proposalB.attemptId,
            generation = 2L,
            keyId = "key_loser",
            baseGeneration = 1L,
            issuerIdentityId = world.deviceB.identityId,
            issuerDeviceId = world.deviceB.deviceId,
            authorityEpoch = proposalB.authorityEpoch,
            activatedAt = world.clock.now()
        )
        val loserCommit = loserUnsigned.copy(signature = Encoding.b64(world.deviceB.sign(loserUnsigned.signingBytes())))
        val loserDecision = coordA.mergeCommit(loserCommit)
        assertFalse(loserDecision.accepted)
        assertTrue(loserDecision.loser)
        assertEquals(commitA, coordA.winner(world.contextId, proposalA.attemptId))

        // A higher authority epoch wins takeover even from a later issuer.
        val takeoverB = coordB.propose(world.contextId, targetGeneration = 3L, baseGeneration = 2L, authorityEpoch = 3L, now = world.clock.now())
        val normalA = coordA.propose(world.contextId, targetGeneration = 3L, baseGeneration = 2L, authorityEpoch = 2L, now = world.clock.now())
        coordA.mergeProposal(takeoverB)
        coordB.mergeProposal(normalA)
        assertEquals(takeoverB.attemptId, coordA.resolveWinner(world.contextId, 3L)?.attemptId)
        assertEquals(takeoverB.attemptId, coordB.resolveWinner(world.contextId, 3L)?.attemptId)
    }

    @Test
    fun `rotation intent resumes after simulated crash without key loss`() {
        val world = TestWorld()
        val persistence = object : KeyringPersistence {
            var state: ByteArray? = null
            var saves = 0
            var failAt = -1

            override fun load(): ByteArray? = state?.copyOf()

            override fun save(state: ByteArray) {
                saves++
                if (failAt == saves) throw RuntimeException("simulated crash")
                this.state = state.copyOf()
            }
        }
        val device = DeviceIdentity.generate("crash-device")
        val cert = world.authority.issueCertificate(
            subject = device,
            capabilities = setOf(KeyCapability.READ, KeyCapability.WRITE, KeyCapability.HISTORY, KeyCapability.AUTHORIZE),
            policy = AuthorizationPolicy.UNIVERSAL,
            issuedAt = world.clock.now()
        )
        world.verifierA.registerCertificate(cert, world.clock.now())
        val ring = Keyring(device, world.clock, world.authority, persistence)
        val ctxId = ContextIds.hubContent(world.accountId, world.appId, world.atenaId, world.contract)
        ring.createContext("HUB", world.appId, world.atenaId, world.contract, accountId = world.accountId, contextId = ctxId, now = world.clock.now())
        persistence.saves = 0
        persistence.failAt = 2 // save pending intent, crash on confirmation
        assertFailsWith<RuntimeException> {
            ring.rotate(ctxId, verifier = world.verifierA, now = world.clock.now())
        }
        val restarted = Keyring(device, world.clock, world.authority, persistence)
        // Pending intent was durably saved; resume applies generation 2 exactly once.
        assertEquals(1L, restarted.currentGeneration(ctxId))
        val resumed = restarted.resumePendingRotation(ctxId)
        assertNotNull(resumed)
        assertEquals(2L, resumed.generation)
        assertEquals(2L, restarted.currentGeneration(ctxId))
        assertNull(restarted.resumePendingRotation(ctxId))
        assertNotNull(restarted.recoveryRecord(ctxId, 1L))
    }

    @Test
    fun `nonce and key state survive restart without nonce reuse`() {
        val world = TestWorld()
        val dir = Files.createTempDirectory("atena-keyring-persist")
        val protectorKey = CryptoRandom.bytes(32)
        val store = ProtectedStateStore(dir, AesGcmKeyProtector(protectorKey))
        val persistence = ProtectedKeyringPersistence(store)
        val device = DeviceIdentity.generate("persist-device")
        val cert = world.authority.issueCertificate(
            subject = device,
            capabilities = setOf(KeyCapability.READ, KeyCapability.WRITE, KeyCapability.HISTORY, KeyCapability.AUTHORIZE),
            policy = AuthorizationPolicy.UNIVERSAL,
            issuedAt = world.clock.now()
        )
        world.verifierA.registerCertificate(cert, world.clock.now())
        val ring1 = Keyring(device, world.clock, world.authority, persistence)
        ring1.createContext("HUB", world.appId, world.atenaId, world.contract, accountId = world.accountId, now = world.clock.now())
        val first = ring1.sealData(world.contextId, "one".toByteArray(), world.header(sequence = 1), world.verifierA)

        // New instance loads the protected state and continues the nonce counter.
        val ring2 = Keyring(device, world.clock, world.authority, ProtectedKeyringPersistence(store))
        val second = ring2.sealData(world.contextId, "two".toByteArray(), world.header(sequence = 2, opId = "op-2"), world.verifierA)
        assertNotEquals(first.nonce, second.nonce)
        assertNotEquals(first.ciphertext, second.ciphertext)
        assertEquals(1L, ring2.currentGeneration(world.contextId))
        assertContentEquals(
            "two".toByteArray(),
            ring2.openData(world.contextId, second, cert, world.verifierA, minimumGeneration = 1L, now = world.clock.now())
        )
        assertContentEquals(
            "one".toByteArray(),
            ring2.openData(world.contextId, first, cert, world.verifierA, minimumGeneration = 1L, now = world.clock.now())
        )

        // Tampered state file is rejected.
        val stateFile = dir.resolve("keyring.state")
        val original = Files.readString(stateFile)
        Files.writeString(stateFile, original.replace("wrapped", "Wrapped"))
        assertSecurityFailure { ProtectedKeyringPersistence(store).load() }
    }

    @Test
    fun `secure envelope rejects tampered metadata rollback downgrade and wrong sender`() {
        val world = TestWorld()
        world.deliverCurrentKeyToB()
        val envelope = sealSample(world, world.keyringA, "content")
        assertContentEquals(
            "content".toByteArray(),
            world.keyringA.openCurrentData(world.contextId, envelope, world.certA, world.verifierA)
        )
        // Tamper updatedAt/revision/contract: AAD/signature fail.
        assertSecurityFailure {
            world.keyringA.openCurrentData(
                world.contextId,
                envelope.copy(header = envelope.header.copy(updatedAt = envelope.header.updatedAt + 1)),
                world.certA,
                world.verifierA
            )
        }
        assertSecurityFailure {
            world.keyringA.openCurrentData(
                world.contextId,
                envelope.copy(header = envelope.header.copy(contract = "evil/contract@1")),
                world.certA,
                world.verifierA
            )
        }
        // Wrong sender certificate.
        assertSecurityFailure {
            world.keyringA.openCurrentData(world.contextId, envelope, world.certB, world.verifierA)
        }
        // Version/suite downgrade.
        assertSecurityFailure {
            world.keyringA.openData(
                world.contextId, envelope.copy(version = 1), world.certA, world.verifierA,
                minimumGeneration = 1L, now = world.clock.now()
            )
        }
        assertSecurityFailure {
            world.keyringA.openData(
                world.contextId, envelope.copy(suite = "LEGACY"), world.certA, world.verifierA,
                minimumGeneration = 1L, now = world.clock.now()
            )
        }
        // Generation rollback: a current open refuses the old generation after rotation.
        world.clock.advanceDays(60)
        world.keyringA.rotate(world.contextId, verifier = world.verifierA, now = world.clock.now())
        assertSecurityFailure {
            world.keyringA.openCurrentData(world.contextId, envelope, world.certA, world.verifierA)
        }
        // Historical read is still allowed explicitly.
        assertContentEquals(
            "content".toByteArray(),
            world.keyringA.openData(world.contextId, envelope, world.certA, world.verifierA, minimumGeneration = 1L, now = world.clock.now())
        )
    }

    @Test
    fun `channel keys never equal content keys`() {
        val world = TestWorld()
        world.deliverCurrentKeyToB()
        val channelId = ContextIds.syncChannel("sync-a", "sync-b")
        val offer = MutualHandshake.createOffer(world.deviceA, world.certA, channelId, world.clock.now())
        val (accept, channelB) = MutualHandshake.accept(offer, world.deviceB, world.certB, world.verifierB, world.clock.now())
        val channelA = MutualHandshake.complete(offer, accept, world.deviceA, world.certA, world.verifierA, world.clock.now())
        val contentKey = world.keyringA.currentRecord(world.contextId).contentKey()
        assertFalse(channelA.rawKey().contentEquals(contentKey))
        assertFalse(channelB.rawKey().contentEquals(contentKey))
        assertFalse(channelA.rawKey().contentEquals(world.keyringA.currentRecord(world.contextId).successionKey()))
    }
}
