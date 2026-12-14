/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk

import com.openappslabs.atena.sdk.client.AppStreamClient
import com.openappslabs.atena.sdk.conflict.ConflictAwareStreams
import com.openappslabs.atena.sdk.conflict.ConflictConfig
import com.openappslabs.atena.sdk.conflict.ConflictLevel
import com.openappslabs.atena.sdk.conflict.ConflictPolicy
import com.openappslabs.atena.sdk.conflict.ConflictPolicyRegistry
import com.openappslabs.atena.sdk.conflict.ConflictResolutionResult
import com.openappslabs.atena.sdk.conflict.ConflictResolver
import com.openappslabs.atena.sdk.conflict.ConflictState
import com.openappslabs.atena.sdk.conflict.ConflictStore
import com.openappslabs.atena.sdk.conflict.ConflictSummary
import com.openappslabs.atena.sdk.conflict.CrdtType
import com.openappslabs.atena.sdk.conflict.FileConflictStore
import com.openappslabs.atena.sdk.conflict.InMemoryConflictStore
import com.openappslabs.atena.sdk.engine.EmbeddedBinding
import com.openappslabs.atena.sdk.engine.EmbeddedRuntime
import com.openappslabs.atena.sdk.engine.SelectionPolicy
import com.openappslabs.atena.sdk.engine.SyncMethod
import com.openappslabs.atena.sdk.engine.SyncMethodCandidate
import com.openappslabs.atena.sdk.engine.SyncMethodPlan
import com.openappslabs.atena.sdk.engine.SyncMethodSelector
import com.openappslabs.atena.sdk.engine.SyncMethods
import com.openappslabs.atena.sdk.engine.SyncMode
import com.openappslabs.atena.sdk.model.AppStreamDto
import com.openappslabs.atena.sdk.model.AppStreamPushRequest
import com.openappslabs.atena.sdk.model.AppStreamSummaryDto
import com.openappslabs.atena.sdk.network.NetworkBlockedException
import com.openappslabs.atena.sdk.network.NetworkEndpoints
import com.openappslabs.atena.sdk.network.NetworkGate
import com.openappslabs.atena.sdk.network.NetworkPolicy
import com.openappslabs.atena.sdk.peer.AppStreamActivity
import com.openappslabs.atena.sdk.queue.DeliveryJournal
import com.openappslabs.atena.sdk.queue.DeliveryRecord
import com.openappslabs.atena.sdk.queue.DeliveryState
import com.openappslabs.atena.sdk.selection.NetworkFacts
import com.openappslabs.atena.sdk.selection.NetworkFactsProvider
import com.openappslabs.atena.sdk.selection.TransportPlan
import com.openappslabs.atena.sdk.selection.TransportWeights
import com.openappslabs.atena.sdk.security.SdkSecurityManager
import com.openappslabs.atena.sdk.security.SecureStreams
import com.openappslabs.atena.sdk.security.SecurityOptions
import com.openappslabs.atena.sdk.security.StreamSecurity
import com.openappslabs.atena.sdk.security.WireStreams
import com.openappslabs.atena.sdk.state.ActivationReason
import com.openappslabs.atena.sdk.state.ComponentStatus
import com.openappslabs.atena.sdk.state.EventDrivenCoordinator
import com.openappslabs.atena.sdk.state.OperationalState
import com.openappslabs.atena.sdk.state.ProcessResult
import com.openappslabs.atena.sdk.state.RuntimeConfig
import com.openappslabs.atena.sdk.store.AppStreams
import com.openappslabs.atena.sdk.store.FileStreamStore
import com.openappslabs.atena.sdk.store.PushOutcome
import com.openappslabs.atena.sdk.store.ScopedStreams
import com.openappslabs.atena.sdk.store.StreamKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * Unified public configuration of the SDK. An app only describes its identity,
 * the streams it owns, which methods/network are allowed and its credentials;
 * method construction, transport selection, fallback and lifecycle stay inside
 * the SDK.
 */
data class AtenaSyncConfig(
    val appId: String,
    val deviceId: String,
    val deviceName: String = "",
    /** AUTO prioritizes the Sync service; MANUAL follows [manualOrder]. */
    val selectionPolicy: SelectionPolicy = SelectionPolicy.AUTO,
    /** Methods the app/user allowed. AUTO still suppresses redundant ones. */
    val enabledModes: Set<SyncMode> = SyncMode.entries.toSet(),
    /** Order used both by MANUAL and as tie-break preference. */
    val manualOrder: List<SyncMode> = listOf(SyncMode.SERVICE, SyncMode.EMBEDDED, SyncMode.HUB),
    val networkPolicy: NetworkPolicy = NetworkPolicy.WIFI_ONLY,
    val runtime: RuntimeConfig = RuntimeConfig(),
    val serviceBaseUrl: String = "",
    val serviceToken: String = "",
    val hubBaseUrl: String = "",
    val hubToken: String = "",
    /** Streams owned by this app; empty means every stream in the replica. */
    val streams: Set<StreamKey> = emptySet(),
    /** Per-application conflict policy and storage; isolated from other apps. */
    val conflict: ConflictConfig = ConflictConfig(),
    /** Opt-in Security Core; disabled keeps the LEGACY plaintext behavior. */
    val security: SecurityOptions = SecurityOptions()
)

/** Result of one convergence round, surfaced to the app. */
data class SyncOutcome(
    val executed: Boolean = false,
    val changes: Int = 0,
    val applied: Int = 0,
    val error: String? = null,
    val waitingReason: String? = null,
    val methods: Map<SyncMode, Boolean> = emptyMap(),
    val plan: SyncMethodPlan? = null,
    val transport: TransportPlan? = null
)

/**
 * Single entry point for applications.
 *
 * The app keeps its own domain storage and only:
 *  - registers the streams it owns and a callback to apply received snapshots;
 *  - publishes local changes ([publish]/[remove]) or signals [notifyChange];
 *  - controls lifecycle ([start]/[stop]/[close]) and observes [state]/[status].
 *
 * Everything else — method selection (AUTO/MANUAL), network policy, embedded
 * server/discovery, service/hub clients, event debouncing, backoff, pending
 * outbox and durability — is owned here.
 */
class AtenaSync(
    val config: AtenaSyncConfig,
    baseStore: AppStreams,
    private val networkFacts: NetworkFactsProvider = NetworkFactsProvider { NetworkFacts.UNKNOWN },
    private val embeddedBinding: EmbeddedBinding? = null,
    private val journal: DeliveryJournal? = null,
    private val onRemoteStream: (suspend (AppStreamDto) -> Unit)? = null,
    providedScope: CoroutineScope? = null,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val log = LoggerFactory.getLogger(AtenaSync::class.java)
    private val scope: CoroutineScope = providedScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ownsScope: Boolean = providedScope == null

    private val policyRegistry = AtomicReference(config.conflict.buildRegistry(config.appId))
    private val conflictResolvers = ConcurrentHashMap<String, ConflictResolver>()
    private val crdtContracts = ConcurrentHashMap(config.conflict.crdtContracts)
    private val conflictListeners = CopyOnWriteArrayList<(ConflictResolutionResult) -> Unit>()

    @Volatile
    private var lastConflict: ConflictResolutionResult? = null

    /** Last structured conflict/persistence result produced by this instance. */
    val lastConflictResult: ConflictResolutionResult? get() = lastConflict

    private val conflictStore: ConflictStore = config.conflict.conflictStore ?: when (baseStore) {
        is FileStreamStore -> FileConflictStore(baseStore.root.resolve("conflicts"))
        else -> InMemoryConflictStore()
    }

    private val scopedStore: AppStreams = if (config.streams.isEmpty()) {
        baseStore
    } else {
        ScopedStreams(baseStore, config.streams)
    }

    /** High-level Security Core facade; null when security is disabled (LEGACY). */
    val security: SdkSecurityManager? = if (config.security.enabled) {
        SdkSecurityManager(
            config.security.copy(
                deviceId = config.security.deviceId.ifBlank { config.deviceId },
                clock = { clock() }
            )
        )
    } else {
        null
    }

    private val secureStreams: SecureStreams? = security?.let { manager ->
        SecureStreams(raw = scopedStore, manager = manager, clock = clock)
    }

    private val conflictStreams = ConflictAwareStreams(
        base = secureStreams ?: scopedStore,
        deviceId = config.deviceId,
        policies = { policyRegistry.get() },
        conflictStore = conflictStore,
        cipher = config.conflict.cipher,
        resolvers = { conflictResolvers.toMap() },
        crdtContracts = { crdtContracts.toMap() },
        clock = clock,
        onResult = { result -> dispatchConflictResult(result) }
    )

    private val store: AppStreams = conflictStreams

    /** Transport view: outbound reads are ciphertext envelopes; inbound snapshots are verified/opened. */
    private val transportStore: AppStreams = if (security != null && secureStreams != null) {
        WireStreams(
            raw = scopedStore,
            delegate = conflictStreams,
            secure = secureStreams,
            manager = security,
            clock = clock
        )
    } else {
        conflictStreams
    }

    private val gate = NetworkGate(policy = { config.networkPolicy }, facts = networkFacts)
    private val selector = SyncMethodSelector(weights = { TransportWeights() }, clock = clock)
    private val appliers = ConcurrentHashMap<StreamKey, suspend (AppStreamDto) -> Unit>()

    @Volatile
    private var embeddedRuntime: EmbeddedRuntime? = null
    @Volatile
    private var serviceMethod: SyncMethod? = null
    @Volatile
    private var hubMethod: SyncMethod? = null
    @Volatile
    private var serviceProbeOk: Boolean = false
    @Volatile
    private var serviceProbeAt: Long = 0L
    @Volatile
    private var lastPlan: SyncMethodPlan? = null
    @Volatile
    private var lastOutcome: SyncOutcome = SyncOutcome()

    private val coordinator = EventDrivenCoordinator(scope, config.runtime) { reason ->
        executeRound(reason)
    }

    val state: StateFlow<OperationalState> get() = coordinator.state
    val status: StateFlow<ComponentStatus> get() = coordinator.status
    val methodPlan: SyncMethodPlan? get() = lastPlan
    val lastSyncOutcome: SyncOutcome get() = lastOutcome
    val lastTransportPlan: TransportPlan?
        get() = serviceMethod?.lastPlan ?: embeddedRuntime?.lastPlan ?: hubMethod?.lastPlan
    val pendingChanges: Int get() = pendingCount()

    /** Pending durable records belonging to this SDK's configured app. */
    private fun pendingRecords(): List<DeliveryRecord> =
        journal?.allPending()?.filter { it.appId == config.appId }.orEmpty()

    private fun pendingCount(): Int = pendingRecords().size

    /**
     * Registers how the app applies a remote snapshot of one stream. The
     * callback is idempotent by contract: the SDK may call it again after a
     * restart or a retry.
     */
    fun registerStream(
        appId: String = config.appId,
        atenaId: String,
        apply: suspend (AppStreamDto) -> Unit
    ) {
        appliers[StreamKey(appId, atenaId)] = apply
    }

    fun start() {
        coordinator.start()
        updateStatus { it.copy(networkReason = gate.check().reason) }
        // Embedded keeps only its lightweight peer listener in STANDBY while
        // it is responsible for sync. Heavy replication still runs only on
        // activation events. In AUTO with a configured Sync service, the
        // listener starts only if a round falls back to Embedded.
        if (shouldPreStartEmbedded()) {
            runCatching { ensureEmbeddedRuntime() }.onFailure {
                log.warn("embedded listener did not start: {}", it.message)
            }
        }
    }

    fun stop() {
        coordinator.stop()
        closeTransports()
        embeddedRuntime?.stop()
        serviceProbeOk = false
        serviceProbeAt = 0L
    }

    fun close() {
        stop()
        runCatching { embeddedRuntime?.stop() }
        embeddedRuntime = null
        if (ownsScope) scope.cancel()
    }

    /** Marks local state changed and asks for a debounced round. */
    fun notifyChange(reason: ActivationReason = ActivationReason.APP_CHANGE) {
        if (!coordinator.isRunning) coordinator.start()
        coordinator.trigger(reason)
    }

    /** OS/network callback: policy changed or connectivity recovered. */
    fun notifyNetworkChanged() {
        if (!coordinator.isRunning) coordinator.start()
        val decision = gate.check()
        updateStatus {
            it.copy(
                networkReason = decision.reason,
                networkDetail = decision.detail
            )
        }
        if (decision.allowed) coordinator.notifyNetworkAvailable() else coordinator.trigger(ActivationReason.APP_CHANGE)
    }

    // --- Conflict resolution public API (app/contract isolated) ------------

    /** Changes the default conflict level for this app instance without touching other apps. */
    fun selectConflictLevel(
        level: ConflictLevel,
        policyVersion: Int? = null,
        appId: String = config.appId
    ) {
        policyRegistry.updateAndGet { registry ->
            val current = registry.appPolicy(appId) ?: ConflictPolicy(
                level = config.conflict.defaultLevel,
                policyVersion = config.conflict.policyVersion,
                retention = config.conflict.retention,
                allowManualResolution = config.conflict.allowManualResolution
            )
            registry.withAppPolicy(
                appId,
                current.copy(
                    level = level,
                    policyVersion = policyVersion ?: current.policyVersion
                )
            )
        }
    }

    /** Overrides the conflict level for one contract, taking priority over the app default. */
    fun overrideContractConflictLevel(
        contract: String,
        level: ConflictLevel,
        policyVersion: Int? = null,
        appId: String = config.appId
    ) {
        policyRegistry.updateAndGet { registry ->
            val current = registry.contractPolicy(appId, contract)
                ?: registry.policyFor(appId, contract)
            registry.withContractPolicy(
                appId,
                contract,
                current.copy(
                    level = level,
                    policyVersion = policyVersion ?: current.policyVersion
                )
            )
        }
    }

    /** Registers a custom resolver used only in ADVANCED mode for the given contract. */
    fun registerConflictResolver(contract: String, resolver: ConflictResolver) {
        conflictResolvers[contract] = resolver
    }

    /** Enables a bounded CRDT merger for a contract in ADVANCED mode. */
    fun registerCrdtContract(contract: String, type: CrdtType) {
        crdtContracts[contract] = type
    }

    fun conflictPolicyFor(contract: String, appId: String = config.appId): ConflictPolicy =
        policyRegistry.get().policyFor(appId, contract)

    fun conflictState(appId: String = config.appId, atenaId: String): ConflictState? =
        conflictStreams.conflictState(appId, atenaId)

    /** Pending conflicts preserved by STANDARD/ENHANCED/ADVANCED. */
    fun pendingConflicts(): List<ConflictSummary> = conflictStreams.pendingConflicts()

    /** Non-blocking observer for conflict/persistence results. */
    fun registerConflictListener(listener: (ConflictResolutionResult) -> Unit) {
        conflictListeners += listener
    }

    private fun dispatchConflictResult(result: ConflictResolutionResult) {
        lastConflict = result
        for (listener in conflictListeners) {
            runCatching { listener(result) }.onFailure {
                log.warn("conflict listener failed: {}", it.message)
            }
        }
        // A resolution or manual decision creates a new local version that
        // still needs to reach the other transports and devices. Schedule it
        // without blocking the current sync pass or the application.
        if (result is ConflictResolutionResult.ConflictPreserved ||
            result is ConflictResolutionResult.AutoResolved ||
            result is ConflictResolutionResult.ManualResolutionRequired
        ) {
            scope.launch {
                runCatching { notifyChange(ActivationReason.APP_CHANGE) }
            }
        }
    }

    /**
     * Records a local write durably and schedules replication. The clock is
     * monotonic per stream (`max(now, previous + 1)`), so pulls can never be
     * mistaken for new local edits.
     */
    suspend fun publish(
        appId: String = config.appId,
        atenaId: String,
        contract: String,
        data: JsonElement,
        immediate: Boolean = false,
        syncNow: Boolean? = null,
        /** Set false when the caller will drive a round explicitly right after. */
        scheduleSync: Boolean = true,
        operationId: String = ""
    ): PushOutcome {
        val current = store.read(appId, atenaId)
        val updatedAt = maxOf(clock(), (current?.updatedAt ?: 0L) + 1L)
        val outcome = store.push(
            appId,
            atenaId,
            AppStreamPushRequest(
                contract = contract,
                updatedAt = updatedAt,
                originDeviceId = config.deviceId,
                data = data,
                operationId = operationId
            )
        )
        when (outcome) {
            is PushOutcome.Applied -> {
                val stream = outcome.stream
                journal?.enqueue(
                    appId = appId,
                    atenaId = atenaId,
                    updatedAt = stream.updatedAt,
                    originDeviceId = stream.originDeviceId,
                    deleted = stream.deleted,
                    now = clock()
                )
                updateStatus { it.copy(pendingChanges = if (journal != null) pendingCount() else it.pendingChanges) }
                if (immediate || syncNow == true) {
                    syncNow()
                } else if (scheduleSync) {
                    notifyChange(ActivationReason.APP_CHANGE)
                }
            }
            else -> Unit
        }
        return outcome
    }

    /** Records a real deletion with the same clock rule as [publish]. */
    suspend fun remove(
        appId: String = config.appId,
        atenaId: String,
        immediate: Boolean = false,
        syncNow: Boolean? = null,
        scheduleSync: Boolean = true
    ): AppStreamDto? {
        val current = store.read(appId, atenaId) ?: return null
        val version = maxOf(clock(), current.updatedAt + 1L)
        val removed = store.delete(appId, atenaId, version) ?: return null
        journal?.enqueue(
            appId = appId,
            atenaId = atenaId,
            updatedAt = removed.updatedAt,
            originDeviceId = removed.originDeviceId,
            deleted = true,
            now = clock()
        )
        updateStatus { it.copy(pendingChanges = if (journal != null) pendingCount() else it.pendingChanges) }
        if (immediate || syncNow == true) {
            syncNow()
        } else if (scheduleSync) {
            notifyChange(ActivationReason.APP_CHANGE)
        }
        return removed
    }

    /** Same as [publish], returning the structured conflict resolution result. */
    suspend fun publishWithConflictResolution(
        appId: String = config.appId,
        atenaId: String,
        contract: String,
        data: JsonElement,
        immediate: Boolean = false,
        syncNow: Boolean? = null,
        scheduleSync: Boolean = true,
        operationId: String = ""
    ): ConflictResolutionResult {
        val outcome = publish(
            appId = appId,
            atenaId = atenaId,
            contract = contract,
            data = data,
            immediate = immediate,
            syncNow = syncNow,
            scheduleSync = scheduleSync,
            operationId = operationId
        )
        return conflictStreams.lastResult(appId, atenaId) ?: when (outcome) {
            is PushOutcome.Applied -> ConflictResolutionResult.Applied(
                conflictStreams.resolvedStream(appId, atenaId) ?: outcome.stream
            )
            is PushOutcome.Ignored -> ConflictResolutionResult.Applied(
                conflictStreams.resolvedStream(appId, atenaId) ?: outcome.stream
            )
            is PushOutcome.Conflict -> ConflictResolutionResult.Failed(
                reason = outcome.reason,
                stream = outcome.stream
            )
            PushOutcome.TooLarge -> ConflictResolutionResult.Failed("snapshot too large")
            PushOutcome.Invalid -> ConflictResolutionResult.Failed("invalid snapshot")
            PushOutcome.InvalidSecureEnvelope -> ConflictResolutionResult.Failed("invalid secure envelope")
        }
    }

    /** Resolves a pending manual conflict for this app stream. */
    suspend fun resolveConflict(
        atenaId: String,
        resolvedValue: JsonElement,
        expectedConflictId: String? = null,
        appId: String = config.appId
    ): ConflictResolutionResult =
        conflictStreams.resolveManually(appId, atenaId, resolvedValue, expectedConflictId)

    /** Recovers one preserved losing version as the active value. */
    suspend fun recoverConflictVersion(
        atenaId: String,
        versionId: String,
        appId: String = config.appId
    ): ConflictResolutionResult =
        conflictStreams.recoverVersion(appId, atenaId, versionId)

    fun snapshot(appId: String = config.appId, atenaId: String): AppStreamDto? =
        conflictStreams.resolvedStream(appId, atenaId) ?: store.read(appId, atenaId)

    // --- Security Core high-level operations ------------------------------

    /** Starts explicit migration of an existing LEGACY stream; no data is sealed yet. */
    fun beginStreamMigration(appId: String = config.appId, atenaId: String): Boolean =
        secureStreams?.beginMigration(appId, atenaId) ?: false

    /** Cancels a migration before the first secure write. SECURE is terminal. */
    fun rollbackStreamMigration(appId: String = config.appId, atenaId: String): Boolean =
        secureStreams?.rollbackMigration(appId, atenaId) ?: false

    /** Seals the current snapshot, verifies read-back and marks the stream SECURE. */
    fun completeStreamMigration(appId: String = config.appId, atenaId: String): Boolean =
        secureStreams?.completeMigration(appId, atenaId) ?: false

    fun streamSecurityProfile(appId: String = config.appId, atenaId: String): String =
        secureStreams?.profileOf(appId, atenaId)
            ?: store.read(appId, atenaId)?.securityProfile
            ?: StreamSecurity.LEGACY

    /** Runs one round immediately, bypassing debounce. */
    suspend fun syncNow(reason: ActivationReason = ActivationReason.MANUAL_REQUEST): SyncOutcome {
        if (!coordinator.isRunning) coordinator.start()
        coordinator.runNow(reason)
        return lastOutcome
    }

    // --- Round execution --------------------------------------------------

    private suspend fun executeRound(reason: ActivationReason): ProcessResult {
        val decision = gate.check()
        updateStatus {
            it.copy(
                networkReason = decision.reason,
                networkDetail = decision.detail,
                lastActivationReason = reason.id
            )
        }
        if (!decision.allowed) {
            // Policy blocks internet routes, not local work. Embedded LAN/AP
            // lanes, loopback and private LAN endpoints (local Sync service or
            // a local Hub) stay allowed; only remote destinations wait.
            val remoteHub = SyncMode.HUB in config.enabledModes &&
                config.hubBaseUrl.isNotBlank() &&
                !isLocalEndpoint(config.hubBaseUrl)
            val remoteService = SyncMode.SERVICE in config.enabledModes &&
                config.serviceBaseUrl.isNotBlank() &&
                !isLocalEndpoint(config.serviceBaseUrl)
            pendingRecords().forEach { rec ->
                if (remoteHub || remoteService) {
                    runCatching { journal?.markWaiting(rec.id, decision.reason ?: "network_blocked") }
                }
            }
        }

        val enabled = config.enabledModes
        val hasAnyConfigured = enabled.any { mode ->
            when (mode) {
                SyncMode.SERVICE -> config.serviceBaseUrl.isNotBlank() && config.serviceToken.isNotBlank()
                SyncMode.EMBEDDED -> embeddedBinding != null && embeddedBinding.token.isNotBlank()
                SyncMode.HUB -> config.hubBaseUrl.isNotBlank() && config.hubToken.isNotBlank()
            }
        }
        if (!hasAnyConfigured) {
            val message = "no sync method has all the required fields"
            lastOutcome = SyncOutcome(executed = false, error = message)
            updateStatus { it.copy(lastError = message) }
            return ProcessResult(executed = false, error = message, retryable = false)
        }

        val pendingAtStart = pendingRecords()
        val before = store.list(limit = Int.MAX_VALUE).associateBy { key(it) }
        var totalChanges = 0
        val errors = mutableListOf<String>()
        val methodOk = linkedMapOf<SyncMode, Boolean>()
        var totalExecuted = false
        var waitingReason: String? = null
        var fallbackAttempted = false

        while (true) {
            val plan = buildPlan()
            lastPlan = plan
            if (plan.effectiveModes.isEmpty()) {
                // When the only configured methods are internet-bound and the
                // network policy denied the route, surface the policy reason
                // rather than the generic "no eligible method".
                val hasLocalConfigured =
                    (SyncMode.EMBEDDED in enabled && embeddedBinding != null && embeddedBinding.token.isNotBlank()) ||
                        (SyncMode.SERVICE in enabled &&
                            config.serviceBaseUrl.isNotBlank() &&
                            config.serviceToken.isNotBlank() &&
                            isLocalEndpoint(config.serviceBaseUrl)) ||
                        (SyncMode.HUB in enabled &&
                            config.hubBaseUrl.isNotBlank() &&
                            config.hubToken.isNotBlank() &&
                            isLocalEndpoint(config.hubBaseUrl))
                waitingReason = if (!decision.allowed && !hasLocalConfigured) {
                    decision.reason ?: plan.reason
                } else {
                    plan.reason
                }
                break
            }

            // Keep embedded resources only while they are actually needed.
            if (SyncMode.EMBEDDED !in plan.effectiveModes &&
                SyncMode.SERVICE in plan.effectiveModes &&
                config.selectionPolicy == SelectionPolicy.AUTO
            ) {
                embeddedRuntime?.stop()
            }

            var serviceFailedThisPass = false
            for (mode in plan.effectiveModes) {
                val method = try {
                    methodFor(mode)
                } catch (error: Exception) {
                    errors += error.message ?: "method ${mode.name} unavailable"
                    methodOk[mode] = false
                    selector.reportFailure(mode)
                    if (mode == SyncMode.SERVICE) serviceFailedThisPass = true
                    continue
                }
                if (method == null) {
                    methodOk[mode] = false
                    continue
                }
                try {
                    val changes = method.converge()
                    totalChanges += changes
                    totalExecuted = true
                    methodOk[mode] = true
                    selector.reportSuccess(mode)
                    // A silent embedded round (no peers reached) must not
                    // acknowledge the durable outbox; it stays pending.
                    if (method.reachedDestination) confirmPending(pendingAtStart, mode)
                    updateStatus { status ->
                        status.copy(
                            lastError = null,
                            selectedTransport = method.lastPlan?.selected,
                            selectedMethod = mode.name
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (blocked: NetworkBlockedException) {
                    waitingReason = blocked.reason
                    methodOk[mode] = false
                    break
                } catch (error: Exception) {
                    val message = error.message ?: error::class.java.simpleName
                    errors += message
                    methodOk[mode] = false
                    selector.reportFailure(mode)
                    if (mode == SyncMode.SERVICE) {
                        serviceFailedThisPass = true
                    }
                    log.debug("{} converge failed: {}", mode, message)
                }
            }

            if (waitingReason != null) break

            // AUTO fallback: the service was considered healthy by the probe
            // but the round failed (e.g. it stopped between probe and request).
            // Immediately re-evaluate without it so Embedded/Hub can take over.
            if (serviceFailedThisPass &&
                config.selectionPolicy == SelectionPolicy.AUTO &&
                !fallbackAttempted
            ) {
                fallbackAttempted = true
                serviceProbeOk = false
                serviceProbeAt = clock()
                continue
            }
            break
        }

        val after = store.list(limit = Int.MAX_VALUE).associateBy { key(it) }
        var applied = 0
        for ((id, summary) in after) {
            val previous = before[id]
            val changed = previous == null ||
                previous.revision != summary.revision ||
                previous.updatedAt != summary.updatedAt ||
                previous.originDeviceId != summary.originDeviceId ||
                previous.deleted != summary.deleted
            if (!changed) continue
            // Local publishes are already reflected in `before`; anything that
            // changed during the round came from a remote peer/service/hub.
            applied++
            val stream = store.read(summary.appId, summary.atenaId) ?: continue
            deliverRemote(stream)
        }

        val firstError = errors.firstOrNull()
        val anyOk = methodOk.values.any { it }
        val error = when {
            waitingReason != null -> null
            anyOk -> null
            firstError != null -> firstError
            else -> null
        }
        val effectiveWaiting = when {
            waitingReason != null -> waitingReason
            error == null && !totalExecuted && !decision.allowed -> decision.reason ?: "network_blocked"
            error == null && !totalExecuted && methodOk.isNotEmpty() -> "no_eligible_method"
            else -> null
        }

        val transportPlan = lastTransportPlan
        lastOutcome = SyncOutcome(
            executed = totalExecuted,
            changes = totalChanges,
            applied = applied,
            error = error,
            waitingReason = effectiveWaiting,
            methods = methodOk,
            plan = lastPlan,
            transport = transportPlan
        )

        updateStatus { status ->
            status.copy(
                selectedMethod = lastPlan?.selected?.name,
                selectedTransport = transportPlan?.selected,
                selectionReason = lastPlan?.reason ?: "",
                pendingChanges = if (journal != null) pendingCount() else status.pendingChanges,
                lastError = error ?: waitingReason,
                lastSyncAt = if (totalExecuted) clock() else status.lastSyncAt
            )
        }

        // When a local change is still queued after a successful round, ask
        // the coordinator for one more pass without creating a busy loop.
        val stillPending = pendingRecords().any { rec ->
            pendingAtStart.none { it.id == rec.id }
        }
        if (error != null) {
            return ProcessResult(executed = totalExecuted, error = error, retryable = true)
        }
        if (effectiveWaiting != null) {
            return ProcessResult(
                executed = totalExecuted,
                waitingReason = effectiveWaiting,
                retryable = true
            )
        }
        return ProcessResult(
            executed = totalExecuted,
            changed = totalChanges > 0 || applied > 0,
            more = stillPending
        )
    }

    private suspend fun buildPlan(): SyncMethodPlan {
        val now = clock()
        val enabled = config.enabledModes
        val decision = gate.check()
        val candidates = mutableListOf<SyncMethodCandidate>()

        // SERVICE: probe the daemon health (its local availability), not the
        // health of remote hub hops it may perform on our behalf. Loopback and
        // LAN/AP endpoints are local traffic and stay allowed even when the
        // default route is mobile; remote endpoints still obey the policy.
        val serviceConfigured = SyncMode.SERVICE in enabled &&
            config.serviceBaseUrl.isNotBlank() && config.serviceToken.isNotBlank()
        val serviceDecision = if (serviceConfigured) {
            gate.checkEndpoint(config.serviceBaseUrl)
        } else {
            null
        }
        var serviceAvailable = false
        var serviceReason: String? = "not_configured"
        if (serviceConfigured) {
            if (serviceDecision?.allowed == false) {
                serviceReason = serviceDecision.reason ?: "network_blocked"
            } else {
                // Probe at most once per TTL. After a failed converge we keep
                // the probe result cached until the TTL expires, so the same
                // round can fall back to EMBEDDED/HUB instead of immediately
                // re-selecting a service that just failed.
                if (serviceProbeAt == 0L || now - serviceProbeAt >= SERVICE_PROBE_TTL_MS) {
                    serviceProbeOk = runCatching {
                        val client = AppStreamClient()
                        try {
                            client.ping(config.serviceBaseUrl, config.serviceToken)
                        } finally {
                            client.close()
                        }
                    }.getOrDefault(false)
                    serviceProbeAt = now
                    if (serviceProbeOk) selector.reportSuccess(SyncMode.SERVICE)
                }
                serviceAvailable = serviceProbeOk
                serviceReason = if (serviceProbeOk) null else "service_unreachable"
            }
        }
        candidates += SyncMethodCandidate(
            mode = SyncMode.SERVICE,
            configured = serviceConfigured,
            authorized = true,
            available = serviceAvailable,
            healthy = serviceAvailable,
            reason = serviceReason
        )

        val embeddedConfigured = SyncMode.EMBEDDED in enabled &&
            embeddedBinding != null && embeddedBinding.token.isNotBlank()
        candidates += SyncMethodCandidate(
            mode = SyncMode.EMBEDDED,
            configured = embeddedConfigured,
            authorized = true,
            available = embeddedConfigured,
            healthy = embeddedConfigured,
            reason = if (embeddedConfigured) null else "not_configured"
        )

        val hubConfigured = SyncMode.HUB in enabled && config.hubBaseUrl.isNotBlank()
        val hubAuthorized = hubConfigured && config.hubToken.isNotBlank()
        val hubDecision = if (hubConfigured) gate.checkEndpoint(config.hubBaseUrl) else null
        val hubNetworkAllowed = hubDecision?.allowed == true
        candidates += SyncMethodCandidate(
            mode = SyncMode.HUB,
            configured = hubConfigured,
            authorized = hubAuthorized,
            available = hubConfigured && hubAuthorized && hubNetworkAllowed,
            healthy = hubConfigured && hubAuthorized && hubNetworkAllowed,
            reason = when {
                !hubConfigured -> "not_configured"
                !hubAuthorized -> "not_authorized"
                !hubNetworkAllowed -> hubDecision?.reason ?: decision.reason ?: "network_blocked"
                else -> null
            }
        )

        return selector.plan(
            policy = config.selectionPolicy,
            candidates = candidates,
            manualOrder = config.manualOrder
        ).also { plan ->
            updateStatus {
                it.copy(
                    selectedMethod = plan.selected?.name,
                    selectionReason = plan.reason
                )
            }
        }
    }

    private fun ensureEmbeddedRuntime(): SyncMethod? {
        val binding = embeddedBinding ?: return null
        if (binding.token.isBlank()) return null
        val runtime = embeddedRuntime ?: EmbeddedRuntime(
            deviceId = config.deviceId,
            binding = binding,
            store = transportStore,
            weights = { TransportWeights() },
            networkGate = gate,
            onPeerActivity = { activity -> handlePeerActivity(activity) },
            onReplicationEvent = { event ->
                if (event.pushed) {
                    notifyChange(ActivationReason.APP_CHANGE)
                }
            },
            onPeerFound = { notifyChange(ActivationReason.PEER_DISCOVERED) },
            peerSecurity = security?.let { com.openappslabs.atena.sdk.security.PeerSecurity(it) }
        ).also { embeddedRuntime = it }
        return runtime.start()
    }

    private fun shouldPreStartEmbedded(): Boolean {
        if (SyncMode.EMBEDDED !in config.enabledModes) return false
        val binding = embeddedBinding ?: return false
        if (binding.token.isBlank()) return false
        return when (config.selectionPolicy) {
            SelectionPolicy.MANUAL -> SyncMode.EMBEDDED in config.manualOrder
            SelectionPolicy.AUTO -> {
                val serviceConfigured = SyncMode.SERVICE in config.enabledModes &&
                    config.serviceBaseUrl.isNotBlank() &&
                    config.serviceToken.isNotBlank()
                !serviceConfigured
            }
        }
    }

    private fun methodFor(mode: SyncMode): SyncMethod? = when (mode) {
        SyncMode.EMBEDDED -> ensureEmbeddedRuntime()
        SyncMode.SERVICE -> serviceMethod ?: if (
            config.serviceBaseUrl.isNotBlank() && config.serviceToken.isNotBlank()
        ) {
            SyncMethods.service(
                baseUrl = { config.serviceBaseUrl },
                token = { config.serviceToken },
                store = transportStore,
                networkGate = gate
            ).also { serviceMethod = it }
        } else {
            null
        }
        SyncMode.HUB -> hubMethod ?: if (
            config.hubBaseUrl.isNotBlank() && config.hubToken.isNotBlank()
        ) {
            SyncMethods.hub(
                baseUrl = { config.hubBaseUrl },
                token = { config.hubToken },
                store = transportStore,
                networkGate = gate
            ).also { hubMethod = it }
        } else {
            null
        }
    }

    private fun handlePeerActivity(activity: AppStreamActivity) {
        if (!coordinator.isRunning) coordinator.start()
        val stream = store.read(activity.appId, activity.atenaId)
        if (stream != null) {
            scope.launch {
                deliverRemote(stream)
                notifyChange(ActivationReason.PEER_REQUEST)
            }
        } else {
            notifyChange(ActivationReason.PEER_REQUEST)
        }
    }

    private suspend fun deliverRemote(stream: AppStreamDto) {
        val callback = appliers[StreamKey(stream.appId, stream.atenaId)] ?: onRemoteStream
        if (callback == null) return
        val resolved = conflictStreams.resolvedStream(stream.appId, stream.atenaId) ?: stream
        runCatching { callback(resolved) }.onFailure {
            log.warn("app callback for {}/{} failed: {}", stream.appId, stream.atenaId, it.message)
        }
    }

    private fun confirmPending(records: List<DeliveryRecord>, mode: SyncMode) {
        val activeJournal = journal ?: return
        for (record in records) {
            if (record.state == DeliveryState.DELIVERED && mode.name in record.confirmedBy) continue
            // A failing journal write rolls back internally and leaves the
            // record pending; never let it abort or fake the sync round result.
            runCatching { activeJournal.markDelivered(record.id, mode.name, clock()) }
                .onFailure { log.warn("could not persist delivery confirmation for {}: {}", record.id, it.message) }
        }
        updateStatus { it.copy(pendingChanges = pendingCount()) }
    }

    private fun updateStatus(transform: (ComponentStatus) -> ComponentStatus) {
        coordinator.updateStatus { status ->
            val next = transform(status)
            val manager = security
            if (manager != null) next.copy(securityState = manager.overallSecurityState(clock())) else next
        }
    }

    private fun closeTransports() {
        runCatching { serviceMethod?.close() }
        serviceMethod = null
        runCatching { hubMethod?.close() }
        hubMethod = null
    }

    private fun isLocalEndpoint(url: String): Boolean = NetworkEndpoints.isLocallyReachable(url)

    private fun key(summary: AppStreamSummaryDto): String = "${summary.appId}/${summary.atenaId}"

    companion object {
        const val SERVICE_PROBE_TTL_MS = 3_000L
    }
}
