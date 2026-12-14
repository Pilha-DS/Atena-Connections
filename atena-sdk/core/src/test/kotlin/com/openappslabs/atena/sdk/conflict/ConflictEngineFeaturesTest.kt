/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.conflict

import com.openappslabs.atena.sdk.model.AppStreamPushRequest
import com.openappslabs.atena.sdk.store.FileStreamStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ConflictEngineFeaturesTest {

    private val app = "com.test.features"
    private val contract = "application/json@1"
    private val item = "item"

    private fun text(value: String) = buildJsonObject { put("text", value) }

    private fun tempDir() = Files.createTempDirectory("atena-features")

    private fun streams(
        dir: java.nio.file.Path = tempDir(),
        deviceId: String = "dev-a",
        level: ConflictLevel = ConflictLevel.STANDARD,
        policyVersion: Int = 1,
        retention: RetentionPolicy = RetentionPolicy(),
        allowManual: Boolean = true
    ): ConflictAwareStreams {
        val config = ConflictConfig(
            defaultLevel = level,
            policyVersion = policyVersion,
            retention = retention,
            allowManualResolution = allowManual
        )
        val base = FileStreamStore(dir)
        return ConflictAwareStreams(
            base = base,
            deviceId = deviceId,
            policies = { config.buildRegistry(app) },
            conflictStore = FileConflictStore(dir.resolve("conflicts"))
        )
    }

    private fun edit(
        target: ConflictAwareStreams,
        deviceId: String,
        data: JsonElement,
        updatedAt: Long,
        atenaId: String = item
    ): ConflictResolutionResult = target.pushResolved(
        app,
        atenaId,
        AppStreamPushRequest(
            contract = contract,
            updatedAt = updatedAt,
            originDeviceId = deviceId,
            data = data
        )
    )

    @Test
    fun policyPriorityIsContractThenAppThenStandard() {
        val appPolicy = ConflictPolicy(ConflictLevel.MINIMAL, policyVersion = 1)
        val contractPolicy = ConflictPolicy(ConflictLevel.ADVANCED, policyVersion = 1)
        val registry = ConflictConfig(
            defaultLevel = ConflictLevel.MINIMAL,
            contractLevels = mapOf(contract to ConflictLevel.ADVANCED)
        ).buildRegistry(app)
            .withContractPolicy("other.app", "other/contract@1", contractPolicy)

        assertEquals(ConflictLevel.ADVANCED, registry.policyFor(app, contract).level)
        // Explicit override for another app does not leak.
        assertEquals(ConflictLevel.ADVANCED, registry.policyFor("other.app", "other/contract@1").level)
        assertEquals(ConflictLevel.STANDARD, registry.policyFor("other.app", contract).level)
        // No configuration at all falls back to STANDARD (not the configured app default).
        assertEquals(ConflictLevel.STANDARD, registry.policyFor("unconfigured.app", contract).level)
        assertEquals(appPolicy.level, registry.policyFor(app, "unknown/contract@1").level)
    }

    @Test
    fun retentionBoundsHistory() {
        val a = streams(
            level = ConflictLevel.ENHANCED,
            retention = RetentionPolicy(maxHistoryVersions = 2)
        )
        repeat(10) { index ->
            edit(a, "dev-a", text("value-$index"), 1_000L + index)
        }
        val state = a.conflictState(app, item)!!
        assertTrue(state.history.size <= 2, "history must be bounded, got ${state.history.size}")
        assertEquals("value-9", state.active.value?.jsonObject?.get("text")?.jsonPrimitive?.content)
    }

    @Test
    fun manualPendingVersionsAreNeverDroppedByRetention() {
        val a = streams(level = ConflictLevel.ADVANCED, retention = RetentionPolicy(maxHistoryVersions = 0))
        val b = streams(level = ConflictLevel.ADVANCED, retention = RetentionPolicy(maxHistoryVersions = 0))
        edit(a, "dev-a", text("base"), 1_000L)
        assertTrue(b.applyRemote(a.read(app, item)!!))
        edit(a, "dev-a", text("a"), 2_000L)
        edit(b, "dev-b", text("b"), 1_500L)
        assertTrue(b.applyRemote(a.read(app, item)!!))
        val result = b.lastResult(app, item)
        assertTrue(result is ConflictResolutionResult.ManualResolutionRequired)
        val state = b.conflictState(app, item)!!
        assertTrue(state.pendingManual)
        assertTrue(state.preserved.size >= 2, "pending manual heads must survive zero retention")
        assertTrue(state.history.any { it.preservedReason == "manual" })
    }

    @Test
    fun legacyRawSnapshotWorksAndMigratesLazilyOnWrite() {
        val dir = tempDir()
        val plainBase = FileStreamStore(dir)
        plainBase.push(
            app,
            item,
            AppStreamPushRequest(
                contract = contract,
                updatedAt = 500L,
                originDeviceId = "legacy-device",
                data = text("legacy")
            )
        )
        val config = ConflictConfig(defaultLevel = ConflictLevel.STANDARD)
        val wrapped = ConflictAwareStreams(
            base = plainBase,
            deviceId = "dev-new",
            policies = { config.buildRegistry(app) },
            conflictStore = FileConflictStore(dir.resolve("conflicts"))
        )

        val snapshot = wrapped.resolvedStream(app, item)
        assertNotNull(snapshot)
        assertEquals("legacy", snapshot.data?.jsonObject?.get("text")?.jsonPrimitive?.content)
        assertFalse(ConflictEnvelopeCodec.isEnvelope(plainBase.read(app, item)!!.data))
        // Reading did not rewrite the legacy representation.
        assertEquals("legacy", plainBase.read(app, item)!!.data?.jsonObject?.get("text")?.jsonPrimitive?.content)

        val result = edit(wrapped, "dev-new", text("migrated"), 1_000L)
        assertTrue(result is ConflictResolutionResult.Applied)
        assertTrue(ConflictEnvelopeCodec.isEnvelope(plainBase.read(app, item)!!.data))
        assertEquals("migrated", wrapped.resolvedStream(app, item)?.data?.jsonObject?.get("text")?.jsonPrimitive?.content)
    }

    @Test
    fun pendingConflictDoesNotBlockIndependentStreams() {
        val a = streams(level = ConflictLevel.ADVANCED)
        val b = streams(level = ConflictLevel.ADVANCED)
        edit(a, "dev-a", text("base"), 1_000L, atenaId = "conflicted")
        assertTrue(b.applyRemote(a.read(app, "conflicted")!!))
        edit(a, "dev-a", text("a"), 2_000L, atenaId = "conflicted")
        edit(b, "dev-b", text("b"), 1_500L, atenaId = "conflicted")
        assertTrue(b.applyRemote(a.read(app, "conflicted")!!))
        assertTrue(b.lastResult(app, "conflicted") is ConflictResolutionResult.ManualResolutionRequired)

        // An unrelated stream still replicates normally.
        edit(a, "dev-a", text("independent"), 2_500L, atenaId = "independent")
        assertTrue(b.applyRemote(a.read(app, "independent")!!))
        assertEquals(
            "independent",
            b.resolvedStream(app, "independent")?.data?.jsonObject?.get("text")?.jsonPrimitive?.content
        )
        assertTrue(b.conflictState(app, "conflicted")!!.pendingManual)
    }

    @Test
    fun jsonMergeHandlesNestedObjectsAndConflictsOnArrays() {
        val base = buildJsonObject {
            put("profile", buildJsonObject { put("name", "base"); put("bio", "base") })
            put("tags", JsonArray(listOf(JsonPrimitive("x"))))
        }
        val left = buildJsonObject {
            put("profile", buildJsonObject { put("name", "left"); put("bio", "base") })
            put("tags", JsonArray(listOf(JsonPrimitive("x"))))
        }
        val right = buildJsonObject {
            put("profile", buildJsonObject { put("name", "base"); put("bio", "right") })
            put("tags", JsonArray(listOf(JsonPrimitive("x"))))
        }
        val merged = JsonMerge.threeWay(base, listOf(left, right))
        assertTrue(merged.conflicts.isEmpty(), "nested independent fields should merge: ${merged.conflicts}")
        assertEquals("left", merged.value?.jsonObject?.get("profile")?.jsonObject?.get("name")?.jsonPrimitive?.content)
        assertEquals("right", merged.value?.jsonObject?.get("profile")?.jsonObject?.get("bio")?.jsonPrimitive?.content)
        // Arrays are atomic, so different array values are a conflict at "tags".
        val conflictBase = buildJsonObject { put("tags", JsonArray(listOf(JsonPrimitive("base")))) }
        val conflictLeft = buildJsonObject { put("tags", JsonArray(listOf(JsonPrimitive("a")))) }
        val conflictRight = buildJsonObject { put("tags", JsonArray(listOf(JsonPrimitive("b")))) }
        val conflict = JsonMerge.threeWay(conflictBase, listOf(conflictLeft, conflictRight))
        assertTrue(conflict.conflicts.contains("tags"), "conflicts=${conflict.conflicts}")
        assertEquals(null, conflict.value)
    }

    @Test
    fun supportedCrdtMergersAreBoundedAndShapeChecked() {
        val counterA = buildJsonObject {
            put("increments", buildJsonObject { put("dev-a", 2); put("dev-b", 1) })
            put("decrements", buildJsonObject { put("dev-a", 0) })
        }
        val counterB = buildJsonObject {
            put("increments", buildJsonObject { put("dev-a", 1); put("dev-b", 3) })
            put("decrements", buildJsonObject { put("dev-a", 1) })
        }
        val mergedCounter = CrdtMerger.merge(CrdtType.PN_COUNTER, listOf(counterA, counterB))
        assertNotNull(mergedCounter)
        assertEquals(
            2,
            mergedCounter.jsonObject["increments"]?.jsonObject?.get("dev-a")?.jsonPrimitive?.content?.toInt()
        )
        assertEquals(
            3,
            mergedCounter.jsonObject["increments"]?.jsonObject?.get("dev-b")?.jsonPrimitive?.content?.toInt()
        )
        assertEquals(
            1,
            mergedCounter.jsonObject["decrements"]?.jsonObject?.get("dev-a")?.jsonPrimitive?.content?.toInt()
        )

        val setMerged = CrdtMerger.merge(
            CrdtType.G_SET,
            listOf(
                JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b"))),
                JsonArray(listOf(JsonPrimitive("b"), JsonPrimitive("c")))
            )
        )
        assertEquals(
            listOf("a", "b", "c"),
            (setMerged as JsonArray).map { it.jsonPrimitive.content }
        )

        val orA = buildJsonObject {
            put(
                "adds",
                JsonArray(
                    listOf(
                        buildJsonObject { put("tag", "1"); put("value", "one") },
                        buildJsonObject { put("tag", "2"); put("value", "two") }
                    )
                )
            )
            put("removedTags", JsonArray(emptyList()))
        }
        val orB = buildJsonObject {
            put(
                "adds",
                JsonArray(listOf(buildJsonObject { put("tag", "3"); put("value", "three") }))
            )
            put("removedTags", JsonArray(listOf(JsonPrimitive("1"))))
        }
        val orMerged = CrdtMerger.merge(CrdtType.OR_SET, listOf(orA, orB))
        assertNotNull(orMerged)
        val visible = CrdtMerger.orSetVisible(orMerged).map { it.jsonPrimitive.content }.toSet()
        assertEquals(setOf("two", "three"), visible)

        // Unsupported shapes fall back instead of inventing a merge.
        assertEquals(null, CrdtMerger.merge(CrdtType.G_SET, listOf(buildJsonObject { put("x", 1) })))
        assertEquals(null, CrdtMerger.merge(CrdtType.LWW_REGISTER, listOf(text("a"), text("b"))))
    }

    @Test
    fun resolveManualWithStaleConflictIdFailsSafely() {
        val a = streams(level = ConflictLevel.ADVANCED)
        val b = streams(level = ConflictLevel.ADVANCED)
        edit(a, "dev-a", text("base"), 1_000L)
        assertTrue(b.applyRemote(a.read(app, item)!!))
        edit(a, "dev-a", text("a"), 2_000L)
        edit(b, "dev-b", text("b"), 1_500L)
        assertTrue(b.applyRemote(a.read(app, item)!!))
        val conflictId = (b.lastResult(app, item) as ConflictResolutionResult.ManualResolutionRequired).conflictId
        val failed = b.resolveManually(app, item, text("late"), "stale")
        assertTrue(failed is ConflictResolutionResult.Failed)
        assertTrue(b.conflictState(app, item)!!.pendingManual)

        val ok = b.resolveManually(app, item, text("resolved"), conflictId)
        assertTrue(ok is ConflictResolutionResult.AutoResolved)
        assertFalse(b.conflictState(app, item)!!.pendingManual)
        assertEquals("resolved", b.resolvedStream(app, item)?.data?.jsonObject?.get("text")?.jsonPrimitive?.content)
    }
}
