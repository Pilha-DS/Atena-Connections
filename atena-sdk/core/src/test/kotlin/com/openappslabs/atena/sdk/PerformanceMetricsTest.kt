/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk

import com.openappslabs.atena.sdk.state.ActivationReason
import com.openappslabs.atena.sdk.state.EventDrivenCoordinator
import com.openappslabs.atena.sdk.state.OperationalState
import com.openappslabs.atena.sdk.state.ProcessResult
import com.openappslabs.atena.sdk.state.RuntimeConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Lightweight idle-overhead check for the event-driven scheduler. It is not a
 * load benchmark; it records the observable idle cost that replaces fixed
 * polling loops: zero processor rounds while idle and negligible CPU time.
 */
class PerformanceMetricsTest {

    @Test
    fun burstCollapsesToOneRoundAndIdleIsSilent() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val calls = AtomicInteger()
        val coordinator = EventDrivenCoordinator(
            scope = scope,
            config = RuntimeConfig(
                requestDebounceMs = 250L,
                idleReturnMs = 1_500L,
                reconcileIntervalMs = 60_000L
            )
        ) {
            calls.incrementAndGet()
            ProcessResult(executed = true, changed = true)
        }
        val threads = ManagementFactory.getThreadMXBean()
        try {
            coordinator.start()
            val heapBefore = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
            val startedAt = System.nanoTime()
            repeat(1_000) { coordinator.trigger(ActivationReason.APP_CHANGE) }
            val deadline = System.nanoTime() + 5_000_000_000L
            while (calls.get() < 1 && System.nanoTime() < deadline) delay(5L)
            val firstRoundMs = (System.nanoTime() - startedAt) / 1_000_000L
            assertEquals(1, calls.get(), "a 1000-event burst must collapse into one round")
            assertTrue(firstRoundMs >= 200L, "debounce should coalesce before the first round")
            assertTrue(firstRoundMs < 2_000L, "debounced first round should run promptly")

            while (coordinator.state.value != OperationalState.STANDBY) delay(5L)
            val cpuBefore = threads.currentThreadCpuTime
            delay(1_000L)
            val idleCpuMs = (threads.currentThreadCpuTime - cpuBefore) / 1_000_000L
            val heapAfter = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
            assertEquals(1, calls.get(), "idle STANDBY must not trigger extra rounds")
            assertTrue(idleCpuMs < 500L, "idle coordinator should consume negligible CPU")

            println(
                "METRICS first_round_ms=$firstRoundMs idle_rounds_in_1s=${calls.get() - 1} " +
                    "idle_cpu_ms=$idleCpuMs heap_before_bytes=$heapBefore heap_after_bytes=$heapAfter " +
                    "heap_delta_bytes=${heapAfter - heapBefore}"
            )
        } finally {
            coordinator.stop()
            scope.cancel()
        }
    }
}
