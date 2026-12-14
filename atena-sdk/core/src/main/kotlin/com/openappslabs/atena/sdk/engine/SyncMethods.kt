/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.engine

import com.openappslabs.atena.sdk.client.AppStreamClient
import com.openappslabs.atena.sdk.discovery.PeerSource
import com.openappslabs.atena.sdk.network.NetworkBlockedException
import com.openappslabs.atena.sdk.network.NetworkGate
import com.openappslabs.atena.sdk.replication.AppReplication
import com.openappslabs.atena.sdk.replication.AppReplicationEvent
import com.openappslabs.atena.sdk.replication.StreamConvergence
import com.openappslabs.atena.sdk.selection.TransportPlan
import com.openappslabs.atena.sdk.store.AppStreams
import com.openappslabs.atena.sdk.transport.AppTransport

/**
 * The three independent methods. They are combinable: an app can enable one,
 * two or all three at once, and the convergence rule keeps the replicas equal.
 */
enum class SyncMode {
    /** Built into the app: peer-to-peer on the LAN, no service and no server. */
    EMBEDDED,

    /** The shared Atena Sync daemon, which also serves other apps. */
    SERVICE,

    /** The Atena Hub: remote, multi-user, works across networks. */
    HUB
}

/**
 * One method reduced to a single operation: converge the local replica.
 *
 * Implementations never create a new app clock ([AppStreams.applyRemote]
 * copies the winner's clock), which is what makes combining methods safe.
 */
interface SyncMethod {
    val mode: SyncMode

    /** One convergence pass; returns how many streams changed. */
    suspend fun converge(): Int

    /** Lane decision of the last pass, when this method has lanes. */
    val lastPlan: com.openappslabs.atena.sdk.selection.TransportPlan? get() = null

    /**
     * True when the last successful pass actually reached at least one
     * destination, so pending changes may be acknowledged. An embedded round
     * with no peers must not clear the durable outbox.
     */
    val reachedDestination: Boolean get() = true

    fun close() {}
}

/** Embedded mode: peer replication through the app's own transports. */
class EmbeddedSyncMethod(
    peers: PeerSource,
    store: AppStreams,
    transports: List<AppTransport>,
    activity: ((AppReplicationEvent) -> Unit)? = null,
    weights: () -> com.openappslabs.atena.sdk.selection.TransportWeights = {
        com.openappslabs.atena.sdk.selection.TransportWeights()
    },
    networkGate: NetworkGate? = null
) : SyncMethod {

    override val mode: SyncMode = SyncMode.EMBEDDED

    private val replication = AppReplication(
        peers = peers,
        store = store,
        transports = transports,
        activity = activity,
        weights = weights,
        networkGate = networkGate
    )

    override val lastPlan: TransportPlan?
        get() = replication.lastPlan

    override val reachedDestination: Boolean
        get() = replication.reachedInLastRound

    override suspend fun converge(): Int = replication.converge()
}

/**
 * Service and hub modes share this body: one endpoint, one token, the same
 * `/v1/apps` payload. Only the base URL and the path differ.
 */
class RemoteSyncMethod(
    override val mode: SyncMode,
    private val baseUrl: () -> String,
    private val token: () -> String,
    private val client: AppStreamClient,
    private val store: AppStreams,
    private val networkGate: NetworkGate? = null
) : SyncMethod {

    private val convergence = StreamConvergence(store)

    override suspend fun converge(): Int {
        val url = baseUrl().trim()
        if (url.isEmpty()) return 0
        networkGate?.let { gate ->
            val decision = gate.check()
            if (!decision.allowed) {
                throw NetworkBlockedException(
                    decision.reason ?: "network_blocked",
                    decision.detail.ifEmpty { decision.reason ?: "network blocked" }
                )
            }
        }
        // `null` means the endpoint could not be reached or answered with an
        // auth/server error. Propagating it lets the engine record a real
        // failure instead of pretending the round succeeded with zero changes.
        val remote = client.list(url, token())
            ?: throw SyncCommunicationException("$url unreachable or rejected the request")
        var firstFailure: String? = null
        val changes = convergence.converge(
            remoteList = remote,
            pull = { appId, atenaId ->
                networkGate?.let { gate ->
                    val decision = gate.check()
                    if (!decision.allowed) {
                        throw NetworkBlockedException(
                            decision.reason ?: "network_blocked",
                            decision.detail.ifEmpty { decision.reason ?: "network blocked" }
                        )
                    }
                }
                client.pull(url, token(), appId, atenaId)
            },
            push = { snapshot ->
                networkGate?.let { gate ->
                    val decision = gate.check()
                    if (!decision.allowed) {
                        throw NetworkBlockedException(
                            decision.reason ?: "network_blocked",
                            decision.detail.ifEmpty { decision.reason ?: "network blocked" }
                        )
                    }
                }
                client.push(url, token(), snapshot)
            },
            onFailure = { firstFailure = firstFailure ?: it }
        )
        firstFailure?.let { throw SyncCommunicationException(it) }
        return changes
    }

    override fun close() {
        client.close()
    }
}

/** Raised when a remote endpoint cannot be reached or refuses the request. */
class SyncCommunicationException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Factories that keep app code free of client construction details. */
object SyncMethods {

    fun embedded(
        peers: PeerSource,
        store: AppStreams,
        transports: List<AppTransport>,
        activity: ((AppReplicationEvent) -> Unit)? = null,
        weights: () -> com.openappslabs.atena.sdk.selection.TransportWeights = {
            com.openappslabs.atena.sdk.selection.TransportWeights()
        },
        networkGate: NetworkGate? = null
    ): SyncMethod = EmbeddedSyncMethod(peers, store, transports, activity, weights, networkGate)

    fun service(
        baseUrl: () -> String,
        token: () -> String,
        store: AppStreams,
        networkGate: NetworkGate? = null
    ): SyncMethod = RemoteSyncMethod(
        mode = SyncMode.SERVICE,
        baseUrl = baseUrl,
        token = token,
        client = AppStreamClient(AppStreamClient.PATH_APPS_DAEMON),
        store = store,
        networkGate = networkGate
    )

    fun hub(
        baseUrl: () -> String,
        token: () -> String,
        store: AppStreams,
        networkGate: NetworkGate? = null
    ): SyncMethod = RemoteSyncMethod(
        mode = SyncMode.HUB,
        baseUrl = baseUrl,
        token = token,
        client = AppStreamClient(AppStreamClient.PATH_APPS_HUB),
        store = store,
        networkGate = networkGate
    )
}
