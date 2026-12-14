/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.conflict

import com.openappslabs.atena.sdk.AtenaSync
import com.openappslabs.atena.sdk.AtenaSyncConfig
import com.openappslabs.atena.sdk.TestSyncServer
import com.openappslabs.atena.sdk.engine.EmbeddedBinding
import com.openappslabs.atena.sdk.engine.SyncMode
import com.openappslabs.atena.sdk.model.AppStreamPushRequest
import com.openappslabs.atena.sdk.network.NetworkPolicy
import com.openappslabs.atena.sdk.selection.NetworkFacts
import com.openappslabs.atena.sdk.selection.NetworkFactsProvider
import com.openappslabs.atena.sdk.state.RuntimeConfig
import com.openappslabs.atena.sdk.store.FileBlobStore
import com.openappslabs.atena.sdk.store.FileStreamStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class ConflictSyncScenariosTest {

    private val app = "com.test.conflict"
    private val contract = "application/json@1"
    private val item = "item"

    private fun tempDir(prefix: String = "atena-conflict"): Path =
        Files.createTempDirectory(prefix)

    private fun text(value: String) = buildJsonObject { put("text", value) }

    private fun textOf(value: JsonElement?): String? =
        value?.jsonObject?.get("text")?.jsonPrimitive?.content

    private fun fields(vararg pairs: Pair<String, String>) = buildJsonObject {
        pairs.forEach { (key, value) -> put(key, value) }
    }

    private fun streams(
        deviceId: String,
        dir: Path = tempDir(),
        appId: String = app,
        level: ConflictLevel = ConflictLevel.STANDARD,
        contractLevels: Map<String, ConflictLevel> = emptyMap(),
        policyVersion: Int = 1,
        retention: RetentionPolicy = RetentionPolicy(),
        allowManual: Boolean = true,
        cipher: ConflictPayloadCipher = ConflictPayloadCipher.NONE,
        crdt: Map<String, CrdtType> = emptyMap(),
        resolvers: Map<String, ConflictResolver> = emptyMap(),
        conflictStore: ConflictStore? = null,
        clock: () -> Long = { System.currentTimeMillis() }
    ): ConflictAwareStreams {
        val config = ConflictConfig(
            defaultLevel = level,
            contractLevels = contractLevels,
            policyVersion = policyVersion,
            retention = retention,
            allowManualResolution = allowManual,
            crdtContracts = crdt,
            cipher = cipher,
            conflictStore = conflictStore
        )
        val base = FileStreamStore(dir)
        val store = conflictStore ?: FileConflictStore(dir.resolve("conflicts"))
        return ConflictAwareStreams(
            base = base,
            deviceId = deviceId,
            policies = { config.buildRegistry(appId) },
            conflictStore = store,
            cipher = cipher,
            resolvers = { resolvers },
            crdtContracts = { crdt },
            clock = clock
        )
    }

    private fun edit(
        target: ConflictAwareStreams,
        deviceId: String,
        data: JsonElement,
        updatedAt: Long,
        operationId: String = "",
        appId: String = app,
        atenaId: String = item,
        contractId: String = contract
    ): ConflictResolutionResult = target.pushResolved(
        appId,
        atenaId,
        AppStreamPushRequest(
            contract = contractId,
            updatedAt = updatedAt,
            originDeviceId = deviceId,
            data = data,
            operationId = operationId
        )
    )

    private fun replicate(
        from: ConflictAwareStreams,
        to: ConflictAwareStreams,
        appId: String = app,
        atenaId: String = item
    ): Boolean {
        val raw = from.read(appId, atenaId) ?: return false
        return to.applyRemote(raw)
    }

    private fun active(target: ConflictAwareStreams, appId: String = app, atenaId: String = item): JsonElement? =
        target.resolvedStream(appId, atenaId)?.data

    private fun isDeleted(target: ConflictAwareStreams, appId: String = app, atenaId: String = item): Boolean =
        target.resolvedStream(appId, atenaId)?.deleted == true

    private fun bootstrap(
        a: ConflictAwareStreams,
        vararg peers: ConflictAwareStreams,
        data: JsonElement = text("base"),
        contractId: String = contract,
        atenaId: String = item
    ) {
        edit(a, "dev-a", data, 1_000L, appId = app, atenaId = atenaId, contractId = contractId)
        peers.forEach { replicate(a, it, atenaId = atenaId) }
    }

    private fun convergeAll(
        vararg devices: ConflictAwareStreams,
        appId: String = app,
        atenaId: String = item
    ) {
        repeat(10) {
            var changed = false
            for (from in devices) {
                for (to in devices) {
                    if (from === to) continue
                    if (replicate(from, to, appId, atenaId)) changed = true
                }
            }
            if (!changed) return
        }
    }

    // 1. Dois dispositivos editando offline.
    @Test
    fun twoDevicesEditingOfflinePreserveAndAllowRecoveryInStandard() {
        val a = streams("dev-a", level = ConflictLevel.STANDARD)
        val b = streams("dev-b", level = ConflictLevel.STANDARD)
        bootstrap(a, b)

        edit(a, "dev-a", text("offline-a"), 2_000L)
        edit(b, "dev-b", text("offline-b"), 3_000L)

        assertTrue(replicate(a, b))
        val result = b.lastResult(app, item)
        assertTrue(result is ConflictResolutionResult.ConflictPreserved, "expected preserved conflict, got $result")
        val loser = (result as ConflictResolutionResult.ConflictPreserved).preservedVersions
            .firstOrNull { textOf(it.value) == "offline-a" }
        assertNotNull(loser)
        assertEquals("offline-b", textOf(active(b)))

        // The preserved losing version can be recovered later.
        val recovery = b.recoverVersion(app, item, loser.versionId)
        assertTrue(recovery is ConflictResolutionResult.AutoResolved)
        assertEquals(ResolutionMethod.MANUAL, (recovery as ConflictResolutionResult.AutoResolved).method)
        assertEquals("offline-a", textOf(active(b)))

        replicate(b, a)
        assertEquals("offline-a", textOf(active(a)))
        assertTrue(a.conflictState(app, item)!!.history.isNotEmpty())
    }

    // 2. Três dispositivos com alterações concorrentes.
    @Test
    fun threeDevicesWithConcurrentEditsConverge() {
        val a = streams("dev-a", level = ConflictLevel.STANDARD)
        val b = streams("dev-b", level = ConflictLevel.STANDARD)
        val c = streams("dev-c", level = ConflictLevel.STANDARD)
        bootstrap(a, b, c)

        edit(a, "dev-a", text("from-a"), 2_000L)
        edit(b, "dev-b", text("from-b"), 2_100L)
        edit(c, "dev-c", text("from-c"), 2_200L)

        convergeAll(a, b, c)

        val values = listOf(a, b, c).map { textOf(active(it)) }
        assertEquals(listOf("from-c", "from-c", "from-c"), values)
        val activeIds = listOf(a, b, c).map { it.conflictState(app, item)!!.active.versionId }
        assertEquals(1, activeIds.toSet().size)
        val preservedCounts = listOf(a, b, c).map { it.conflictState(app, item)!!.preserved.size }
        assertTrue(preservedCounts.all { it >= 2 }, "all three heads must be accounted for: $preservedCounts")
    }

    // 3. Timestamps iguais e diferentes (desempate determinístico).
    @Test
    fun equalAndDifferentTimestampsProduceDeterministicWinner() {
        fun conflictResult(
            timeA: Long,
            timeB: Long,
            deliverAToB: Boolean
        ): Pair<JsonElement?, String> {
            val a = streams("dev-a", level = ConflictLevel.STANDARD)
            val b = streams("dev-b", level = ConflictLevel.STANDARD)
            bootstrap(a, b)
            edit(a, "dev-a", text("value-a"), timeA)
            edit(b, "dev-b", text("value-b"), timeB)
            val receiver = if (deliverAToB) {
                assertTrue(replicate(a, b))
                b
            } else {
                assertTrue(replicate(b, a))
                a
            }
            val state = receiver.conflictState(app, item)!!
            return active(receiver) to state.active.versionId
        }

        // Different timestamps: newest updatedAt wins in either arrival order.
        val (differentAB, idAB) = conflictResult(2_000L, 1_500L, deliverAToB = true)
        val (differentBA, idBA) = conflictResult(2_000L, 1_500L, deliverAToB = false)
        assertEquals("value-a", textOf(differentAB))
        assertEquals("value-a", textOf(differentBA))
        assertEquals(idAB, idBA)

        // Equal timestamps: deterministic device-id tie-break (dev-b > dev-a).
        val (equalAB, equalIdAB) = conflictResult(2_500L, 2_500L, deliverAToB = true)
        val (equalBA, equalIdBA) = conflictResult(2_500L, 2_500L, deliverAToB = false)
        assertEquals("value-b", textOf(equalAB))
        assertEquals("value-b", textOf(equalBA))
        assertEquals(equalIdAB, equalIdBA)
    }

    // 4. Relógios dessincronizados: causalidade vence timestamp e não ressuscita.
    @Test
    fun desynchronizedClocksRespectCausalityInsteadOfTimestamps() {
        val a = streams("dev-a", level = ConflictLevel.STANDARD)
        val b = streams("dev-b", level = ConflictLevel.STANDARD)
        bootstrap(a, b)

        // A writes far in the future; B's wall clock is far behind but B's
        // edit is causally newer (it descends from A's version).
        edit(a, "dev-a", text("first"), 100_000L)
        val rawA = a.read(app, item)!!
        val decoded = ConflictEnvelopeCodec.decode(rawA.data, ConflictPayloadCipher.NONE)
        assertTrue(decoded is DecodedStream.Document)
        val aDoc = (decoded as DecodedStream.Document).document
        val bDoc = ConflictEngine.createLocalDocument(
            current = aDoc,
            value = text("second"),
            deleted = false,
            requestedUpdatedAt = 500L,
            originDeviceId = "dev-b",
            policy = ConflictPolicy(ConflictLevel.STANDARD),
            operationId = "op-skewed-b"
        ).let { doc ->
            // Simulate an even more skewed wire timestamp while keeping the
            // causal vector clock that descends from A.
            doc.copy(active = doc.active.copy(updatedAt = 5_000L))
        }
        val bSkewed = rawA.copy(
            updatedAt = 5_000L,
            originDeviceId = "dev-b",
            data = ConflictEnvelopeCodec.encode(bDoc, ConflictPayloadCipher.NONE)
        )
        assertTrue(b.applyRemote(bSkewed))

        // A must accept the causally newer B version even though its timestamp
        // is lower, and bump the wire clock so the transport never regresses.
        assertTrue(a.applyRemote(b.read(app, item)!!))
        assertEquals("second", textOf(active(a)))
        assertTrue(a.resolvedStream(app, item)!!.updatedAt > 100_000L)

        // Replaying an old snapshot must not resurrect the old value.
        b.applyRemote(rawA)
        assertEquals("second", textOf(active(b)))
        assertFalse(isDeleted(b))
    }

    // 5. Merge de campos independentes (ENHANCED).
    @Test
    fun enhancedMergesIndependentFieldsWithoutManualIntervention() {
        val a = streams("dev-a", level = ConflictLevel.ENHANCED)
        val b = streams("dev-b", level = ConflictLevel.ENHANCED)
        bootstrap(a, b, data = fields("title" to "base", "body" to "base"))

        edit(a, "dev-a", fields("title" to "title-a", "body" to "base"), 2_000L)
        edit(b, "dev-b", fields("title" to "base", "body" to "body-b"), 2_100L)

        assertTrue(replicate(a, b))
        val result = b.lastResult(app, item)
        assertTrue(result is ConflictResolutionResult.AutoResolved, "expected auto merge, got $result")
        result as ConflictResolutionResult.AutoResolved
        assertEquals(ResolutionMethod.FIELD_MERGE, result.method)
        assertTrue(result.mergedFields.containsAll(listOf("title", "body")), "fields=${result.mergedFields}")

        val merged = active(b)?.jsonObject
        assertEquals("title-a", merged?.get("title")?.jsonPrimitive?.content)
        assertEquals("body-b", merged?.get("body")?.jsonPrimitive?.content)
        assertFalse(b.conflictState(app, item)!!.pendingManual)

        replicate(b, a)
        assertEquals(active(b), active(a))
    }

    // 6. Alterações incompatíveis no mesmo campo (ENHANCED).
    @Test
    fun enhancedPreservesVersionsOnIncompatibleSameFieldEdits() {
        val a = streams("dev-a", level = ConflictLevel.ENHANCED)
        val b = streams("dev-b", level = ConflictLevel.ENHANCED)
        bootstrap(a, b, data = fields("title" to "base", "body" to "same"))

        edit(a, "dev-a", fields("title" to "title-a", "body" to "same"), 2_000L)
        edit(b, "dev-b", fields("title" to "title-b", "body" to "same"), 1_500L)

        assertTrue(replicate(a, b))
        val result = b.lastResult(app, item)
        assertTrue(result is ConflictResolutionResult.ConflictPreserved, "expected unsafe conflict, got $result")
        result as ConflictResolutionResult.ConflictPreserved
        assertTrue(result.reason.contains("title"), "reason=${result.reason}")
        assertEquals("title-a", active(b)?.jsonObject?.get("title")?.jsonPrimitive?.content)

        val state = b.conflictState(app, item)!!
        assertTrue(state.unresolvedFields.contains("title"))
        assertTrue(state.preserved.any {
            it.value?.jsonObject?.get("title")?.jsonPrimitive?.content == "title-b"
        })
        assertTrue(result.preservedVersions.any {
            it.value?.jsonObject?.get("title")?.jsonPrimitive?.content == "title-b"
        })

        replicate(b, a)
        assertEquals(active(b), active(a))
        assertTrue(a.conflictState(app, item)!!.preserved.isNotEmpty())
    }

    // 7. Exclusão concorrente com edição: tombstone vence e não ressuscita.
    @Test
    fun concurrentDeleteAndEditDoesNotResurrectData() {
        val a = streams("dev-a", level = ConflictLevel.ENHANCED)
        val b = streams("dev-b", level = ConflictLevel.ENHANCED)
        bootstrap(a, b, data = text("original"))
        val removed = a.delete(app, item, 2_000L)
        assertNotNull(removed)
        assertTrue(removed!!.deleted)

        edit(b, "dev-b", text("edited-offline"), 3_000L)
        val liveSnapshot = b.read(app, item)!!

        assertTrue(replicate(a, b))
        val result = b.lastResult(app, item)
        assertTrue(result is ConflictResolutionResult.ConflictPreserved, "expected tombstone conflict, got $result")
        assertEquals("concurrent-tombstone-wins", (result as ConflictResolutionResult.ConflictPreserved).reason)
        assertTrue(isDeleted(b))
        assertTrue(result.preservedVersions.any { textOf(it.value) == "edited-offline" })

        // Propagate tombstone to A and replay the old live snapshot on B.
        replicate(b, a)
        assertTrue(isDeleted(a))
        b.applyRemote(liveSnapshot)
        assertTrue(isDeleted(b))
    }

    // 8. Reinicialização durante resolução (conflito manual persistido).
    @Test
    fun restartDuringManualResolutionPreservesStateAndCompletes() {
        val dirB = tempDir("restart-b")
        val a = streams("dev-a", level = ConflictLevel.ADVANCED)
        val b = streams("dev-b", dir = dirB, level = ConflictLevel.ADVANCED)
        bootstrap(a, b)

        edit(a, "dev-a", text("from-a"), 2_000L)
        edit(b, "dev-b", text("from-b"), 1_500L)
        assertTrue(replicate(a, b))
        val pending = b.lastResult(app, item)
        assertTrue(pending is ConflictResolutionResult.ManualResolutionRequired)
        pending as ConflictResolutionResult.ManualResolutionRequired
        val conflictId = pending.conflictId
        assertTrue(b.conflictState(app, item)!!.pendingManual)

        // Simulate process restart over the same durable files.
        val restarted = streams("dev-b", dir = dirB, level = ConflictLevel.ADVANCED)
        val restored = restarted.conflictState(app, item)
        assertNotNull(restored)
        assertTrue(restored!!.pendingManual)
        assertEquals(conflictId, restored.conflictId)
        assertTrue(restored.preserved.isNotEmpty())
        assertTrue(restarted.pendingConflicts().isNotEmpty())

        val mismatch = restarted.resolveManually(app, item, text("manual"), "wrong-conflict-id")
        assertTrue(mismatch is ConflictResolutionResult.Failed)

        val resolved = restarted.resolveManually(app, item, text("manual-decision"), conflictId)
        assertTrue(resolved is ConflictResolutionResult.AutoResolved)
        assertEquals(ResolutionMethod.MANUAL, (resolved as ConflictResolutionResult.AutoResolved).method)
        val after = restarted.conflictState(app, item)!!
        assertFalse(after.pendingManual)
        assertEquals("manual-decision", textOf(active(restarted)))
        assertTrue(after.preserved.isNotEmpty())
    }

    // 9. Troca de LAN para Hub.
    @Test
    fun switchingFromLanToHubKeepsPolicyAndConverges() = runBlocking {
        val dirA = tempDir("lan-hub-a")
        val dirB = tempDir("lan-hub-b")
        val conflictConfig = ConflictConfig(defaultLevel = ConflictLevel.ENHANCED)
        val wifi = NetworkFacts(interfaceName = "wlan0", wifi = true)
        val fast = RuntimeConfig(
            requestDebounceMs = 5,
            idleReturnMs = 10,
            reconcileIntervalMs = 0,
            backoffBaseMs = 60_000,
            backoffCapMs = 60_000
        )
        fun freePort(): Int = ServerSocket(0).use { it.localPort }
        fun embeddedConfig(deviceId: String) = AtenaSyncConfig(
            appId = app,
            deviceId = deviceId,
            enabledModes = setOf(SyncMode.EMBEDDED),
            networkPolicy = NetworkPolicy.WIFI_ONLY,
            runtime = fast,
            conflict = conflictConfig
        )
        fun hubConfig(deviceId: String, baseUrl: String, token: String) = AtenaSyncConfig(
            appId = app,
            deviceId = deviceId,
            enabledModes = setOf(SyncMode.HUB),
            networkPolicy = NetworkPolicy.WIFI_ONLY,
            runtime = fast,
            hubBaseUrl = baseUrl,
            hubToken = token,
            conflict = conflictConfig
        )

        val portA = freePort()
        val portB = freePort()
        val lanA = AtenaSync(
            config = embeddedConfig("dev-a"),
            baseStore = FileStreamStore(dirA),
            networkFacts = NetworkFactsProvider { wifi },
            embeddedBinding = EmbeddedBinding(
                port = portA,
                token = "embedded-secret",
                deviceName = "device-a",
                blobs = FileBlobStore(tempDir("blobs-a")),
                manualPeers = emptyList()
            )
        )
        val lanB = AtenaSync(
            config = embeddedConfig("dev-b"),
            baseStore = FileStreamStore(dirB),
            networkFacts = NetworkFactsProvider { wifi },
            embeddedBinding = EmbeddedBinding(
                port = portB,
                token = "embedded-secret",
                deviceName = "device-b",
                blobs = FileBlobStore(tempDir("blobs-b")),
                manualPeers = listOf("127.0.0.1" to portA)
            )
        )
        try {
            lanA.start()
            lanA.publish(
                atenaId = item,
                contract = contract,
                data = fields("title" to "base", "body" to "base"),
                scheduleSync = false
            )
            lanA.syncNow()
            lanB.start()
            lanB.syncNow()
            assertEquals(
                "base",
                lanB.snapshot(atenaId = item)?.data?.jsonObject?.get("title")?.jsonPrimitive?.content
            )
        } finally {
            lanA.close()
            lanB.close()
        }

        TestSyncServer().start().use { server ->
            val hubA = AtenaSync(
                config = hubConfig("dev-a", server.baseUrl, server.token),
                baseStore = FileStreamStore(dirA),
                networkFacts = NetworkFactsProvider { wifi }
            )
            val hubB = AtenaSync(
                config = hubConfig("dev-b", server.baseUrl, server.token),
                baseStore = FileStreamStore(dirB),
                networkFacts = NetworkFactsProvider { wifi }
            )
            try {
                hubA.start()
                hubB.start()
                hubA.publish(
                    atenaId = item,
                    contract = contract,
                    data = fields("title" to "lan-title", "body" to "base"),
                    scheduleSync = false
                )
                hubB.publish(
                    atenaId = item,
                    contract = contract,
                    data = fields("title" to "base", "body" to "lan-body"),
                    scheduleSync = false
                )
                repeat(6) {
                    hubA.syncNow()
                    hubB.syncNow()
                }
                val valueA = hubA.snapshot(atenaId = item)?.data
                val valueB = hubB.snapshot(atenaId = item)?.data
                assertNotNull(valueA)
                assertEquals(valueA, valueB)
                assertEquals("lan-title", valueA.jsonObject["title"]?.jsonPrimitive?.content)
                assertEquals("lan-body", valueA.jsonObject["body"]?.jsonPrimitive?.content)
                assertTrue(server.hubRequests.get() > 0)
                val stored = server.store.read(app, item)
                assertNotNull(stored)
                assertTrue(stored!!.data.toString().contains(ConflictEnvelopeCodec.MARKER))
                assertEquals(
                    ConflictLevel.ENHANCED,
                    hubA.conflictState(atenaId = item)!!.policy.level
                )
            } finally {
                hubA.close()
                hubB.close()
            }
        }
    }

    // 10. Repetição de operações sem duplicação.
    @Test
    fun repeatedOperationsAreIdempotent() {
        val a = streams("dev-a", level = ConflictLevel.STANDARD)
        val first = edit(a, "dev-a", text("once"), 1_000L, operationId = "op-same")
        assertTrue(first is ConflictResolutionResult.Applied)
        val state1 = a.conflictState(app, item)!!
        val revision1 = a.read(app, item)!!.revision

        val second = edit(a, "dev-a", text("once"), 9_999L, operationId = "op-same")
        assertTrue(second is ConflictResolutionResult.Applied)
        val state2 = a.conflictState(app, item)!!
        assertEquals(state1.active.versionId, state2.active.versionId)
        assertEquals(state1.active.clock, state2.active.clock)
        assertEquals(state1.active.updatedAt, state2.active.updatedAt)
        assertEquals(state1.history.map { it.versionId }, state2.history.map { it.versionId })
        assertEquals(revision1, a.read(app, item)!!.revision)

        // Applying the same remote snapshot twice changes nothing.
        val b = streams("dev-b", level = ConflictLevel.STANDARD)
        val snapshot = a.read(app, item)!!
        assertTrue(b.applyRemote(snapshot))
        val bState1 = b.conflictState(app, item)!!
        val bRevision = b.read(app, item)!!.revision
        assertFalse(b.applyRemote(snapshot))
        val bState2 = b.conflictState(app, item)!!
        assertEquals(bState1.active.versionId, bState2.active.versionId)
        assertEquals(bState1.history.size, bState2.history.size)
        assertEquals(bRevision, b.read(app, item)!!.revision)
    }

    // 11. Aplicativos diferentes com políticas diferentes.
    @Test
    fun differentAppsKeepIndependentConflictPolicies() {
        val notesApp = "com.test.notes"
        val notesA = streams("dev-a", level = ConflictLevel.ADVANCED, appId = notesApp)
        val notesB = streams("dev-b", level = ConflictLevel.ADVANCED, appId = notesApp)
        edit(notesA, "dev-a", text("base"), 1_000L, appId = notesApp)
        assertTrue(replicate(notesA, notesB, appId = notesApp))

        edit(notesA, "dev-a", text("notes-a"), 2_000L, appId = notesApp)
        edit(notesB, "dev-b", text("notes-b"), 1_500L, appId = notesApp)
        assertTrue(replicate(notesA, notesB, appId = notesApp))
        val notesResult = notesB.lastResult(notesApp, item)
        assertTrue(notesResult is ConflictResolutionResult.ManualResolutionRequired)
        assertTrue(notesB.conflictState(notesApp, item)!!.pendingManual)
        assertEquals(ConflictLevel.ADVANCED, notesB.conflictState(notesApp, item)!!.policy.level)

        val settingsA = streams("dev-a", level = ConflictLevel.MINIMAL)
        val settingsB = streams("dev-b", level = ConflictLevel.MINIMAL)
        bootstrap(settingsA, settingsB)
        edit(settingsA, "dev-a", text("settings-a"), 2_000L)
        edit(settingsB, "dev-b", text("settings-b"), 1_500L)
        assertTrue(replicate(settingsA, settingsB))
        val settingsResult = settingsB.lastResult(app, item)
        assertTrue(settingsResult is ConflictResolutionResult.AutoResolved)
        assertEquals(ResolutionMethod.LWW, (settingsResult as ConflictResolutionResult.AutoResolved).method)
        val settingsState = settingsB.conflictState(app, item)!!
        assertEquals(ConflictLevel.MINIMAL, settingsState.policy.level)
        assertTrue(settingsState.history.isEmpty())
        assertTrue(settingsState.preserved.isEmpty())
        assertEquals("settings-a", textOf(active(settingsB)))
    }

    // 12. Contratos diferentes no mesmo aplicativo (contrato > app > STANDARD).
    @Test
    fun differentContractsInSameAppUseContractOverride() = runBlocking {
        val richContract = "com.test.notes/rich@1"
        val dir = tempDir("contracts")
        val sync = AtenaSync(
            config = AtenaSyncConfig(
                appId = app,
                deviceId = "dev-a",
                conflict = ConflictConfig(
                    defaultLevel = ConflictLevel.STANDARD,
                    contractLevels = mapOf(richContract to ConflictLevel.ADVANCED)
                )
            ),
            baseStore = FileStreamStore(dir)
        )
        try {
            assertEquals(ConflictLevel.STANDARD, sync.conflictPolicyFor(contract).level)
            assertEquals(ConflictLevel.ADVANCED, sync.conflictPolicyFor(richContract).level)

            sync.overrideContractConflictLevel(contract, ConflictLevel.ENHANCED)
            assertEquals(ConflictLevel.ENHANCED, sync.conflictPolicyFor(contract).level)
            assertEquals(ConflictLevel.ADVANCED, sync.conflictPolicyFor(richContract).level)

            sync.selectConflictLevel(ConflictLevel.MINIMAL)
            // App default changes, contract overrides stay in force.
            assertEquals(ConflictLevel.ENHANCED, sync.conflictPolicyFor(contract).level)
            assertEquals(ConflictLevel.ADVANCED, sync.conflictPolicyFor(richContract).level)

            sync.publish(atenaId = "plain", contract = contract, data = text("plain"), scheduleSync = false)
            sync.publish(atenaId = "rich", contract = richContract, data = text("rich"), scheduleSync = false)
            assertEquals(ConflictLevel.ENHANCED, sync.conflictState(atenaId = "plain")!!.policy.level)
            assertEquals(ConflictLevel.ADVANCED, sync.conflictState(atenaId = "rich")!!.policy.level)
            assertEquals(ConflictLevel.ENHANCED, sync.conflictPolicyFor(contract).level)
        } finally {
            sync.close()
        }
    }

    // 13. Migração de nível/política sem permitir que dispositivo desatualizado destrua versões.
    @Test
    fun policyMigrationKeepsStricterGuaranteesOnOutdatedDevice() {
        val a = streams("dev-a", level = ConflictLevel.STANDARD, policyVersion = 2)
        val b = streams("dev-b", level = ConflictLevel.MINIMAL, policyVersion = 1)
        // Baseline is authored by the outdated device (policy v1).
        edit(b, "dev-b", text("base"), 1_000L)
        assertTrue(replicate(b, a))

        edit(a, "dev-a", text("new-policy-a"), 2_000L)
        edit(b, "dev-b", text("old-policy-b"), 1_500L)

        // A (newer policy) resolves and preserves the losing version.
        assertTrue(replicate(b, a))
        assertTrue(a.lastResult(app, item) is ConflictResolutionResult.ConflictPreserved)

        // B (outdated MINIMAL v1) receives the newer-policy document: it must
        // raise its effective policy and keep the preserved versions.
        assertTrue(replicate(a, b))
        val migrated = b.conflictState(app, item)!!
        assertEquals(ConflictLevel.STANDARD, migrated.policy.level)
        assertEquals(2, migrated.policy.policyVersion)
        assertTrue(migrated.preserved.any { textOf(it.value) == "old-policy-b" })

        // A local edit on the outdated device must not downgrade history.
        edit(b, "dev-b", text("old-device-edit"), 4_000L)
        val afterEdit = b.conflictState(app, item)!!
        assertTrue(afterEdit.preserved.any { textOf(it.value) == "old-policy-b" })
        assertEquals(ConflictLevel.STANDARD, afterEdit.policy.level)
    }

    // 14. Falhas de persistência não confirmam nem corrompem o estado.
    @Test
    fun persistenceFailureLeavesStreamUntouchedAndCanRetry() {
        val failing = FailingConflictStore(InMemoryConflictStore())
        val b = streams("dev-b", level = ConflictLevel.ADVANCED, conflictStore = failing)
        edit(b, "dev-b", text("base"), 1_000L)
        val beforeRevision = b.read(app, item)!!.revision
        val beforeState = b.conflictState(app, item)!!

        failing.failSaves = true
        val failed = edit(b, "dev-b", text("must-not-persist"), 2_000L)
        assertTrue(failed is ConflictResolutionResult.Failed)
        assertTrue((failed as ConflictResolutionResult.Failed).persistence)
        assertEquals("base", textOf(active(b)))
        assertEquals(beforeRevision, b.read(app, item)!!.revision)
        assertEquals(beforeState.active.versionId, b.conflictState(app, item)!!.active.versionId)

        failing.failSaves = false
        val retried = edit(b, "dev-b", text("after-recovery"), 3_000L)
        assertTrue(retried is ConflictResolutionResult.Applied)
        assertEquals("after-recovery", textOf(active(b)))
    }

    @Test
    fun persistenceFailureDuringRemoteResolutionDoesNotApplyPartialState() {
        val failing = FailingConflictStore(InMemoryConflictStore())
        val a = streams("dev-a", level = ConflictLevel.STANDARD)
        val b = streams("dev-b", level = ConflictLevel.STANDARD, conflictStore = failing)
        bootstrap(a, b)
        edit(a, "dev-a", text("remote-a"), 2_000L)
        edit(b, "dev-b", text("local-b"), 1_500L)
        val remote = a.read(app, item)!!
        val before = b.conflictState(app, item)!!

        failing.failSaves = true
        assertFalse(b.applyRemote(remote))
        val failed = b.lastResult(app, item)
        assertTrue(failed is ConflictResolutionResult.Failed)
        assertTrue((failed as ConflictResolutionResult.Failed).persistence)
        assertEquals("local-b", textOf(active(b)))
        assertEquals(before.active.versionId, b.conflictState(app, item)!!.active.versionId)

        failing.failSaves = false
        assertTrue(b.applyRemote(remote))
        val resolved = b.lastResult(app, item)
        assertTrue(resolved is ConflictResolutionResult.ConflictPreserved)
        assertEquals("remote-a", textOf(active(b)))
        assertTrue(
            (resolved as ConflictResolutionResult.ConflictPreserved)
                .preservedVersions.any { textOf(it.value) == "local-b" }
        )
    }

    // 15. Conteúdo criptografado passando pelo Hub (sem texto claro no servidor).
    @Test
    fun encryptedEnvelopePassesThroughHubWithoutPlaintext() = runBlocking {
        val key = ByteArray(32) { 7 }
        val cipher = AesGcmConflictCipher(key, id = "test-aes-gcm")
        val wrongCipher = AesGcmConflictCipher(ByteArray(32) { 9 }, id = "test-aes-gcm")
        val wifi = NetworkFacts(interfaceName = "wlan0", wifi = true)
        val fast = RuntimeConfig(
            requestDebounceMs = 5,
            idleReturnMs = 10,
            reconcileIntervalMs = 0,
            backoffBaseMs = 60_000,
            backoffCapMs = 60_000
        )
        TestSyncServer().start().use { server ->
            fun config(deviceId: String) = AtenaSyncConfig(
                appId = app,
                deviceId = deviceId,
                enabledModes = setOf(SyncMode.HUB),
                networkPolicy = NetworkPolicy.WIFI_ONLY,
                runtime = fast,
                hubBaseUrl = server.baseUrl,
                hubToken = server.token,
                conflict = ConflictConfig(
                    defaultLevel = ConflictLevel.STANDARD,
                    cipher = cipher
                )
            )
            val a = AtenaSync(
                config = config("dev-a"),
                baseStore = FileStreamStore(tempDir("enc-a")),
                networkFacts = NetworkFactsProvider { wifi }
            )
            val b = AtenaSync(
                config = config("dev-b"),
                baseStore = FileStreamStore(tempDir("enc-b")),
                networkFacts = NetworkFactsProvider { wifi }
            )
            try {
                a.start()
                b.start()
                a.publish(
                    atenaId = item,
                    contract = contract,
                    data = text("secret-one"),
                    scheduleSync = false
                )
                repeat(2) {
                    a.syncNow()
                    b.syncNow()
                }
                assertEquals(
                    "secret-one",
                    b.snapshot(atenaId = item)?.data?.jsonObject?.get("text")?.jsonPrimitive?.content
                )
                val storedPlain = server.store.read(app, item)!!.data.toString()
                assertTrue(storedPlain.contains(ConflictEnvelopeCodec.MARKER))
                assertFalse(storedPlain.contains("secret-one"))

                // Concurrent encrypted edits also converge through the Hub.
                a.publish(
                    atenaId = item,
                    contract = contract,
                    data = text("secret-a"),
                    scheduleSync = false
                )
                b.publish(
                    atenaId = item,
                    contract = contract,
                    data = text("secret-b"),
                    scheduleSync = false
                )
                repeat(6) {
                    a.syncNow()
                    b.syncNow()
                }
                val valueA = a.snapshot(atenaId = item)?.data
                val valueB = b.snapshot(atenaId = item)?.data
                assertNotNull(valueA)
                assertEquals(valueA, valueB)
                val storedConflict = server.store.read(app, item)!!.data.toString()
                assertTrue(storedConflict.contains(ConflictEnvelopeCodec.MARKER))
                assertTrue(storedConflict.contains("test-aes-gcm"))
                assertFalse(storedConflict.contains("secret-a"))
                assertFalse(storedConflict.contains("secret-b"))

                // A device without the key cannot read the payload and refuses it.
                val intruder = ConflictAwareStreams(
                    base = FileStreamStore(tempDir("enc-intruder")),
                    deviceId = "dev-intruder",
                    policies = {
                        ConflictConfig(
                            defaultLevel = ConflictLevel.STANDARD,
                            cipher = wrongCipher
                        ).buildRegistry(app)
                    },
                    conflictStore = InMemoryConflictStore(),
                    cipher = wrongCipher
                )
                assertFalse(intruder.applyRemote(server.store.read(app, item)!!))
                val intruderResult = intruder.lastResult(app, item)
                assertTrue(intruderResult is ConflictResolutionResult.Failed)
                assertTrue((intruderResult as ConflictResolutionResult.Failed).reason.contains("decrypt"))
            } finally {
                a.close()
                b.close()
            }
        }
    }

    // 16. Convergência independente da ordem de chegada.
    @Test
    fun convergenceIsIndependentOfArrivalOrder() {
        fun runOrder(reverse: Boolean): Triple<JsonElement?, String, String> {
            val a = streams("dev-a", level = ConflictLevel.ENHANCED)
            val b = streams("dev-b", level = ConflictLevel.ENHANCED)
            val c = streams("dev-c", level = ConflictLevel.ENHANCED)
            bootstrap(
                a, b, c,
                data = fields("title" to "base", "body" to "base", "note" to "base")
            )
            edit(a, "dev-a", fields("title" to "A", "body" to "base", "note" to "base"), 1_100L)
            edit(b, "dev-b", fields("title" to "base", "body" to "B", "note" to "base"), 1_200L)
            edit(c, "dev-c", fields("title" to "base", "body" to "base", "note" to "C"), 1_300L)

            if (!reverse) {
                replicate(a, b)
                replicate(b, a)
                replicate(c, b)
                replicate(b, c)
                replicate(c, a)
                replicate(a, c)
            } else {
                replicate(c, b)
                replicate(b, c)
                replicate(a, b)
                replicate(b, a)
                replicate(a, c)
                replicate(c, a)
            }
            convergeAll(a, b, c)
            val state = c.conflictState(app, item)!!
            return Triple(active(c), state.active.versionId, state.active.clock.canonical())
        }

        val forward = runOrder(reverse = false)
        val reversed = runOrder(reverse = true)
        assertEquals(forward.first, reversed.first)
        assertEquals(forward.second, reversed.second)
        assertEquals(forward.third, reversed.third)
        val merged = forward.first?.jsonObject
        assertEquals("A", merged?.get("title")?.jsonPrimitive?.content)
        assertEquals("B", merged?.get("body")?.jsonPrimitive?.content)
        assertEquals("C", merged?.get("note")?.jsonPrimitive?.content)
    }

    @Test
    fun crdtAndCustomResolverWorkOnlyInAdvanced() {
        val setContract = "com.test.app/set@1"
        val a = streams(
            "dev-a",
            level = ConflictLevel.ADVANCED,
            contractLevels = mapOf(setContract to ConflictLevel.ADVANCED),
            crdt = mapOf(setContract to CrdtType.G_SET)
        )
        val b = streams(
            "dev-b",
            level = ConflictLevel.ADVANCED,
            contractLevels = mapOf(setContract to ConflictLevel.ADVANCED),
            crdt = mapOf(setContract to CrdtType.G_SET)
        )
        bootstrap(
            a, b,
            data = JsonArray(listOf(JsonPrimitive("base"))),
            contractId = setContract
        )
        edit(
            a, "dev-a",
            JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b"))),
            2_000L,
            contractId = setContract
        )
        edit(
            b, "dev-b",
            JsonArray(listOf(JsonPrimitive("b"), JsonPrimitive("c"))),
            2_100L,
            contractId = setContract
        )
        assertTrue(replicate(a, b))
        val result = b.lastResult(app, item)
        assertTrue(result is ConflictResolutionResult.AutoResolved, "expected CRDT merge, got $result")
        assertEquals(ResolutionMethod.CRDT, (result as ConflictResolutionResult.AutoResolved).method)
        val merged = (active(b) as JsonArray).map { it.jsonPrimitive.content }.toSet()
        assertEquals(setOf("a", "b", "c"), merged)
    }

    @Test
    fun customResolverRunsInAdvanced() {
        val resolver = object : ConflictResolver {
            override val name = "test-resolver"
            override fun resolve(context: ConflictContext): ResolverDecision =
                ResolverDecision.Resolved(text("custom-resolved"), "test")
        }
        val a = streams(
            "dev-a",
            level = ConflictLevel.ADVANCED,
            resolvers = mapOf(contract to resolver)
        )
        val b = streams(
            "dev-b",
            level = ConflictLevel.ADVANCED,
            resolvers = mapOf(contract to resolver)
        )
        bootstrap(a, b)
        edit(a, "dev-a", text("a"), 2_000L)
        edit(b, "dev-b", text("b"), 2_100L)
        assertTrue(replicate(a, b))
        val result = b.lastResult(app, item)
        assertTrue(result is ConflictResolutionResult.AutoResolved, "expected custom resolution, got $result")
        assertEquals(ResolutionMethod.CUSTOM, (result as ConflictResolutionResult.AutoResolved).method)
        assertEquals("custom-resolved", textOf(active(b)))
        assertEquals("custom:test-resolver", b.conflictState(app, item)!!.resolvedBy)
    }

    private class FailingConflictStore(private val delegate: ConflictStore) : ConflictStore {
        @Volatile
        var failSaves: Boolean = false

        override fun load(appId: String, atenaId: String): ConflictRecord? =
            delegate.load(appId, atenaId)

        override fun save(appId: String, atenaId: String, record: ConflictRecord) {
            if (failSaves) throw ConflictPersistenceException("simulated disk failure")
            delegate.save(appId, atenaId, record)
        }

        override fun delete(appId: String, atenaId: String) = delegate.delete(appId, atenaId)

        override fun list(): List<ConflictRecord> = delegate.list()
    }
}
