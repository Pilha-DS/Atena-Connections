/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.engine

import com.openappslabs.atena.sdk.model.AppStreamDto
import com.openappslabs.atena.sdk.model.AppStreamPushRequest
import com.openappslabs.atena.sdk.store.AppStreams
import com.openappslabs.atena.sdk.store.PushOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
 * The facade every app uses.
 *
 * It owns the local replica and a set of [SyncMethod]s. Sync passes only copy
 * clocks between replicas; [publish] is the single place that creates a new
 * app clock, and it is called only when the user (or the app's own job) really
 * changed the data. That split is the anti-loop rule: combining embedded,
 * service and hub cannot make the replicas bounce updates forever.
 */
class AtenaSyncEngine(
    private val local: AppStreams,
    private val methods: Map<SyncMode, SyncMethod>,
    private val deviceId: String,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val intervalMs: Long = DEFAULT_INTERVAL_MS,
    private val onEvent: ((SyncEvent) -> Unit)? = null
) {

    private val mutex = Mutex()
    private val _state = MutableStateFlow(AtenaSyncState(methods = methods.keys.associateWith { MethodState(it) }))
    private var loop: Job? = null

    val state: StateFlow<AtenaSyncState> = _state.asStateFlow()

    /** Modes this engine was built with. Empty means "not configured yet". */
    val activeModes: Set<SyncMode> get() = methods.keys

    val store: AppStreams get() = local

    /**
     * Lane decision of the last pass, when the app runs its own peer
     * replication. The sync screen shows the chosen lane and, when no lane
     * wins, the reason (blocked, in backoff, not eligible).
     */
    val lastTransportPlan: com.openappslabs.atena.sdk.selection.TransportPlan?
        get() = methods.values.firstNotNullOfOrNull { it.lastPlan }

    fun start() {
        if (loop?.isActive == true) return
        _state.update { it.copy(running = true) }
        loop = scope.launch {
            while (isActive) {
                runCatching { syncNow() }
                delay(intervalMs)
            }
        }
    }

    fun stop() {
        loop?.cancel()
        loop = null
        _state.update { it.copy(running = false) }
    }

    /** One pass over every enabled method; returns streams changed. */
    suspend fun syncNow(): Int = mutex.withLock {
        if (methods.isEmpty()) {
            _state.update { it.copy(lastError = "no sync method enabled") }
            return 0
        }
        _state.update { it.copy(syncing = true) }
        var total = 0
        var firstError: String? = null
        val perMode = mutableMapOf<SyncMode, MethodState>()
        val now = System.currentTimeMillis()

        for ((mode, method) in methods) {
            try {
                val changes = method.converge()
                total += changes
                perMode[mode] = MethodState(mode, now, changes, ok = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message = error.message ?: error::class.simpleName ?: "sync failed"
                if (firstError == null) firstError = message
                perMode[mode] = MethodState(mode, now, 0, ok = false, lastError = message)
            }
        }

        _state.update {
            it.copy(
                syncing = false,
                lastSyncAt = now,
                lastChanges = total,
                lastError = firstError,
                methods = perMode
            )
        }
        total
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

    companion object {
        /** 30 s is plenty for a person's apps and gentle on the battery. */
        const val DEFAULT_INTERVAL_MS = 30_000L
    }
}
