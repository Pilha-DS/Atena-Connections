/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Configures event coalescing, idle return and safety reconciliation. */
data class RuntimeConfig(
    /** Coalesces bursts of app changes into one round. */
    val requestDebounceMs: Long = 250L,
    /** ACTIVE → STANDBY after this much quiet time. */
    val idleReturnMs: Long = 1_500L,
    /** Lightweight fallback reconciliation while STANDBY; 0 disables it. */
    val reconcileIntervalMs: Long = 60_000L,
    /** First retry delay after a WAITING/error result. */
    val backoffBaseMs: Long = 5_000L,
    val backoffCapMs: Long = 120_000L
)

data class ProcessResult(
    /** A round actually ran. */
    val executed: Boolean = true,
    /** Data changed (local or remote), used for diagnostics. */
    val changed: Boolean = false,
    /** Another round is needed right away (e.g. after publishing). */
    val more: Boolean = false,
    /** Work remains pending but a condition blocks it. */
    val waitingReason: String? = null,
    val error: String? = null,
    /** Caller wants a retry scheduled after backoff. */
    val retryable: Boolean = false
)

/**
 * Single event-driven scheduler shared by the SDK, embedded runtime and
 * clients. It replaces fixed high-frequency polling loops:
 *
 *  - local changes, peer requests, network changes and manual requests
 *    coalesce into one debounced ACTIVE round;
 *  - between rounds the component stays in STANDBY (availability only);
 *  - blocked work goes to WAITING and is retried by event or exponential
 *    backoff, keeping the latest pending trigger instead of accumulating;
 *  - an optional lightweight reconciliation only runs while STANDBY.
 */
class EventDrivenCoordinator(
    private val scope: CoroutineScope,
    private val config: RuntimeConfig = RuntimeConfig(),
    private val processor: suspend (ActivationReason) -> ProcessResult
) {
    private val _state = MutableStateFlow(OperationalState.STOPPED)
    val state: StateFlow<OperationalState> = _state.asStateFlow()

    private val _status = MutableStateFlow(ComponentStatus())
    val status: StateFlow<ComponentStatus> = _status.asStateFlow()

    private val triggers = Channel<ActivationReason>(Channel.UNLIMITED)
    private val runMutex = Mutex()
    private var workerJob: Job? = null
    private var debounceJob: Job? = null
    private var retryJob: Job? = null
    private var idleJob: Job? = null
    private var reconcileJob: Job? = null

    @Volatile
    private var started = false

    @Volatile
    private var pendingReason: ActivationReason? = null

    @Volatile
    private var consecutiveFailures = 0

    val isRunning: Boolean get() = started

    fun start() {
        if (started) return
        started = true
        transition(OperationalState.STANDBY, "started")
        scheduleReconcile()
        workerJob = scope.launch {
            for (reason in triggers) {
                drainPending(reason)
            }
        }
    }

    fun stop() {
        if (!started) {
            transition(OperationalState.STOPPED, "stopped")
            return
        }
        started = false
        pendingReason = null
        debounceJob?.cancel()
        retryJob?.cancel()
        idleJob?.cancel()
        reconcileJob?.cancel()
        workerJob?.cancel()
        workerJob = null
        transition(OperationalState.STOPPED, "stopped")
    }

    /**
     * Signals that something happened. Events are conflated: a burst keeps
     * the latest reason and produces one round. Manual requests bypass the
     * debounce so the user gets immediate feedback.
     */
    fun trigger(reason: ActivationReason) {
        if (!started) return
        pendingReason = reason
        if (reason == ActivationReason.MANUAL_REQUEST || reason == ActivationReason.PEER_REQUEST) {
            debounceJob?.cancel()
            retryJob?.cancel()
            debounceJob = null
            if (_state.value != OperationalState.ACTIVE) {
                transition(OperationalState.ACTIVE, reason.id)
            }
            offer(reason)
            return
        }
        if (_state.value == OperationalState.ACTIVE) {
            // The running round will check pendingReason at the end.
            return
        }
        if (debounceJob?.isActive == true) return
        debounceJob = scope.launch {
            delay(config.requestDebounceMs.coerceAtLeast(0L))
            if (!started) return@launch
            retryJob?.cancel()
            retryJob = null
            idleJob?.cancel()
            idleJob = null
            transition(OperationalState.ACTIVE, pendingReason?.id ?: reason.id)
            offer(pendingReason ?: reason)
        }
    }

    /** Network came back or OS lifted a restriction: retry immediately. */
    fun notifyNetworkAvailable() {
        if (!started) return
        retryJob?.cancel()
        retryJob = null
        transition(OperationalState.STANDBY, "network_available")
        trigger(ActivationReason.NETWORK_AVAILABLE)
    }

    /** Runs a round immediately and suspends until it finishes. */
    suspend fun runNow(reason: ActivationReason = ActivationReason.MANUAL_REQUEST): ProcessResult? {
        if (!started) return null
        // Manual rounds bypass and cover any debounced trigger waiting.
        pendingReason = null
        debounceJob?.cancel()
        retryJob?.cancel()
        idleJob?.cancel()
        transition(OperationalState.ACTIVE, reason.id)
        val result = runMutex.withLock {
            executeOnce(reason)
        }
        // If an event arrived while the manual round was running, re-offer it
        // instead of dropping it or leaving a stale pending reason behind.
        val pending = pendingReason
        if (pending != null && started) {
            pendingReason = null
            if (state.value == OperationalState.STANDBY) trigger(pending) else offer(pending)
        }
        return result
    }

    fun updateStatus(transform: (ComponentStatus) -> ComponentStatus) {
        _status.value = transform(_status.value)
    }

    private fun offer(reason: ActivationReason) {
        val result = triggers.trySend(reason)
        if (result.isFailure && started) {
            // Channel only closes on stop.
        }
    }

    private suspend fun drainPending(first: ActivationReason) {
        var reason: ActivationReason? = first
        var guard = 0
        while (reason != null && started && guard < 4) {
            guard++
            val pending = reason
            pendingReason = null
            val result = runMutex.withLock { executeOnce(pending) }
            if (result.more && started) {
                reason = ActivationReason.APP_CHANGE
                pendingReason = reason
                delay(25L)
            } else {
                reason = pendingReason
                if (reason != null) {
                    delay(config.requestDebounceMs.coerceAtLeast(0L))
                }
            }
        }
    }

    private suspend fun executeOnce(reason: ActivationReason): ProcessResult {
        transition(OperationalState.ACTIVE, reason.id)
        val result = try {
            processor(reason)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            ProcessResult(
                executed = true,
                error = error.message ?: error::class.java.simpleName,
                retryable = true
            )
        }

        val now = System.currentTimeMillis()
        _status.value = _status.value.copy(
            lastActivationReason = reason.id,
            lastError = result.error ?: result.waitingReason,
            lastSyncAt = if (result.executed) now else _status.value.lastSyncAt
        )

        if (!started) {
            transition(OperationalState.STOPPED, "stopped")
            return result
        }

        if (result.waitingReason != null || result.error != null || result.retryable) {
            consecutiveFailures = (consecutiveFailures + 1).coerceAtMost(8)
            transition(OperationalState.WAITING, result.waitingReason ?: result.error ?: reason.id)
            val delayMs = backoffMs(consecutiveFailures)
            scheduleRetry(delayMs)
        } else if (result.more) {
            consecutiveFailures = 0
            transition(OperationalState.ACTIVE, reason.id)
        } else {
            consecutiveFailures = 0
            transition(OperationalState.STANDBY, "idle")
            scheduleIdleReturn()
        }
        return result
    }

    private fun scheduleRetry(delayMs: Long) {
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(delayMs)
            if (!started) return@launch
            trigger(ActivationReason.CONNECTION_RECOVERED)
        }
    }

    private fun scheduleIdleReturn() {
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(config.idleReturnMs.coerceAtLeast(0L))
            if (!started) return@launch
            if (_state.value == OperationalState.STANDBY && pendingReason == null) {
                scheduleReconcile()
            }
        }
    }

    private fun scheduleReconcile() {
        if (config.reconcileIntervalMs <= 0L) return
        reconcileJob?.cancel()
        reconcileJob = scope.launch {
            while (started) {
                delay(config.reconcileIntervalMs)
                if (!started) break
                // Safety reconciliation is a light trigger, not a heavy
                // process: only fires when the component is idle in STANDBY.
                if (_state.value == OperationalState.STANDBY &&
                    pendingReason == null &&
                    workerJob?.isActive == true
                ) {
                    trigger(ActivationReason.PERIODIC_RECONCILE)
                    break
                }
            }
        }
    }

    private fun backoffMs(failures: Int): Long {
        var delay = config.backoffBaseMs
        repeat((failures - 1).coerceIn(0, 8)) {
            delay = (delay * 2).coerceAtMost(config.backoffCapMs)
        }
        return delay.coerceAtMost(config.backoffCapMs)
    }

    private fun transition(to: OperationalState, reason: String) {
        val previous = _state.value
        if (previous == to) return
        _state.value = to
        _status.value = _status.value.copy(
            state = to.name,
            transitionCount = _status.value.transitionCount + 1
        )
    }
}
