/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk

import com.openappslabs.atena.sdk.engine.EmbeddedBinding
import com.openappslabs.atena.sdk.engine.SelectionPolicy
import com.openappslabs.atena.sdk.engine.SyncMode
import com.openappslabs.atena.sdk.network.NetworkPolicy
import com.openappslabs.atena.sdk.queue.DeliveryJournal
import com.openappslabs.atena.sdk.selection.NetworkFacts
import com.openappslabs.atena.sdk.selection.NetworkFactsProvider
import com.openappslabs.atena.sdk.state.OperationalState
import com.openappslabs.atena.sdk.state.RuntimeConfig
import com.openappslabs.atena.sdk.store.FileBlobStore
import com.openappslabs.atena.sdk.store.FileStreamStore
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AtenaSyncFacadeTest {

    private val wifi = NetworkFacts(interfaceName = "wlan0", wifi = true)
    private val cellular = NetworkFacts(interfaceName = "rmnet0", cellular = true, metered = true)

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun tempDir(prefix: String): Path = Files.createTempDirectory(prefix)

    private fun store(dir: Path = tempDir("atena-store")): FileStreamStore =
        FileStreamStore(dir)

    private fun fastRuntime() = RuntimeConfig(
        requestDebounceMs = 5,
        idleReturnMs = 10,
        reconcileIntervalMs = 0,
        backoffBaseMs = 60_000,
        backoffCapMs = 60_000
    )

    @Test
    fun autoPrefersSyncServiceAndSuppressesHubRedundancy() = runBlocking {
        TestSyncServer().start().use { server ->
            val tmp = tempDir("facade-auto")
            val journal = DeliveryJournal(tmp.resolve("journal.json"))
            val sync = AtenaSync(
                config = AtenaSyncConfig(
                    appId = "com.openappslabs.jotter",
                    deviceId = "dev-a",
                    enabledModes = setOf(SyncMode.SERVICE, SyncMode.HUB),
                    serviceBaseUrl = server.baseUrl,
                    serviceToken = server.token,
                    hubBaseUrl = server.baseUrl,
                    hubToken = server.token,
                    runtime = fastRuntime()
                ),
                baseStore = store(tmp.resolve("store")),
                networkFacts = NetworkFactsProvider { wifi },
                journal = journal
            )
            try {
                sync.start()
                val outcome = sync.publish(
                    atenaId = "notes",
                    contract = "application/json@1",
                    data = buildJsonObject { put("text", "hello") },
                    scheduleSync = false
                )
                assertTrue(outcome is com.openappslabs.atena.sdk.store.PushOutcome.Applied)
                val round = sync.syncNow()
                assertTrue(round.executed)
                assertEquals(true, round.methods[SyncMode.SERVICE])
                assertNull(round.methods[SyncMode.HUB])
                assertEquals(listOf(SyncMode.SERVICE), round.plan?.effectiveModes)
                assertEquals("service_preferred", round.plan?.reason)
                assertTrue(server.daemonRequests.get() > 0)
                assertEquals(0, server.hubRequests.get())
                assertNotNull(server.store.read("com.openappslabs.jotter", "notes"))
                assertEquals(0, sync.pendingChanges)
                assertEquals(OperationalState.STANDBY, sync.state.value)
            } finally {
                sync.close()
            }
        }
    }

    @Test
    fun autoFallsBackToHubWhenSyncServiceIsUnreachable() = runBlocking {
        TestSyncServer().start().use { server ->
            val deadPort = freePort()
            val tmp = tempDir("facade-fallback")
            val sync = AtenaSync(
                config = AtenaSyncConfig(
                    appId = "com.openappslabs.jotter",
                    deviceId = "dev-a",
                    enabledModes = setOf(SyncMode.SERVICE, SyncMode.HUB),
                    serviceBaseUrl = "http://127.0.0.1:$deadPort",
                    serviceToken = server.token,
                    hubBaseUrl = server.baseUrl,
                    hubToken = server.token,
                    runtime = fastRuntime()
                ),
                baseStore = store(tmp),
                networkFacts = NetworkFactsProvider { wifi }
            )
            try {
                sync.start()
                sync.publish(
                    atenaId = "notes",
                    contract = "application/json@1",
                    data = buildJsonObject { put("text", "fallback") },
                    scheduleSync = false
                )
                val round = sync.syncNow()
                assertTrue(round.executed)
                assertEquals(true, round.methods[SyncMode.HUB])
                assertNull(round.methods[SyncMode.SERVICE])
                assertTrue(server.hubRequests.get() > 0)
                assertNotNull(server.store.read("com.openappslabs.jotter", "notes"))
            } finally {
                sync.close()
            }
        }
    }

    @Test
    fun hubDirectPublishesAndApplyingRemoteSnapshotCallsCallback() = runBlocking {
        TestSyncServer().start().use { server ->
            val tmp = tempDir("facade-hub")
            val a = AtenaSync(
                config = AtenaSyncConfig(
                    appId = "com.openappslabs.jotter",
                    deviceId = "dev-a",
                    enabledModes = setOf(SyncMode.HUB),
                    hubBaseUrl = server.baseUrl,
                    hubToken = server.token,
                    runtime = fastRuntime()
                ),
                baseStore = store(tmp.resolve("a")),
                networkFacts = NetworkFactsProvider { wifi }
            )
            val appliedSnapshots = mutableListOf<String>()
            val b = AtenaSync(
                config = AtenaSyncConfig(
                    appId = "com.openappslabs.jotter",
                    deviceId = "dev-b",
                    enabledModes = setOf(SyncMode.HUB),
                    hubBaseUrl = server.baseUrl,
                    hubToken = server.token,
                    runtime = fastRuntime()
                ),
                baseStore = store(tmp.resolve("b")),
                networkFacts = NetworkFactsProvider { wifi }
            )
            b.registerStream(atenaId = "notes") { snapshot ->
                appliedSnapshots += snapshot.data.toString()
            }
            try {
                a.start()
                b.start()
                a.publish(
                    atenaId = "notes",
                    contract = "application/json@1",
                    data = buildJsonObject { put("text", "from-a") },
                    scheduleSync = false
                )
                a.syncNow()
                val bRound = b.syncNow()
                assertTrue(bRound.executed)
                assertEquals(true, bRound.methods[SyncMode.HUB])
                assertTrue(bRound.applied >= 1)
                assertTrue(appliedSnapshots.any { "from-a" in it })
                assertEquals("from-a", b.snapshot(atenaId = "notes")?.data?.toString()?.let {
                    if ("from-a" in it) "from-a" else it
                })

                // A deletion propagates as a tombstone, not a silent absence.
                a.remove(atenaId = "notes", scheduleSync = false)
                a.syncNow()
                b.syncNow()
                assertTrue(b.snapshot(atenaId = "notes")?.deleted == true)
            } finally {
                a.close()
                b.close()
            }
        }
    }

    @Test
    fun manualPolicyRespectsConfiguredOrder() = runBlocking {
        TestSyncServer().start().use { server ->
            val tmp = tempDir("facade-manual")
            val sync = AtenaSync(
                config = AtenaSyncConfig(
                    appId = "com.openappslabs.agenda",
                    deviceId = "dev-a",
                    selectionPolicy = SelectionPolicy.MANUAL,
                    enabledModes = setOf(SyncMode.SERVICE, SyncMode.HUB),
                    manualOrder = listOf(SyncMode.HUB, SyncMode.SERVICE),
                    serviceBaseUrl = server.baseUrl,
                    serviceToken = server.token,
                    hubBaseUrl = server.baseUrl,
                    hubToken = server.token,
                    runtime = fastRuntime()
                ),
                baseStore = store(tmp),
                networkFacts = NetworkFactsProvider { wifi }
            )
            try {
                sync.start()
                sync.publish(
                    atenaId = "events",
                    contract = "application/json@1",
                    data = buildJsonObject { put("title", "standup") },
                    scheduleSync = false
                )
                val round = sync.syncNow()
                assertEquals(SyncMode.HUB, round.plan?.selected)
                assertEquals(SyncMode.HUB, round.plan?.effectiveModes?.firstOrNull())
                assertTrue(round.plan?.reason?.startsWith("manual_order:") == true)
                assertNotNull(server.store.read("com.openappslabs.agenda", "events"))
            } finally {
                sync.close()
            }
        }
    }

    @Test
    fun cellularNetworkBlocksRemoteHubAndKeepsPendingChangeWaiting() = runBlocking {
        val tmp = tempDir("facade-cellular")
        val journal = DeliveryJournal(tmp.resolve("journal.json"))
        val sync = AtenaSync(
            config = AtenaSyncConfig(
                appId = "com.openappslabs.jotter",
                deviceId = "dev-a",
                enabledModes = setOf(SyncMode.HUB),
                hubBaseUrl = "http://203.0.113.10:443",
                hubToken = "remote-token",
                networkPolicy = NetworkPolicy.WIFI_ONLY,
                runtime = fastRuntime()
            ),
            baseStore = store(tmp.resolve("store")),
            networkFacts = NetworkFactsProvider { cellular },
            journal = journal
        )
        try {
            sync.start()
            sync.publish(
                atenaId = "notes",
                contract = "application/json@1",
                data = buildJsonObject { put("text", "offline") },
                scheduleSync = false
            )
            val round = sync.syncNow()
            assertFalse(round.executed)
            assertEquals("mobile_data_disabled", round.waitingReason)
            assertEquals(1, sync.pendingChanges)
            assertEquals(OperationalState.WAITING, sync.state.value)
            assertEquals("mobile_data_disabled", sync.status.value.lastError)
        } finally {
            sync.close()
        }
    }

    @Test
    fun localSyncServiceOnLoopbackWorksWhileMobileDataIsBlocked() = runBlocking {
        TestSyncServer().start().use { server ->
            val tmp = tempDir("facade-local-service")
            val journal = DeliveryJournal(tmp.resolve("journal.json"))
            val sync = AtenaSync(
                config = AtenaSyncConfig(
                    appId = "com.openappslabs.jotter",
                    deviceId = "dev-a",
                    enabledModes = setOf(SyncMode.SERVICE, SyncMode.HUB),
                    serviceBaseUrl = server.baseUrl,
                    serviceToken = server.token,
                    hubBaseUrl = "http://203.0.113.10:443",
                    hubToken = "remote-token",
                    networkPolicy = NetworkPolicy.WIFI_ONLY,
                    runtime = fastRuntime()
                ),
                baseStore = store(tmp.resolve("store")),
                networkFacts = NetworkFactsProvider { cellular },
                journal = journal
            )
            try {
                sync.start()
                sync.publish(
                    atenaId = "notes",
                    contract = "application/json@1",
                    data = buildJsonObject { put("text", "local-sync") },
                    scheduleSync = false
                )
                val round = sync.syncNow()
                assertTrue(round.executed)
                assertEquals(listOf(SyncMode.SERVICE), round.plan?.effectiveModes)
                assertEquals(true, round.methods[SyncMode.SERVICE])
                assertNull(round.waitingReason)
                assertTrue(server.daemonRequests.get() > 0)
                assertNotNull(server.store.read("com.openappslabs.jotter", "notes"))
                assertEquals(0, sync.pendingChanges)
                assertEquals(OperationalState.STANDBY, sync.state.value)
            } finally {
                sync.close()
            }
        }
    }

    @Test
    fun durableJournalSurvivesRestartAndClearsOnlyAfterDelivery() = runBlocking {
        TestSyncServer().start().use { server ->
            val tmp = tempDir("facade-journal")
            val journalPath = tmp.resolve("journal.json")
            val storeDir = tmp.resolve("store")
            val first = AtenaSync(
                config = AtenaSyncConfig(
                    appId = "com.openappslabs.jotter",
                    deviceId = "dev-a",
                    enabledModes = setOf(SyncMode.HUB),
                    // Remote endpoint: blocked under cellular-only policy so
                    // the durable record stays pending.
                    hubBaseUrl = "http://203.0.113.10:443",
                    hubToken = server.token,
                    networkPolicy = NetworkPolicy.WIFI_ONLY,
                    runtime = fastRuntime()
                ),
                baseStore = store(storeDir),
                networkFacts = NetworkFactsProvider { cellular },
                journal = DeliveryJournal(journalPath)
            )
            try {
                first.start()
                first.publish(
                    atenaId = "notes",
                    contract = "application/json@1",
                    data = buildJsonObject { put("text", "durable") },
                    scheduleSync = false
                )
                first.syncNow()
                assertEquals(1, first.pendingChanges)
            } finally {
                first.close()
            }

            // Restart: same replica and same durable journal on disk.
            val second = AtenaSync(
                config = AtenaSyncConfig(
                    appId = "com.openappslabs.jotter",
                    deviceId = "dev-a",
                    enabledModes = setOf(SyncMode.HUB),
                    hubBaseUrl = server.baseUrl,
                    hubToken = server.token,
                    networkPolicy = NetworkPolicy.WIFI_ONLY,
                    runtime = fastRuntime()
                ),
                baseStore = store(storeDir),
                networkFacts = NetworkFactsProvider { wifi },
                journal = DeliveryJournal(journalPath)
            )
            try {
                assertEquals(1, second.pendingChanges)
                second.start()
                val round = second.syncNow()
                assertTrue(round.executed)
                assertEquals(0, second.pendingChanges)
                assertNotNull(server.store.read("com.openappslabs.jotter", "notes"))
            } finally {
                second.close()
            }

            val reloaded = DeliveryJournal(journalPath)
            assertEquals(0, reloaded.allPending().size)
        }
    }

    @Test
    fun embeddedWithoutPeersKeepsOutboxPendingAndDeliversWhenPeerExists() = runBlocking {
        val portA = freePort()
        val portB = freePort()
        val tmp = tempDir("facade-embedded")
        val journalA = DeliveryJournal(tmp.resolve("journal-a.json"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        fun binding(port: Int, manualPeers: List<Pair<String, Int>>) = EmbeddedBinding(
            port = port,
            token = "embedded-secret",
            deviceName = "device-$port",
            blobs = FileBlobStore(tmp.resolve("blobs-$port")),
            manualPeers = manualPeers
        )

        val a = AtenaSync(
            config = AtenaSyncConfig(
                appId = "com.openappslabs.jotter",
                deviceId = "dev-a",
                enabledModes = setOf(SyncMode.EMBEDDED),
                networkPolicy = NetworkPolicy.WIFI_ONLY,
                runtime = fastRuntime()
            ),
            baseStore = store(tmp.resolve("a")),
            networkFacts = NetworkFactsProvider { wifi },
            embeddedBinding = binding(portA, emptyList()),
            journal = journalA,
            providedScope = scope
        )
        val appliedOnB = mutableListOf<String>()
        val b = AtenaSync(
            config = AtenaSyncConfig(
                appId = "com.openappslabs.jotter",
                deviceId = "dev-b",
                enabledModes = setOf(SyncMode.EMBEDDED),
                networkPolicy = NetworkPolicy.WIFI_ONLY,
                runtime = fastRuntime()
            ),
            baseStore = store(tmp.resolve("b")),
            networkFacts = NetworkFactsProvider { wifi },
            embeddedBinding = binding(portB, listOf("127.0.0.1" to portA)),
            providedScope = scope
        )
        b.registerStream(atenaId = "notes") { appliedOnB += it.data.toString() }
        try {
            a.start()
            a.publish(
                atenaId = "notes",
                contract = "application/json@1",
                data = buildJsonObject { put("text", "p2p") },
                scheduleSync = false
            )
            // A has no peers configured: the round runs but reaches no
            // destination, so the durable outbox must stay pending.
            val silent = a.syncNow()
            assertTrue(silent.executed)
            assertEquals(0, silent.changes)
            assertEquals(1, a.pendingChanges)

            // B knows A manually and pulls the snapshot directly over HTTP.
            b.start()
            val round = b.syncNow()
            assertTrue(round.executed)
            assertEquals(true, round.methods[SyncMode.EMBEDDED])
            assertTrue(round.applied >= 1)
            assertTrue(appliedOnB.any { "p2p" in it })
            assertEquals("p2p", b.snapshot(atenaId = "notes")?.data?.toString()?.let {
                if ("p2p" in it) "p2p" else it
            })
        } finally {
            a.close()
            b.close()
            scope.cancel()
        }
    }
    @Test
    fun embeddedP2pDeliversLocallyWhileMobileDataIsBlocked() = runBlocking {
        val portA = freePort()
        val portB = freePort()
        val tmp = tempDir("facade-embedded-cellular")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        fun binding(port: Int, manualPeers: List<Pair<String, Int>>) = EmbeddedBinding(
            port = port,
            token = "embedded-secret",
            deviceName = "device-$port",
            blobs = FileBlobStore(tmp.resolve("blobs-$port")),
            manualPeers = manualPeers
        )

        val a = AtenaSync(
            config = AtenaSyncConfig(
                appId = "com.openappslabs.jotter",
                deviceId = "dev-a",
                enabledModes = setOf(SyncMode.EMBEDDED),
                networkPolicy = NetworkPolicy.WIFI_ONLY,
                runtime = fastRuntime()
            ),
            baseStore = store(tmp.resolve("a")),
            networkFacts = NetworkFactsProvider { cellular },
            embeddedBinding = binding(portA, emptyList()),
            providedScope = scope
        )
        val appliedOnB = mutableListOf<String>()
        val b = AtenaSync(
            config = AtenaSyncConfig(
                appId = "com.openappslabs.jotter",
                deviceId = "dev-b",
                enabledModes = setOf(SyncMode.EMBEDDED),
                networkPolicy = NetworkPolicy.WIFI_ONLY,
                runtime = fastRuntime()
            ),
            baseStore = store(tmp.resolve("b")),
            networkFacts = NetworkFactsProvider { cellular },
            embeddedBinding = binding(portB, listOf("127.0.0.1" to portA)),
            providedScope = scope
        )
        b.registerStream(atenaId = "notes") { appliedOnB += it.data.toString() }
        try {
            a.start()
            a.publish(
                atenaId = "notes",
                contract = "application/json@1",
                data = buildJsonObject { put("text", "local-cellular") },
                scheduleSync = false
            )
            assertTrue(a.syncNow().executed)

            b.start()
            val round = b.syncNow()
            assertTrue(round.executed)
            assertEquals(true, round.methods[SyncMode.EMBEDDED])
            assertTrue(round.applied >= 1)
            assertTrue(appliedOnB.any { "local-cellular" in it })
        } finally {
            a.close()
            b.close()
            scope.cancel()
        }
    }

    @Test
    fun serviceOnlyModeNeverTouchesHub() = runBlocking {
        TestSyncServer().start().use { server ->
            val tmp = tempDir("facade-service-only")
            val sync = AtenaSync(
                config = AtenaSyncConfig(
                    appId = "com.openappslabs.jotter",
                    deviceId = "dev-a",
                    enabledModes = setOf(SyncMode.SERVICE),
                    serviceBaseUrl = server.baseUrl,
                    serviceToken = server.token,
                    hubBaseUrl = server.baseUrl,
                    hubToken = server.token,
                    runtime = fastRuntime()
                ),
                baseStore = store(tmp),
                networkFacts = NetworkFactsProvider { wifi }
            )
            try {
                sync.start()
                sync.publish(
                    atenaId = "notes",
                    contract = "application/json@1",
                    data = buildJsonObject { put("text", "service-only") },
                    scheduleSync = false
                )
                val round = sync.syncNow()
                assertTrue(round.executed)
                assertEquals(setOf(SyncMode.SERVICE), round.plan?.effectiveModes?.toSet())
                assertTrue(server.daemonRequests.get() > 0)
                assertEquals(0, server.hubRequests.get())
            } finally {
                sync.close()
            }
        }
    }

    @Test
    fun serviceAndHubDevicesInteroperateThroughTheSameEndpoint() = runBlocking {
        TestSyncServer().start().use { server ->
            val tmp = tempDir("facade-interop")
            val serviceDevice = AtenaSync(
                config = AtenaSyncConfig(
                    appId = "com.openappslabs.jotter",
                    deviceId = "dev-service",
                    enabledModes = setOf(SyncMode.SERVICE),
                    serviceBaseUrl = server.baseUrl,
                    serviceToken = server.token,
                    runtime = fastRuntime()
                ),
                baseStore = store(tmp.resolve("service")),
                networkFacts = NetworkFactsProvider { wifi }
            )
            val appliedOnHub = mutableListOf<String>()
            val hubDevice = AtenaSync(
                config = AtenaSyncConfig(
                    appId = "com.openappslabs.jotter",
                    deviceId = "dev-hub",
                    enabledModes = setOf(SyncMode.HUB),
                    hubBaseUrl = server.baseUrl,
                    hubToken = server.token,
                    runtime = fastRuntime()
                ),
                baseStore = store(tmp.resolve("hub")),
                networkFacts = NetworkFactsProvider { wifi }
            )
            hubDevice.registerStream(atenaId = "notes") { appliedOnHub += it.data.toString() }
            try {
                serviceDevice.start()
                hubDevice.start()

                serviceDevice.publish(
                    atenaId = "notes",
                    contract = "application/json@1",
                    data = buildJsonObject { put("text", "from-service") },
                    scheduleSync = false
                )
                assertTrue(serviceDevice.syncNow().executed)
                assertTrue(hubDevice.syncNow().executed)
                assertTrue(appliedOnHub.any { "from-service" in it })

                hubDevice.publish(
                    atenaId = "notes",
                    contract = "application/json@1",
                    data = buildJsonObject { put("text", "from-hub") },
                    scheduleSync = false
                )
                assertTrue(hubDevice.syncNow().executed)
                assertTrue(serviceDevice.syncNow().executed)
                assertTrue(serviceDevice.snapshot(atenaId = "notes")?.data.toString().contains("from-hub"))
            } finally {
                hubDevice.close()
                serviceDevice.close()
            }
        }
    }

    @Test
    fun multipleStreamsAndAppsStayIsolatedInTheDurableJournal() = runBlocking {
        TestSyncServer().start().use { server ->
            val tmp = tempDir("facade-multi")
            val journal = DeliveryJournal(tmp.resolve("journal.json"))
            val jotter = AtenaSync(
                config = AtenaSyncConfig(
                    appId = "com.openappslabs.jotter",
                    deviceId = "dev-a",
                    enabledModes = setOf(SyncMode.HUB),
                    hubBaseUrl = server.baseUrl,
                    hubToken = server.token,
                    runtime = fastRuntime()
                ),
                baseStore = store(tmp.resolve("jotter")),
                networkFacts = NetworkFactsProvider { wifi },
                journal = journal
            )
            val agenda = AtenaSync(
                config = AtenaSyncConfig(
                    appId = "com.openappslabs.agenda",
                    deviceId = "dev-a",
                    enabledModes = setOf(SyncMode.HUB),
                    hubBaseUrl = server.baseUrl,
                    hubToken = server.token,
                    runtime = fastRuntime()
                ),
                baseStore = store(tmp.resolve("agenda")),
                networkFacts = NetworkFactsProvider { wifi },
                journal = journal
            )
            try {
                jotter.start()
                agenda.start()
                jotter.publish(
                    atenaId = "notes",
                    contract = "application/json@1",
                    data = buildJsonObject { put("text", "note-1") },
                    scheduleSync = false
                )
                jotter.publish(
                    atenaId = "notes-archive",
                    contract = "application/json@1",
                    data = buildJsonObject { put("text", "note-2") },
                    scheduleSync = false
                )
                agenda.publish(
                    atenaId = "events",
                    contract = "application/json@1",
                    data = buildJsonObject { put("title", "agenda-1") },
                    scheduleSync = false
                )
                assertEquals(1, agenda.pendingChanges, "journal entries are scoped by app")
                assertTrue(jotter.syncNow().executed)
                assertTrue(agenda.syncNow().executed)
                assertEquals(0, jotter.pendingChanges)
                assertEquals(0, agenda.pendingChanges)
                assertNotNull(server.store.read("com.openappslabs.jotter", "notes"))
                assertNotNull(server.store.read("com.openappslabs.jotter", "notes-archive"))
                assertNotNull(server.store.read("com.openappslabs.agenda", "events"))
                assertNull(server.store.read("com.openappslabs.agenda", "notes"))
            } finally {
                agenda.close()
                jotter.close()
            }
        }
    }

    @Test
    fun autoWithAllModesSelectsOnlySyncAndNeverStartsEmbedded() = runBlocking {
        TestSyncServer().start().use { server ->
            val tmp = tempDir("facade-auto-all")
            val embeddedPort = freePort()
            val sync = AtenaSync(
                config = AtenaSyncConfig(
                    appId = "com.openappslabs.jotter",
                    deviceId = "dev-a",
                    enabledModes = setOf(SyncMode.SERVICE, SyncMode.EMBEDDED, SyncMode.HUB),
                    serviceBaseUrl = server.baseUrl,
                    serviceToken = server.token,
                    hubBaseUrl = server.baseUrl,
                    hubToken = server.token,
                    runtime = fastRuntime()
                ),
                baseStore = store(tmp.resolve("store")),
                networkFacts = NetworkFactsProvider { wifi },
                embeddedBinding = EmbeddedBinding(
                    port = embeddedPort,
                    token = "embedded-secret",
                    deviceName = "device-a",
                    blobs = FileBlobStore(tmp.resolve("blobs")),
                    manualPeers = emptyList()
                )
            )
            try {
                sync.start()
                sync.publish(
                    atenaId = "notes",
                    contract = "application/json@1",
                    data = buildJsonObject { put("text", "only-service") },
                    scheduleSync = false
                )
                val round = sync.syncNow()
                assertTrue(round.executed)
                assertEquals(listOf(SyncMode.SERVICE), round.plan?.effectiveModes)
                assertNull(round.methods[SyncMode.EMBEDDED])
                assertNull(round.methods[SyncMode.HUB])
                assertEquals(listOf(SyncMode.SERVICE), round.methods.keys.toList())
                assertTrue(server.daemonRequests.get() > 0)
                assertEquals(0, server.hubRequests.get())

                // AUTO with a configured Sync service must not leave the
                // embedded listener running as duplicate work.
                val probe = com.openappslabs.atena.sdk.client.AppStreamClient()
                try {
                    assertNull(probe.list("http://127.0.0.1:$embeddedPort", "embedded-secret"))
                } finally {
                    probe.close()
                }
            } finally {
                sync.close()
            }
        }
    }

    @Test
    fun manualPolicyRunsOnlyExplicitlyConfiguredModes() = runBlocking {
        TestSyncServer().start().use { server ->
            val tmp = tempDir("facade-manual-subset")
            val sync = AtenaSync(
                config = AtenaSyncConfig(
                    appId = "com.openappslabs.agenda",
                    deviceId = "dev-a",
                    selectionPolicy = SelectionPolicy.MANUAL,
                    enabledModes = setOf(SyncMode.SERVICE, SyncMode.HUB),
                    manualOrder = listOf(SyncMode.HUB),
                    serviceBaseUrl = server.baseUrl,
                    serviceToken = server.token,
                    hubBaseUrl = server.baseUrl,
                    hubToken = server.token,
                    runtime = fastRuntime()
                ),
                baseStore = store(tmp),
                networkFacts = NetworkFactsProvider { wifi }
            )
            try {
                sync.start()
                sync.publish(
                    atenaId = "events",
                    contract = "application/json@1",
                    data = buildJsonObject { put("title", "explicit") },
                    scheduleSync = false
                )
                val round = sync.syncNow()
                assertTrue(round.executed)
                assertEquals(listOf(SyncMode.HUB), round.plan?.effectiveModes)
                assertEquals(listOf(SyncMode.HUB), round.methods.keys.toList())
                assertEquals(0, server.daemonRequests.get())
                assertTrue(server.hubRequests.get() > 0)
            } finally {
                sync.close()
            }
        }
    }

    @Test
    fun idleSdkStaysStandbyWithoutRemoteRoundsUntilTriggered() = runBlocking {
        TestSyncServer().start().use { server ->
            val tmp = tempDir("facade-idle")
            val sync = AtenaSync(
                config = AtenaSyncConfig(
                    appId = "com.openappslabs.jotter",
                    deviceId = "dev-a",
                    enabledModes = setOf(SyncMode.SERVICE),
                    serviceBaseUrl = server.baseUrl,
                    serviceToken = server.token,
                    runtime = fastRuntime()
                ),
                baseStore = store(tmp),
                networkFacts = NetworkFactsProvider { wifi }
            )
            try {
                sync.start()
                delay(150L)
                assertEquals(0, server.daemonRequests.get(), "idle STANDBY must not run sync rounds")

                sync.publish(
                    atenaId = "notes",
                    contract = "application/json@1",
                    data = buildJsonObject { put("text", "idle") },
                    scheduleSync = false
                )
                delay(100L)
                assertEquals(0, server.daemonRequests.get(), "publish(scheduleSync=false) stays idle")

                sync.notifyChange()
                val deadline = System.nanoTime() + 2_000_000_000L
                while (server.daemonRequests.get() == 0 && System.nanoTime() < deadline) {
                    delay(5L)
                }
                assertTrue(server.daemonRequests.get() > 0, "event activation must run the round")
            } finally {
                sync.close()
            }
        }
    }

    @Test
    fun embeddedListenerReceivesPeerRequestWhileActiveInStandby() = runBlocking {
        val portA = freePort()
        val portB = freePort()
        val tmp = tempDir("facade-peer-listen")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val appliedOnA = CopyOnWriteArrayList<String>()

        fun binding(port: Int, manualPeers: List<Pair<String, Int>>) = EmbeddedBinding(
            port = port,
            token = "embedded-secret",
            deviceName = "device-$port",
            blobs = FileBlobStore(tmp.resolve("blobs-$port")),
            manualPeers = manualPeers
        )

        val a = AtenaSync(
            config = AtenaSyncConfig(
                appId = "com.openappslabs.jotter",
                deviceId = "dev-a",
                enabledModes = setOf(SyncMode.EMBEDDED),
                runtime = fastRuntime()
            ),
            baseStore = store(tmp.resolve("a")),
            networkFacts = NetworkFactsProvider { wifi },
            embeddedBinding = binding(portA, emptyList()),
            providedScope = scope
        )
        a.registerStream(atenaId = "notes") { appliedOnA += it.data.toString() }
        val b = AtenaSync(
            config = AtenaSyncConfig(
                appId = "com.openappslabs.jotter",
                deviceId = "dev-b",
                enabledModes = setOf(SyncMode.EMBEDDED),
                runtime = fastRuntime()
            ),
            baseStore = store(tmp.resolve("b")),
            networkFacts = NetworkFactsProvider { wifi },
            embeddedBinding = binding(portB, listOf("127.0.0.1" to portA)),
            providedScope = scope
        )
        try {
            a.start()
            // start() brings up only the lightweight listener; no sync round
            // was requested. Wait until the port accepts requests.
            val probe = com.openappslabs.atena.sdk.client.AppStreamClient()
            try {
                val deadline = System.nanoTime() + 2_000_000_000L
                while (probe.list("http://127.0.0.1:$portA", "embedded-secret") == null &&
                    System.nanoTime() < deadline
                ) {
                    delay(10L)
                }
                assertNotNull(probe.list("http://127.0.0.1:$portA", "embedded-secret"))
            } finally {
                probe.close()
            }

            b.start()
            b.publish(
                atenaId = "notes",
                contract = "application/json@1",
                data = buildJsonObject { put("text", "from-peer") },
                scheduleSync = false
            )
            assertTrue(b.syncNow().executed)

            val deadline = System.nanoTime() + 2_000_000_000L
            while (appliedOnA.none { "from-peer" in it } && System.nanoTime() < deadline) {
                delay(10L)
            }
            assertTrue(
                appliedOnA.any { "from-peer" in it },
                "peer request received by the embedded listener must reach the app callback"
            )
        } finally {
            a.close()
            b.close()
            scope.cancel()
        }
    }

    @Test
    fun autoFallsBackToHubWhenSyncPingWorksButSyncEndpointFails() = runBlocking {
        val broken = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            routing {
                get("/api/v1/ping") { call.respondText("pong") }
                get("/v1/apps") { call.respond(HttpStatusCode.InternalServerError) }
            }
        }.also { it.start(wait = false) }
        val brokenUrl = "http://127.0.0.1:${
            runBlocking { broken.engine.resolvedConnectors().first().port }
        }"
        try {
            TestSyncServer().start().use { hubServer ->
                val tmp = tempDir("facade-service-fails")
                val sync = AtenaSync(
                    config = AtenaSyncConfig(
                        appId = "com.openappslabs.jotter",
                        deviceId = "dev-a",
                        enabledModes = setOf(SyncMode.SERVICE, SyncMode.HUB),
                        serviceBaseUrl = brokenUrl,
                        serviceToken = hubServer.token,
                        hubBaseUrl = hubServer.baseUrl,
                        hubToken = hubServer.token,
                        runtime = fastRuntime()
                    ),
                    baseStore = store(tmp),
                    networkFacts = NetworkFactsProvider { wifi }
                )
                try {
                    sync.start()
                    sync.publish(
                        atenaId = "notes",
                        contract = "application/json@1",
                        data = buildJsonObject { put("text", "fallback-half") },
                        scheduleSync = false
                    )
                    val round = sync.syncNow()
                    assertTrue(round.executed)
                    assertEquals(true, round.methods[SyncMode.HUB])
                    assertNull(round.methods[SyncMode.SERVICE])
                    assertEquals(SyncMode.HUB, round.plan?.selected)
                    assertTrue(hubServer.hubRequests.get() > 0)
                    assertNotNull(hubServer.store.read("com.openappslabs.jotter", "notes"))
                } finally {
                    sync.close()
                }
            }
        } finally {
            broken.stop(gracePeriodMillis = 100, timeoutMillis = 1_000)
        }
    }

    @Test
    fun closingSdkStopsEmbeddedServerAndTransitionsToStopped() = runBlocking {
        val port = freePort()
        val tmp = tempDir("facade-close")
        val sync = AtenaSync(
            config = AtenaSyncConfig(
                appId = "com.openappslabs.jotter",
                deviceId = "dev-close",
                enabledModes = setOf(SyncMode.EMBEDDED),
                networkPolicy = NetworkPolicy.WIFI_ONLY,
                runtime = fastRuntime()
            ),
            baseStore = store(tmp.resolve("store")),
            networkFacts = NetworkFactsProvider { wifi },
            embeddedBinding = EmbeddedBinding(
                port = port,
                token = "close-secret",
                deviceName = "close-device",
                blobs = FileBlobStore(tmp.resolve("blobs")),
                manualPeers = emptyList()
            )
        )
        sync.start()
        assertTrue(sync.syncNow().executed)
        val client = com.openappslabs.atena.sdk.client.AppStreamClient()
        try {
            assertNotNull(client.list("http://127.0.0.1:$port", "close-secret"))
        } finally {
            client.close()
        }
        sync.close()
        assertEquals(OperationalState.STOPPED, sync.state.value)
        val probe = com.openappslabs.atena.sdk.client.AppStreamClient()
        try {
            val result = probe.list("http://127.0.0.1:$port", "close-secret")
            assertNull(result, "embedded server must be released on close")
        } finally {
            probe.close()
        }
    }

}
