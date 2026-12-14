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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EventDrivenCoordinatorTest {

    private suspend fun awaitUntil(timeoutMs: Long = 2_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("condition not met within ${timeoutMs}ms")
            delay(5L)
        }
    }

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Test
    fun burstOfChangesIsCoalescedIntoOneDebouncedRoundAndIdleHasNoPolling() = runBlocking {
        val scope = scope()
        val calls = AtomicInteger()
        val reasons = CopyOnWriteArrayList<ActivationReason>()
        val coordinator = EventDrivenCoordinator(
            scope = scope,
            config = RuntimeConfig(
                requestDebounceMs = 40L,
                idleReturnMs = 20L,
                reconcileIntervalMs = 0L,
                backoffBaseMs = 60_000L,
                backoffCapMs = 60_000L
            )
        ) { reason ->
            calls.incrementAndGet()
            reasons += reason
            ProcessResult(executed = true, changed = true)
        }
        try {
            coordinator.start()
            assertEquals(OperationalState.STANDBY, coordinator.state.value)
            repeat(8) { coordinator.trigger(ActivationReason.APP_CHANGE) }
            awaitUntil { calls.get() == 1 }
            awaitUntil { coordinator.state.value == OperationalState.STANDBY }

            // While idle in STANDBY there is no periodic high-frequency loop.
            delay(150L)
            assertEquals(1, calls.get())
            assertEquals(listOf(ActivationReason.APP_CHANGE), reasons)
            assertTrue(coordinator.status.value.transitionCount >= 3)
        } finally {
            coordinator.stop()
            scope.cancel()
        }
    }

    @Test
    fun manualRequestRunsImmediatelyAndReturnsToStandby() = runBlocking {
        val scope = scope()
        val reasons = CopyOnWriteArrayList<ActivationReason>()
        val coordinator = EventDrivenCoordinator(
            scope = scope,
            config = RuntimeConfig(requestDebounceMs = 5_000L, reconcileIntervalMs = 0L)
        ) { reason ->
            reasons += reason
            ProcessResult(executed = true, changed = true)
        }
        try {
            coordinator.start()
            val result = coordinator.runNow(ActivationReason.MANUAL_REQUEST)
            assertEquals(true, result?.executed)
            assertEquals(listOf(ActivationReason.MANUAL_REQUEST), reasons)
            assertEquals(OperationalState.STANDBY, coordinator.state.value)
        } finally {
            coordinator.stop()
            scope.cancel()
        }
    }

    @Test
    fun blockedRoundEntersWaitingAndRetriesWithBackoff() = runBlocking {
        val scope = scope()
        val calls = AtomicInteger()
        val reasons = CopyOnWriteArrayList<ActivationReason>()
        val coordinator = EventDrivenCoordinator(
            scope = scope,
            config = RuntimeConfig(
                requestDebounceMs = 10L,
                idleReturnMs = 20L,
                reconcileIntervalMs = 0L,
                backoffBaseMs = 60L,
                backoffCapMs = 120L
            )
        ) { reason ->
            reasons += reason
            if (calls.incrementAndGet() == 1) {
                ProcessResult(executed = false, waitingReason = "mobile_data_disabled", retryable = true)
            } else {
                ProcessResult(executed = true, changed = true)
            }
        }
        try {
            coordinator.start()
            coordinator.trigger(ActivationReason.APP_CHANGE)
            awaitUntil { coordinator.state.value == OperationalState.WAITING }
            assertEquals("mobile_data_disabled", coordinator.status.value.lastError)

            // Exponential backoff schedules a lightweight retry event; the
            // second round succeeds and returns to STANDBY.
            awaitUntil { calls.get() >= 2 }
            awaitUntil { coordinator.state.value == OperationalState.STANDBY }
            assertEquals(ActivationReason.APP_CHANGE, reasons[0])
            assertEquals(ActivationReason.CONNECTION_RECOVERED, reasons[1])
        } finally {
            coordinator.stop()
            scope.cancel()
        }
    }

    @Test
    fun stopCancelsWorkersAndIgnoresFurtherEvents() = runBlocking {
        val scope = scope()
        val calls = AtomicInteger()
        val coordinator = EventDrivenCoordinator(
            scope = scope,
            config = RuntimeConfig(requestDebounceMs = 5L, reconcileIntervalMs = 0L)
        ) {
            calls.incrementAndGet()
            ProcessResult(executed = true)
        }
        try {
            coordinator.start()
            coordinator.stop()
            assertEquals(OperationalState.STOPPED, coordinator.state.value)
            coordinator.trigger(ActivationReason.APP_CHANGE)
            delay(50L)
            assertEquals(0, calls.get())
            assertEquals(false, coordinator.isRunning)
        } finally {
            scope.cancel()
        }
    }
}
