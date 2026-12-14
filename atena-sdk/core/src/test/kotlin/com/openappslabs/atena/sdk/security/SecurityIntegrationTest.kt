/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.security

import com.openappslabs.atena.sdk.AtenaSync
import com.openappslabs.atena.sdk.AtenaSyncConfig
import com.openappslabs.atena.sdk.model.AppStreamPushRequest
import com.openappslabs.atena.sdk.store.FileStreamStore
import com.openappslabs.atena.sdk.store.PushOutcome
import com.openappslabs.atena.security.AuthorizationPolicy
import com.openappslabs.atena.security.IdentityAuthority
import com.openappslabs.atena.security.KeyCapability
import com.openappslabs.atena.security.RecoverySecret
import com.openappslabs.atena.security.SecurityEvent
import com.openappslabs.atena.security.SecurityPolicy
import com.openappslabs.atena.security.SecurityProfile
import com.openappslabs.atena.security.SecurityState
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SecurityIntegrationTest {
    private val json = Json { encodeDefaults = true; explicitNulls = true }

    private fun tempDir() = Files.createTempDirectory("atena-sec-it-")

    private fun appData(text: String): JsonObject = buildJsonObject {
        put("title", JsonPrimitive(text))
        put("count", JsonPrimitive(1))
    }

    private fun securityOptions(
        dir: java.nio.file.Path,
        clock: AtomicLong,
        pinned: com.openappslabs.atena.security.PinnedAuthority? = null
    ) = SecurityOptions(
        enabled = true,
        deviceId = "device-a",
        accountId = "account-1",
        storageDirectory = dir,
        pinnedAuthority = pinned,
        clock = { clock.get() }
    )

    @Test
    fun `publish seals stream and snapshot returns plaintext after restart`() = runBlocking {
        val dir = tempDir()
        val storeDir = tempDir()
        val clock = AtomicLong(1_000_000L)
        val config = AtenaSyncConfig(
            appId = "app.test",
            deviceId = "device-a",
            security = securityOptions(dir, clock)
        )
        val store = FileStreamStore(storeDir)
        val sync = AtenaSync(config, store, clock = { clock.get() })
        sync.publish(atenaId = "atena.1", contract = "application/json@1", data = appData("secret"),
            syncNow = false, scheduleSync = false)
        val snapshot = sync.snapshot(atenaId = "atena.1")
        assertEquals(appData("secret"), snapshot?.data)
        assertEquals("SECURE", snapshot?.securityProfile)
        assertEquals(2, snapshot?.securityVersion)
        assertEquals(SecurityState.SECURE.name, sync.security?.overallSecurityState(clock.get()))

        val raw = store.read("app.test", "atena.1")
        assertNotNull(raw)
        assertEquals("SECURE", raw.securityProfile)
        assertEquals(2, raw.securityVersion)
        val obj = raw.data!!.jsonObject
        assertEquals(SecurityPolicy.ENVELOPE_FORMAT, obj["format"]!!.jsonPrimitive.content)
        assertFalse(raw.data.toString().contains("secret"))
        assertTrue(sync.security!!.permissions("app.test", "atena.1", "application/json@1").contains(KeyCapability.WRITE))

        // Restart with the same protected storage: keys survive and decrypt existing snapshot.
        val sync2 = AtenaSync(config, FileStreamStore(storeDir), clock = { clock.get() })
        assertEquals(appData("secret"), sync2.snapshot(atenaId = "atena.1")?.data)
        sync.close()
        sync2.close()
    }

    @Test
    fun `legacy streams stay legacy until explicit migration`() = runBlocking {
        val dir = tempDir()
        val storeDir = tempDir()
        val clock = AtomicLong(5_000_000L)
        val legacy = AtenaSync(
            AtenaSyncConfig(appId = "app.test", deviceId = "device-a"),
            FileStreamStore(storeDir),
            clock = { clock.get() }
        )
        legacy.publish(atenaId = "atena.legacy", contract = "application/json@1", data = appData("old"),
            syncNow = false, scheduleSync = false)
        legacy.close()

        val store = FileStreamStore(storeDir)
        val sync = AtenaSync(
            AtenaSyncConfig(
                appId = "app.test",
                deviceId = "device-a",
                security = securityOptions(dir, clock)
            ),
            store,
            clock = { clock.get() }
        )
        assertEquals("LEGACY", sync.streamSecurityProfile(atenaId = "atena.legacy"))
        // Normal writes on existing LEGACY streams do not silently migrate them.
        sync.publish(atenaId = "atena.legacy", contract = "application/json@1", data = appData("still-legacy"),
            syncNow = false, scheduleSync = false)
        assertEquals("LEGACY", sync.streamSecurityProfile(atenaId = "atena.legacy"))
        assertEquals("LEGACY", store.read("app.test", "atena.legacy")?.securityProfile)

        assertTrue(sync.beginStreamMigration(atenaId = "atena.legacy"))
        assertEquals("MIGRATING", sync.streamSecurityProfile(atenaId = "atena.legacy"))
        assertTrue(sync.rollbackStreamMigration(atenaId = "atena.legacy"))
        assertEquals("LEGACY", sync.streamSecurityProfile(atenaId = "atena.legacy"))

        assertTrue(sync.beginStreamMigration(atenaId = "atena.legacy"))
        assertTrue(sync.completeStreamMigration(atenaId = "atena.legacy"))
        assertEquals("SECURE", sync.streamSecurityProfile(atenaId = "atena.legacy"))
        val raw = store.read("app.test", "atena.legacy")!!
        assertEquals("SECURE", raw.securityProfile)
        assertEquals("still-legacy", sync.snapshot(atenaId = "atena.legacy")?.data?.jsonObject?.get("title")?.jsonPrimitive?.content)
        // SECURE is terminal: migration rollback is refused.
        assertFalse(sync.rollbackStreamMigration(atenaId = "atena.legacy"))

        // A legacy plaintext push against SECURE is rejected by the protocol store.
        val downgrade = store.push(
            "app.test",
            "atena.legacy",
            AppStreamPushRequest(
                contract = "application/json@1",
                updatedAt = clock.incrementAndGet(),
                originDeviceId = "old-client",
                data = appData("downgrade"),
                securityProfile = "LEGACY",
                securityVersion = 0
            )
        )
        val conflict = assertIs<PushOutcome.Conflict>(downgrade)
        assertEquals("security downgrade rejected", conflict.reason)
        sync.close()
    }

    @Test
    fun `rotation is hybrid and early revocation rotates immediately`() = runBlocking {
        val dir = tempDir()
        val storeDir = tempDir()
        val clock = AtomicLong(10_000_000L)
        val sync = AtenaSync(
            AtenaSyncConfig(
                appId = "app.test",
                deviceId = "device-a",
                security = securityOptions(dir, clock)
            ),
            FileStreamStore(storeDir),
            clock = { clock.get() }
        )
        sync.publish(atenaId = "atena.rot", contract = "application/json@1", data = appData("v1"),
            syncNow = false, scheduleSync = false)
        val manager = sync.security!!
        val contextId = manager.contextIdFor("app.test", "atena.rot", "application/json@1")
        assertEquals(1L, manager.keyring.currentGeneration(contextId))

        clock.addAndGet(SecurityPolicy.ROTATION_DAYS * SecurityPolicy.DAY_MS + 1L)
        sync.publish(atenaId = "atena.rot", contract = "application/json@1", data = appData("v2"),
            syncNow = false, scheduleSync = false)
        assertEquals(2L, manager.keyring.currentGeneration(contextId))
        assertTrue(manager.permissions("app.test", "atena.rot", "application/json@1").contains(KeyCapability.HISTORY))
        assertEquals("v2", sync.snapshot(atenaId = "atena.rot")?.data?.jsonObject?.get("title")?.jsonPrimitive?.content)

        val impact = manager.revokeDevice("other-device", "LOST", clock.get())
        assertTrue(impact.needsEarlyRotation)
        assertEquals(3L, manager.keyring.currentGeneration(contextId))
        assertEquals(SecurityState.SECURE, manager.securityState("app.test", "atena.rot", "application/json@1", clock.get()))
        sync.close()
    }

    @Test
    fun `recovery vault restores keys on a new device without exposing keys`() = runBlocking {
        val dir1 = tempDir()
        val storeDir = tempDir()
        val clock = AtomicLong(20_000_000L)
        val sync = AtenaSync(
            AtenaSyncConfig(
                appId = "app.test",
                deviceId = "device-a",
                security = securityOptions(dir1, clock)
            ),
            FileStreamStore(storeDir),
            clock = { clock.get() }
        )
        sync.publish(atenaId = "atena.rec", contract = "application/json@1", data = appData("recover-me"),
            syncNow = false, scheduleSync = false)
        val manager = sync.security!!
        assertEquals("SECURE", sync.snapshot(atenaId = "atena.rec")?.securityProfile)
        val expectedPlaintext = sync.snapshot(atenaId = "atena.rec")?.data
        assertNotNull(expectedPlaintext)

        val createdAt = clock.get()
        val creation = manager.createRecoveryVault(passphrase = "correct horse battery staple", now = createdAt)
        val vault = creation.vault
        assertEquals(1L, vault.version)
        assertFalse(vault.ciphertext.contains("recover-me"))
        assertFalse(vault.toString().contains(creation.secret.encoded()))

        // Wrong secret or tampered vault fails closed.
        val tampered = vault.copy(ciphertext = vault.ciphertext.dropLast(4) + "AAAA")
        val wrongSecret = RecoverySecret.generate()
        val wrongManager = SdkSecurityManager(
            SecurityOptions(
                enabled = true,
                deviceId = "device-b",
                accountId = "account-1",
                storageDirectory = tempDir(),
                pinnedAuthority = manager.verifier.pinned,
                clock = { clock.get() }
            )
        )
        assertTrue(runCatching {
            wrongManager.recoverFromVault(vault, wrongSecret, "correct horse battery staple", now = clock.get())
        }.isFailure)
        assertTrue(runCatching {
            wrongManager.recoverFromVault(tampered, creation.secret, "correct horse battery staple", now = clock.get())
        }.isFailure)

        val recovered = wrongManager.recoverFromVault(
            vault,
            creation.secret,
            "correct horse battery staple",
            now = clock.get()
        )
        assertEquals("account-1", recovered.payload.accountId)
        assertTrue(recovered.payload.contexts.any { it.appId == "app.test" && it.atenaId == "atena.rec" })
        // New device can read newly published secure data after recovery, without key getters.
        wrongManager.registerTrustedCertificate(
            manager.certificateForTesting()!!,
            now = clock.get()
        )
        val sealedNew = wrongManager.sealSnapshot(
            appId = "app.test",
            atenaId = "atena.rec",
            contract = "application/json@1",
            data = appData("new-device"),
            updatedAt = clock.incrementAndGet(),
            revision = 10,
            now = clock.get()
        )
        assertEquals(
            appData("new-device"),
            wrongManager.openSnapshot("app.test", "atena.rec", "application/json@1", sealedNew, clock.get())
        )
        assertEquals(1L, manager.createRecoveryVault(creation.secret, "correct horse battery staple", now = clock.get()).vault.version - 1L)
        sync.close()
    }

    @Test
    fun `local pairing authorizes second device for key delivery and envelopes`() = runBlocking {
        val clock = AtomicLong(30_000_000L)
        val manager1 = SdkSecurityManager(
            SecurityOptions(
                enabled = true,
                deviceId = "device-a",
                accountId = "account-1",
                storageDirectory = tempDir(),
                clock = { clock.get() }
            )
        )
        val dummy = IdentityAuthority.create("account-1", 1L)
        val manager2 = SdkSecurityManager(
            SecurityOptions(
                enabled = true,
                deviceId = "device-b",
                accountId = "account-1",
                storageDirectory = tempDir(),
                pinnedAuthority = dummy.pinned(clock.get()),
                clock = { clock.get() }
            )
        )
        val offer = manager1.createPairingOffer("pair:1", clock.get())
        val requestState = manager2.createPairingRequest(offer, clock.get())
        val approval = manager1.approveLocalPairing(
            offer = offer,
            request = requestState.request,
            confirmedSas = requestState.sas,
            capabilities = setOf(KeyCapability.READ, KeyCapability.WRITE, KeyCapability.HISTORY),
            grantTemplates = listOf(manager1.defaultGrantTemplate("SYNC").copy(appId = "app.test", atenaId = "atena.pair", contract = "application/json@1")),
            now = clock.get(),
            policy = AuthorizationPolicy.UNIVERSAL
        )
        val result = manager2.acceptLocalPairing(offer, requestState, approval.response, clock.get())
        assertEquals(manager1.authorityId, result.pinnedAuthority.authorityId)
        assertTrue(result.grants.any { it.appId == "app.test" })

        // Manager 1 creates context and sends sealed key envelope to manager 2.
        manager1.sealSnapshot(
            appId = "app.test",
            atenaId = "atena.pair",
            contract = "application/json@1",
            data = appData("from-a"),
            updatedAt = clock.get(),
            revision = 1,
            now = clock.get()
        )
        val contextId = manager1.contextIdFor("app.test", "atena.pair", "application/json@1")
        val recipientCert = result.certificate
        val grant = result.grants.first { it.appId == "app.test" }
        val envelope = manager1.keyring.sealKeyForDevice(contextId, recipientCert, grant, now = clock.get(), verifier = manager1.verifier)
        val record = manager2.receiveKeyEnvelope(
            "app.test", "atena.pair", "application/json@1", envelope,
            manager1.certificateForTesting()!!, clock.get()
        )
        assertEquals(1L, record.generation)
        assertTrue(manager2.permissions("app.test", "atena.pair", "application/json@1").contains(KeyCapability.READ))
        // Device B cannot write with a key received as DIRECT_GRANT? direct grants can write current per provenance.
        val sealedB = manager2.sealSnapshot(
            appId = "app.test",
            atenaId = "atena.pair",
            contract = "application/json@1",
            data = appData("from-b"),
            updatedAt = clock.incrementAndGet(),
            revision = 2,
            now = clock.get()
        )
        manager1.registerTrustedCertificate(recipientCert, result.grants, clock.get())
        assertEquals(
            appData("from-b"),
            manager1.openSnapshot("app.test", "atena.pair", "application/json@1", sealedB, clock.get())
        )
    }
}