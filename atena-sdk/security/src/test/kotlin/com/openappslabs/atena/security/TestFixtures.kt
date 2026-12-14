package com.openappslabs.atena.security

import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MutableClock(var current: Long = 1_700_000_000_000L) : SecurityClock {
    override fun now(): Long = current

    fun advanceDays(days: Long) {
        current += days * SecurityPolicy.DAY_MS
    }

    fun advanceMillis(millis: Long) {
        current += millis
    }
}

class TestWorld(
    val clock: MutableClock = MutableClock(),
    val appId: String = "com.test.notes",
    val atenaId: String = "atena_test",
    val contract: String = "com.test.notes/notes@1",
    val accountId: String = "acc_1"
) {
    val authority: IdentityAuthority = IdentityAuthority.create(accountId, epoch = 2L)
    val deviceA: DeviceIdentity = DeviceIdentity.generate("device-a")
    val deviceB: DeviceIdentity = DeviceIdentity.generate("device-b")
    val deviceC: DeviceIdentity = DeviceIdentity.generate("device-c")
    val pinned: PinnedAuthority = authority.pinned(clock.now())
    val verifierA: SecurityVerifier = SecurityVerifier(pinned)
    val verifierB: SecurityVerifier = SecurityVerifier(pinned)
    val verifierC: SecurityVerifier = SecurityVerifier(pinned)

    val certA: DeviceCertificate
    val certB: DeviceCertificate
    val certC: DeviceCertificate

    val grantB: GrantRecord
    val grantC: GrantRecord
    val grantA: GrantRecord
    val contextId: String

    val keyringA: Keyring
    val keyringB: Keyring
    val keyringC: Keyring

    init {
        val now = clock.now()
        certA = authority.issueCertificate(
            subject = deviceA,
            capabilities = setOf(
                KeyCapability.READ, KeyCapability.WRITE, KeyCapability.HISTORY,
                KeyCapability.AUTHORIZE, KeyCapability.RECOVERY
            ),
            policy = AuthorizationPolicy.UNIVERSAL,
            issuedAt = now
        )
        verifierA.registerCertificate(certA, now)
        verifierB.registerCertificate(certA, now)
        verifierC.registerCertificate(certA, now)

        certB = authority.issueCertificate(
            subject = deviceB,
            capabilities = setOf(KeyCapability.READ, KeyCapability.WRITE, KeyCapability.HISTORY),
            policy = AuthorizationPolicy.UNIVERSAL,
            issuedAt = now,
            approver = deviceA,
            approverCertificate = certA,
            verifier = verifierA
        )
        verifierA.registerCertificate(certB, now)
        verifierB.registerCertificate(certB, now)
        verifierC.registerCertificate(certB, now)

        certC = authority.issueCertificate(
            subject = deviceC,
            capabilities = setOf(KeyCapability.READ, KeyCapability.WRITE, KeyCapability.HISTORY),
            policy = AuthorizationPolicy.UNIVERSAL,
            issuedAt = now,
            approver = deviceA,
            approverCertificate = certA,
            verifier = verifierA
        )
        verifierA.registerCertificate(certC, now)
        verifierB.registerCertificate(certC, now)
        verifierC.registerCertificate(certC, now)

        grantA = registerGrant(
            authority.signGrant(
                GrantRecord(
                    grantId = "grant-a",
                    opId = "op-grant-a",
                    accountId = accountId,
                    appId = appId,
                    atenaId = atenaId,
                    contract = contract,
                    scope = "HUB",
                    granteeIdentityId = deviceA.identityId,
                    granteeDeviceId = deviceA.deviceId,
                    capabilities = listOf("READ", "WRITE", "HISTORY", "RECOVERY"),
                    authorityEpoch = authority.epoch,
                    issuedAt = now
                )
            ),
            verifierA, verifierB, verifierC
        )
        grantB = registerGrant(
            authority.signGrant(
                GrantRecord(
                    grantId = "grant-b",
                    opId = "op-grant-b",
                    accountId = accountId,
                    appId = appId,
                    atenaId = atenaId,
                    contract = contract,
                    scope = "HUB",
                    granteeIdentityId = deviceB.identityId,
                    granteeDeviceId = deviceB.deviceId,
                    capabilities = listOf("READ", "WRITE", "HISTORY"),
                    authorityEpoch = authority.epoch,
                    issuedAt = now
                ),
                issuerDevice = deviceA
            ),
            verifierA, verifierB, verifierC
        )
        grantC = registerGrant(
            authority.signGrant(
                GrantRecord(
                    grantId = "grant-c",
                    opId = "op-grant-c",
                    accountId = accountId,
                    appId = appId,
                    atenaId = atenaId,
                    contract = contract,
                    scope = "HUB",
                    granteeIdentityId = deviceC.identityId,
                    granteeDeviceId = deviceC.deviceId,
                    capabilities = listOf("READ", "WRITE", "HISTORY"),
                    authorityEpoch = authority.epoch,
                    issuedAt = now
                ),
                issuerDevice = deviceA
            ),
            verifierA, verifierB, verifierC
        )

        contextId = ContextIds.hubContent(accountId, appId, atenaId, contract)
        keyringA = Keyring(deviceA, clock, authority, InMemoryKeyringPersistence()).also {
            it.createContext("HUB", appId, atenaId, contract, accountId = accountId, contextId = contextId, now = now)
        }
        keyringB = Keyring(deviceB, clock, authority, InMemoryKeyringPersistence())
        keyringC = Keyring(deviceC, clock, authority, InMemoryKeyringPersistence())
    }

    private fun registerGrant(grant: GrantRecord, vararg verifiers: SecurityVerifier): GrantRecord =
        grant.also { verifiers.forEach { v -> v.registerGrant(grant, clock.now()) } }

    fun deliverCurrentKeyToB() {
        val env = keyringA.sealKeyForDevice(
            contextId, certB, grantB, KeyProvenance.DIRECT_GRANT, clock.now(), verifier = verifierA
        )
        keyringB.openKeyEnvelope(contextId, env, grantB, certA, verifierB, clock.now())
    }

    fun deliverCurrentKeyToC() {
        val env = keyringA.sealKeyForDevice(
            contextId, certC, grantC, KeyProvenance.DIRECT_GRANT, clock.now(), verifier = verifierA
        )
        keyringC.openKeyEnvelope(contextId, env, grantC, certA, verifierC, clock.now())
    }

    fun header(sequence: Long = 1L, opId: String = "op-$sequence"): EnvelopeHeader = EnvelopeHeader(
        appId = appId,
        atenaId = atenaId,
        contract = contract,
        updatedAt = clock.now(),
        originDeviceId = deviceA.deviceId,
        revision = sequence,
        opId = opId,
        sequence = sequence,
        policyEpoch = SecurityPolicy.POLICY_VERSION.toLong(),
        revocationEpoch = maxOf(verifierA.revocationEpoch, keyringA.findContext(contextId)?.lastRevocationEpoch ?: 0L)
    )

    fun revokeB(epoch: Long = 1L): RevocationRecord {
        val revocation = authority.signRevocation(
            RevocationRecord(
                revocationId = "rev-$epoch",
                opId = "op-rev-$epoch",
                accountId = accountId,
                targetIdentityId = deviceB.identityId,
                targetDeviceId = deviceB.deviceId,
                grantId = grantB.grantId,
                epoch = epoch,
                reason = "lost device",
                issuedAt = clock.now()
            )
        )
        verifierA.applyRevocation(revocation, clock.now())
        verifierB.applyRevocation(revocation, clock.now())
        verifierC.applyRevocation(revocation, clock.now())
        return revocation
    }
}

fun assertSecurityFailure(block: () -> Unit) {
    val error = assertFailsWith<AtenaSecurityException> { block() }
    assertTrue(error.message?.isNotBlank() == true)
}
