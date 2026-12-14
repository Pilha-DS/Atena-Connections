/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.engine

import com.openappslabs.atena.sdk.model.AppStreamDto
import com.openappslabs.atena.sdk.model.AppStreamPushRequest
import com.openappslabs.atena.sdk.state.ActivationReason
import com.openappslabs.atena.sdk.state.EventDrivenCoordinator
import com.openappslabs.atena.sdk.state.ProcessResult
import com.openappslabs.atena.sdk.state.RuntimeConfig
import com.openappslabs.atena.sdk.store.AppStreams
import com.openappslabs.atena.sdk.store.PushOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement

/** Last outcome of one method, shown in the app's settings. */
data class MethodState(
    val mode: SyncMode,
    val lastSyncAt: Long = 0L,
    val lastChanges: Int = 0,
    val ok: Boolean = false,
    val lastError: String? = null
)

/** What the app observes; the UI only reads this. */
data class AtenaSyncState(
    val running: Boolean = false,
    val syncing: Boolean = false,
    val lastSyncAt: Long = 0L,
    val lastChanges: Int = 0,
    val lastError: String? = null,
    val methods: Map<SyncMode, MethodState> = emptyMap()
)

/** One stream moved by one method, for a history list. */
data class SyncEvent(
    val mode: SyncMode,
    val appId: String,
    val atenaId: String,
    val pushed: Boolean
)

/**
 * Legacy low-level engine kept for compatibility. New apps should use the
 * [com.openappslabs.atena.sdk.AtenaSync] facade.
 *
 * It owns the local replica and a set of [SyncMethod]s. Method selection is
 * delegated to the shared [SyncMethodSelector] (AUTO prefers SERVICE and
 * suppresses duplicate work; MANUAL follows the developer's order) and
 * activation is event-driven through [EventDrivenCoordinator]: no periodic
 * full-sync loop runs while the app is idle.
 *
 * Sync passes only copy clocks between replicas; [publish] is the single place
 * that creates a new app clock, and it is called only when the user (or the
 * app's own job) really changed the data. That split is the anti-loop rule:
 * combining embedded, service and hub cannot make the replicas bounce updates
 * forever.
 */
class AtenaSyncEngine(
    private val local: AppStreams,
    private val methods: Map<SyncMode, SyncMethod>,
    private val deviceId: String,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    /**
     * Optional reconciliation interval while idle. It is not a polling loop:
     * the round only runs while the coordinator is in STANDBY.
     */
    intervalMs: Long = DEFAULT_INTERVAL_MS,
    private val onEvent: ((SyncEvent) -> Unit)? = null,
    private val selectionPolicy: SelectionPolicy = SelectionPolicy.AUTO,
    private val manualOrder: List<SyncMode> = SyncMethodSelector.DEFAULT_AUTO_ORDER,
    runtimeConfig: RuntimeConfig = RuntimeConfig(
        reconcileIntervalMs = intervalMs.coerceAtLeast(0L)
    )
) {

    private val mutex = Mutex()
    private val selector = SyncMethodSelector()
    private val _state = MutableStateFlow(AtenaSyncState(methods = methods.keys.associateWith { MethodState(it) }))

    @Volatile
    private var lastMethodPlanValue: SyncMethodPlan? = null

    @Volatile
    private var lastRoundChanges: Int = 0

    private val coordinator = EventDrivenCoordinator(scope, runtimeConfig) { reason ->
        executeRound(reason)
    }

    val state: StateFlow<AtenaSyncState> = _state.asStateFlow()

    /** Modes this engine was built with. Empty means "not configured yet". */
    val activeModes: Set<SyncMode> get() = methods.keys

    val store: AppStreams get() = local

    /** Selection decision of the last round (method, effective modes, reason). */
    val lastMethodPlan: SyncMethodPlan? get() = lastMethodPlanValue

    /**
     * Lane decision of the last pass, when the app runs its own peer
     * replication. The sync screen shows the chosen lane and, when no lane
     * wins, the reason (blocked, in backoff, not eligible).
     */
    val lastTransportPlan: com.openappslabs.atena.sdk.selection.TransportPlan?
        get() = methods.values.firstNotNullOfOrNull { it.lastPlan }

    /**
     * Starts the event-driven scheduler in STANDBY. It does not run a full
     * sync by itself; [publish], [notifyChange] and [syncNow] activate a
     * round, and an optional light reconciliation may run while idle.
     */
    fun start() {
        _state.update { it.copy(running = true) }
        if (!coordinator.isRunning) coordinator.start()
    }

    fun stop() {
        coordinator.stop()
        _state.update { it.copy(running = false, syncing = false) }
    }

    /** Signals local state changed and schedules a debounced round. */
    fun notifyChange(reason: ActivationReason = ActivationReason.APP_CHANGE) {
        if (!coordinator.isRunning) start()
        coordinator.trigger(reason)
    }

    /** Signals that a peer sent a request while embedded replication is active. */
    fun notifyPeerRequest() = notifyChange(ActivationReason.PEER_REQUEST)

    /** Runs one on-demand round immediately, bypassing debounce. */
    suspend fun syncNow(): Int {
        if (!coordinator.isRunning) coordinator.start()
        coordinator.runNow(ActivationReason.MANUAL_REQUEST)
        return lastRoundChanges
    }

    /**
     * Records a **local write** and then converges.
     *
     * The clock is `max(now, previous + 1)`, so two edits in the same
     * millisecond still win in order, and a pull can never produce a clock
     * that looks like a new local edit.
     */
    suspend fun publish(
        appId: String,
        atenaId: String,
        contract: String,
        data: JsonElement,
        syncNow: Boolean = true
    ): PushOutcome {
        val current = local.read(appId, atenaId)
        val updatedAt = maxOf(System.currentTimeMillis(), (current?.updatedAt ?: 0L) + 1L)
        val outcome = local.push(
            appId,
            atenaId,
            AppStreamPushRequest(
                contract = contract,
                updatedAt = updatedAt,
                originDeviceId = deviceId,
                data = data
            )
        )
        if (outcome is PushOutcome.Applied && syncNow) syncNow()
        return outcome
    }

    /** A real deletion, with the same clock rule as [publish]. */
    suspend fun remove(appId: String, atenaId: String, syncNow: Boolean = true): AppStreamDto? {
        val current = local.read(appId, atenaId) ?: return null
        val version = maxOf(System.currentTimeMillis(), current.updatedAt + 1L)
        val removed = local.delete(appId, atenaId, version)
        if (removed != null && syncNow) syncNow()
        return removed
    }

    fun snapshot(appId: String, atenaId: String): AppStreamDto? = local.read(appId, atenaId)

    fun postEvent(event: SyncEvent) {
        onEvent?.invoke(event)
    }

    fun close() {
        stop()
        methods.values.forEach { runCatching { it.close() } }
        scope.cancel()
    }

    private suspend fun executeRound(reason: ActivationReason): ProcessResult = mutex.withLock {
        if (methods.isEmpty()) {
            val message = "no sync method enabled"
            _state.update { it.copy(syncing = false, lastError = message) }
            lastRoundChanges = 0
            return@withLock ProcessResult(executed = false, error = message, retryable = false)
        }

        _state.update { it.copy(syncing = true) }
        try {
            val now = System.currentTimeMillis()
            val perMode = mutableMapOf<SyncMode, MethodState>()
            var total = 0
            var attempted = false
            var firstError: String? = null
            var attempts = 0
            val maxAttempts = methods.size + 1

            while (attempts < maxAttempts) {
                attempts++
                val plan = selector.plan(
                    policy = selectionPolicy,
                    candidates = candidates(),
                    manualOrder = manualOrder
                )
                lastMethodPlanValue = plan
                val modes = plan.effectiveModes
                if (modes.isEmpty()) break

                var fallbackNeeded = false
                for (mode in modes) {
                    val method = methods[mode]
                    if (method == null) {
                        selector.reportFailure(mode)
                        perMode[mode] = MethodState(
                            mode,
                            now,
                            0,
                            ok = false,
                            lastError = "not_configured"
                        )
                        continue
                    }
                    try {
                        val changes = method.converge()
                        total += changes
                        attempted = true
                        selector.reportSuccess(mode)
                        perMode[mode] = MethodState(mode, now, changes, ok = true)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        val message = error.message ?: error::class.java.simpleName ?: "sync failed"
                        if (firstError == null) firstError = message
                        attempted = true
                        selector.reportFailure(mode)
                        perMode[mode] = MethodState(mode, now, 0, ok = false, lastError = message)
                        // In AUTO, a failed SERVICE must immediately fall back
                        // to EMBEDDED/HUB instead of staying alone in the plan.
                        if (selectionPolicy == SelectionPolicy.AUTO && mode == SyncMode.SERVICE) {
                            fallbackNeeded = true
                        }
                    }
                }

                if (fallbackNeeded && selectionPolicy == SelectionPolicy.AUTO) continue
                break
            }

            val anyOk = perMode.values.any { it.ok }
            val roundError = if (anyOk) null else firstError
            val finishedAt = System.currentTimeMillis()
            lastRoundChanges = total
            _state.update { previous ->
                val merged = previous.methods.toMutableMap()
                merged.putAll(perMode)
                previous.copy(
                    syncing = false,
                    lastSyncAt = if (attempted) finishedAt else previous.lastSyncAt,
                    lastChanges = total,
                    lastError = roundError,
                    methods = merged
                )
            }
            if (roundError != null) {
                ProcessResult(executed = attempted, error = roundError, retryable = true)
            } else {
                ProcessResult(
                    executed = attempted,
                    changed = total > 0,
                    more = false
                )
            }
        } finally {
            _state.update { if (it.syncing) it.copy(syncing = false) else it }
        }
    }

    private fun candidates(): List<SyncMethodCandidate> = SyncMode.entries.map { mode ->
        val configured = mode in methods
        SyncMethodCandidate(
            mode = mode,
            configured = configured,
            authorized = configured,
            available = configured,
            healthy = configured,
            reason = if (configured) null else "not_configured"
        )
    }

    companion object {
        /**
         * Default idle reconciliation interval. It is a safety net while in
         * STANDBY, not a continuous sync loop.
         */
        const val DEFAULT_INTERVAL_MS = 60_000L
    }
}
