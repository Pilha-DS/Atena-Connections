package com.openappslabs.atena.security

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class IdentityAuthorizationTest {
    @Test
    fun `certificates verify against pinned root and reject tampering and expiry`() {
        val world = TestWorld()
        val now = world.clock.now()
        val verified = world.verifierA.verifyCertificate(world.certA, now)
        assertEquals(world.deviceA.identityId, verified.identityId)
        assertTrue(verified.hasCapability(KeyCapability.AUTHORIZE))

        val tampered = world.certB.copy(deviceId = "other")
        assertSecurityFailure { world.verifierA.verifyCertificate(tampered, now) }

        val expired = world.authority.issueCertificate(
            subject = DeviceIdentity.generate("device-old"),
            capabilities = setOf(KeyCapability.READ),
            policy = AuthorizationPolicy.UNIVERSAL,
            issuedAt = now - 10_000,
            expiresAt = now - 1
        )
        assertSecurityFailure { world.verifierA.verifyCertificate(expired, now) }

        val otherAuthority = IdentityAuthority.create("acc_1")
        val foreign = otherAuthority.issueCertificate(
            subject = world.deviceB,
            capabilities = setOf(KeyCapability.READ),
            policy = AuthorizationPolicy.UNIVERSAL,
            issuedAt = now
        )
        assertSecurityFailure { world.verifierA.verifyCertificate(foreign, now) }
    }

    @Test
    fun `delegated approval requires an active AUTHORIZE certificate`() {
        val world = TestWorld()
        val now = world.clock.now()
        val newcomer = DeviceIdentity.generate("newcomer")
        // deviceB has no AUTHORIZE capability
        assertSecurityFailure {
            world.authority.issueCertificate(
                subject = newcomer,
                capabilities = setOf(KeyCapability.READ),
                policy = AuthorizationPolicy.UNIVERSAL,
                issuedAt = now,
                approver = world.deviceB,
                approverCertificate = world.certB,
                verifier = world.verifierA
            )
        }
        val approved = world.authority.issueCertificate(
            subject = newcomer,
            capabilities = setOf(KeyCapability.READ),
            policy = AuthorizationPolicy.UNIVERSAL,
            issuedAt = now,
            approver = world.deviceA,
            approverCertificate = world.certA,
            verifier = world.verifierA
        )
        world.verifierA.registerCertificate(approved, now)
        world.verifierB.registerCertificate(approved, now)
        assertTrue(world.verifierB.verifyCertificate(approved, now).hasCapability(KeyCapability.READ))
    }

    @Test
    fun `grants enforce scope capability expiry and revocation epoch`() {
        val world = TestWorld()
        val now = world.clock.now()
        assertTrue(world.verifierA.authorize(world.grantB, KeyCapability.READ, world.appId, world.atenaId, world.contract, now).grantId == "grant-b")
        assertSecurityFailure {
            world.verifierA.authorize(world.grantB, KeyCapability.WRITE, "other.app", world.atenaId, world.contract, now)
        }
        assertSecurityFailure {
            world.verifierA.authorize(world.grantB, KeyCapability.AUTHORIZE, world.appId, world.atenaId, world.contract, now)
        }

        val expired = world.authority.signGrant(
            GrantRecord(
                grantId = "grant-exp",
                opId = "op-exp",
                accountId = world.accountId,
                granteeIdentityId = world.deviceB.identityId,
                granteeDeviceId = world.deviceB.deviceId,
                capabilities = listOf("READ"),
                authorityEpoch = world.authority.epoch,
                issuedAt = now - 10,
                expiresAt = now - 1
            )
        )
        assertSecurityFailure { world.verifierA.verifyGrant(expired, now) }

        val stale = world.authority.signGrant(
            GrantRecord(
                grantId = "grant-stale",
                opId = "op-stale",
                accountId = world.accountId,
                granteeIdentityId = world.deviceC.identityId,
                granteeDeviceId = world.deviceC.deviceId,
                capabilities = listOf("READ"),
                authorityEpoch = world.authority.epoch,
                revocationEpoch = 0,
                issuedAt = now
            )
        )
        world.verifierA.applyRevocation(world.revokeB(epoch = 1), now)
        assertSecurityFailure { world.verifierA.registerGrant(stale, now) }
        assertFalse(world.verifierA.isRevoked(world.deviceC.identityId))
    }

    @Test
    fun `revocations are monotonic and revoked devices cannot act`() {
        val world = TestWorld()
        val now = world.clock.now()
        val revocation = world.revokeB(epoch = 1)
        assertEquals(1L, world.verifierA.revocationEpoch)
        assertTrue(world.verifierA.isRevoked(world.deviceB.identityId, world.deviceB.deviceId))
        assertSecurityFailure {
            world.verifierA.authorize(world.grantB, KeyCapability.READ, world.appId, world.atenaId, world.contract, now)
        }
        // Duplicate retransmission is idempotent.
        assertEquals(revocation, world.verifierA.applyRevocation(revocation, now))

        // Lower epoch is rejected.
        val lower = world.authority.signRevocation(
            RevocationRecord(
                revocationId = "rev-lower",
                opId = "op-rev-lower",
                accountId = world.accountId,
                targetIdentityId = world.deviceC.identityId,
                targetDeviceId = world.deviceC.deviceId,
                epoch = 0,
                reason = "rollback",
                issuedAt = now
            )
        )
        assertSecurityFailure { world.verifierA.applyRevocation(lower, now) }

        // A revoked device cannot self-authorize or issue a grant.
        val resurrected = world.authority.issueCertificate(
            subject = world.deviceB,
            capabilities = setOf(KeyCapability.READ, KeyCapability.AUTHORIZE),
            policy = AuthorizationPolicy.UNIVERSAL,
            issuedAt = now
        )
        assertSecurityFailure { world.verifierA.registerCertificate(resurrected, now) }
        val selfGrant = world.authority.signGrant(
            GrantRecord(
                grantId = "grant-self",
                opId = "op-self",
                accountId = world.accountId,
                granteeIdentityId = world.deviceB.identityId,
                granteeDeviceId = world.deviceB.deviceId,
                capabilities = listOf("READ", "WRITE"),
                authorityEpoch = world.authority.epoch,
                issuedAt = now
            ),
            issuerDevice = world.deviceB
        )
        assertSecurityFailure { world.verifierA.verifyGrant(selfGrant, now) }
    }

    @Test
    fun `effective authorization policy is always the most restrictive`() {
        assertEquals(
            AuthorizationPolicy.INDIVIDUAL,
            AuthorizationPolicy.effective(AuthorizationPolicy.UNIVERSAL, AuthorizationPolicy.INDIVIDUAL, null)
        )
        assertEquals(
            AuthorizationPolicy.INDIVIDUAL,
            AuthorizationPolicy.effective(AuthorizationPolicy.INDIVIDUAL, AuthorizationPolicy.UNIVERSAL, null)
        )
        assertEquals(
            AuthorizationPolicy.INDIVIDUAL,
            AuthorizationPolicy.effective(AuthorizationPolicy.UNIVERSAL, null, AuthorizationPolicy.INDIVIDUAL)
        )
        assertEquals(
            AuthorizationPolicy.INDIVIDUAL,
            AuthorizationPolicy.effective(AuthorizationPolicy.USER_CHOICE, null, AuthorizationPolicy.UNIVERSAL)
        )
        assertEquals(
            AuthorizationPolicy.USER_CHOICE,
            AuthorizationPolicy.effective(AuthorizationPolicy.UNIVERSAL, AuthorizationPolicy.USER_CHOICE, AuthorizationPolicy.UNIVERSAL)
        )
        val verifier = SecurityVerifier(IdentityAuthority.create("a").pinned(0))
        assertEquals(
            AuthorizationPolicy.INDIVIDUAL,
            verifier.effectivePolicy(
                AuthorizationPolicy.UNIVERSAL,
                AuthorizationPolicy.INDIVIDUAL,
                AuthorizationPolicy.UNIVERSAL,
                AuthorizationPolicy.UNIVERSAL
            )
        )
        val world = TestWorld()
        assertNotNull(world.verifierA.certificate(world.deviceA.identityId))
    }
}
