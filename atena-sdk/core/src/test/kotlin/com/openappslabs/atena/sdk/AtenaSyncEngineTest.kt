/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk

import com.openappslabs.atena.sdk.engine.AtenaSyncEngine
import com.openappslabs.atena.sdk.engine.SelectionPolicy
import com.openappslabs.atena.sdk.engine.SyncMethod
import com.openappslabs.atena.sdk.engine.SyncMode
import com.openappslabs.atena.sdk.state.RuntimeConfig
import com.openappslabs.atena.sdk.store.AppStreams
import com.openappslabs.atena.sdk.store.FileStreamStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AtenaSyncEngineTest {

    private fun store(): AppStreams =
        FileStreamStore(Files.createTempDirectory("atena-engine-store"))

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun fastRuntime() = RuntimeConfig(
        requestDebounceMs = 10L,
        idleReturnMs = 10L,
        reconcileIntervalMs = 0L,
        backoffBaseMs = 60_000L,
        backoffCapMs = 60_000L
    )

    private suspend fun awaitUntil(timeoutMs: Long = 2_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("condition not met within ${timeoutMs}ms")
            delay(5L)
        }
    }

    @Test
    fun autoPrioritizesServiceAndSuppressesDuplicateMethods() = runBlocking {
        val calls = CopyOnWriteArrayList<SyncMode>()
        val service = object : SyncMethod {
            override val mode = SyncMode.SERVICE
            override suspend fun converge(): Int {
                calls += SyncMode.SERVICE
                return 1
            }
        }
        val embedded = object : SyncMethod {
            override val mode = SyncMode.EMBEDDED
            override suspend fun converge(): Int {
                calls += SyncMode.EMBEDDED
                return 1
            }
        }
        val hub = object : SyncMethod {
            override val mode = SyncMode.HUB
            override suspend fun converge(): Int {
                calls += SyncMode.HUB
                return 1
            }
        }
        val scope = scope()
        val engine = AtenaSyncEngine(
            local = store(),
            methods = mapOf(
                SyncMode.SERVICE to service,
                SyncMode.EMBEDDED to embedded,
                SyncMode.HUB to hub
            ),
            deviceId = "dev-a",
            scope = scope,
            intervalMs = 0L,
            runtimeConfig = fastRuntime()
        )
        try {
            engine.start()
            assertEquals(1, engine.syncNow())
            assertEquals(listOf(SyncMode.SERVICE), calls)
            val plan = engine.lastMethodPlan
            assertNotNull(plan)
            assertEquals(SyncMode.SERVICE, plan.selected)
            assertEquals(listOf(SyncMode.SERVICE), plan.effectiveModes)
            assertEquals("service_preferred", plan.reason)
            assertTrue(engine.state.value.methods[SyncMode.SERVICE]?.ok == true)
            assertEquals(0, engine.state.value.methods[SyncMode.HUB]?.lastChanges)
        } finally {
            engine.close()
            scope.cancel()
        }
    }

    @Test
    fun autoFallsBackWhenServiceFailsAndRunsAvailableFallbacks() = runBlocking {
        val calls = CopyOnWriteArrayList<SyncMode>()
        val scope = scope()
        val engine = AtenaSyncEngine(
            local = store(),
            methods = mapOf(
                SyncMode.SERVICE to object : SyncMethod {
                    override val mode = SyncMode.SERVICE
                    override suspend fun converge(): Int {
                        calls += SyncMode.SERVICE
                        throw IllegalStateException("service unreachable")
                    }
                },
                SyncMode.EMBEDDED to object : SyncMethod {
                    override val mode = SyncMode.EMBEDDED
                    override suspend fun converge(): Int {
                        calls += SyncMode.EMBEDDED
                        return 2
                    }
                },
                SyncMode.HUB to object : SyncMethod {
                    override val mode = SyncMode.HUB
                    override suspend fun converge(): Int {
                        calls += SyncMode.HUB
                        return 3
                    }
                }
            ),
            deviceId = "dev-a",
            scope = scope,
            intervalMs = 0L,
            runtimeConfig = fastRuntime()
        )
        try {
            engine.start()
            assertEquals(5, engine.syncNow())
            assertEquals(listOf(SyncMode.SERVICE, SyncMode.EMBEDDED, SyncMode.HUB), calls)
            val plan = engine.lastMethodPlan
            assertNotNull(plan)
            assertEquals(SyncMode.EMBEDDED, plan.selected)
            assertEquals(listOf(SyncMode.EMBEDDED, SyncMode.HUB), plan.effectiveModes)
            val state = engine.state.value
            assertEquals(false, state.methods[SyncMode.SERVICE]?.ok)
            assertEquals("service unreachable", state.methods[SyncMode.SERVICE]?.lastError)
            assertTrue(state.methods[SyncMode.EMBEDDED]?.ok == true)
            assertTrue(state.methods[SyncMode.HUB]?.ok == true)
            assertNull(state.lastError)
        } finally {
            engine.close()
            scope.cancel()
        }
    }

    @Test
    fun manualPolicyRespectsConfiguredOrderAndSubset() = runBlocking {
        val calls = CopyOnWriteArrayList<SyncMode>()
        fun method(mode: SyncMode) = object : SyncMethod {
            override val mode = mode
            override suspend fun converge(): Int {
                calls += mode
                return 1
            }
        }
        val scope = scope()
        val engine = AtenaSyncEngine(
            local = store(),
            methods = mapOf(
                SyncMode.SERVICE to method(SyncMode.SERVICE),
                SyncMode.HUB to method(SyncMode.HUB)
            ),
            deviceId = "dev-a",
            scope = scope,
            intervalMs = 0L,
            selectionPolicy = SelectionPolicy.MANUAL,
            manualOrder = listOf(SyncMode.HUB, SyncMode.SERVICE),
            runtimeConfig = fastRuntime()
        )
        try {
            engine.start()
            assertEquals(2, engine.syncNow())
            assertEquals(listOf(SyncMode.HUB, SyncMode.SERVICE), calls)
            assertEquals(SyncMode.HUB, engine.lastMethodPlan?.selected)
            assertTrue(engine.lastMethodPlan?.reason?.startsWith("manual_order:") == true)
        } finally {
            engine.close()
            scope.cancel()
        }

        val subsetCalls = CopyOnWriteArrayList<SyncMode>()
        val subsetScope = scope()
        val subsetEngine = AtenaSyncEngine(
            local = store(),
            methods = mapOf(
                SyncMode.SERVICE to object : SyncMethod {
                    override val mode = SyncMode.SERVICE
                    override suspend fun converge(): Int {
                        subsetCalls += SyncMode.SERVICE
                        return 1
                    }
                },
                SyncMode.HUB to object : SyncMethod {
                    override val mode = SyncMode.HUB
                    override suspend fun converge(): Int {
                        subsetCalls += SyncMode.HUB
                        return 1
                    }
                }
            ),
            deviceId = "dev-a",
            scope = subsetScope,
            intervalMs = 0L,
            selectionPolicy = SelectionPolicy.MANUAL,
            manualOrder = listOf(SyncMode.HUB),
            runtimeConfig = fastRuntime()
        )
        try {
            subsetEngine.start()
            assertEquals(1, subsetEngine.syncNow())
            assertEquals(listOf(SyncMode.HUB), subsetCalls)
            assertEquals(listOf(SyncMode.HUB), subsetEngine.lastMethodPlan?.effectiveModes)
        } finally {
            subsetEngine.close()
            subsetScope.cancel()
        }
    }

    @Test
    fun idleEngineDoesNotRunSyncUntilAnEventArrives() = runBlocking {
        val calls = CopyOnWriteArrayList<SyncMode>()
        val service = object : SyncMethod {
            override val mode = SyncMode.SERVICE
            override suspend fun converge(): Int {
                calls += SyncMode.SERVICE
                return 0
            }
        }
        val scope = scope()
        val engine = AtenaSyncEngine(
            local = store(),
            methods = mapOf(SyncMode.SERVICE to service),
            deviceId = "dev-a",
            scope = scope,
            intervalMs = 0L,
            runtimeConfig = fastRuntime()
        )
        try {
            engine.start()
            delay(150L)
            assertTrue(calls.isEmpty(), "start() must stay in STANDBY without polling")
            assertNotNull(engine.state.value)

            engine.notifyChange()
            awaitUntil { calls.isNotEmpty() }
            assertEquals(1, calls.size)

            // publish() still triggers convergence on demand.
            engine.publish(
                appId = "com.openappslabs.jotter",
                atenaId = "notes",
                contract = "application/json@1",
                data = buildJsonObject { put("text", "changed") }
            )
            assertEquals(2, calls.size)
        } finally {
            engine.close()
            scope.cancel()
        }
    }

    @Test
    fun hubDirectWorksWithoutServiceConfigured() = runBlocking {
        var hubCalls = 0
        val scope = scope()
        val engine = AtenaSyncEngine(
            local = store(),
            methods = mapOf(
                SyncMode.HUB to object : SyncMethod {
                    override val mode = SyncMode.HUB
                    override suspend fun converge(): Int {
                        hubCalls++
                        return 4
                    }
                }
            ),
            deviceId = "dev-a",
            scope = scope,
            intervalMs = 0L,
            runtimeConfig = fastRuntime()
        )
        try {
            engine.start()
            assertEquals(4, engine.syncNow())
            assertEquals(1, hubCalls)
            assertEquals(SyncMode.HUB, engine.lastMethodPlan?.selected)
            assertEquals(listOf(SyncMode.HUB), engine.lastMethodPlan?.effectiveModes)
            assertFalse(engine.lastMethodPlan?.effectiveModes?.contains(SyncMode.SERVICE) == true)
        } finally {
            engine.close()
            scope.cancel()
        }
    }
}
