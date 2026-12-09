/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.engine

import com.openappslabs.atena.sdk.client.AppStreamClient
import com.openappslabs.atena.sdk.discovery.PeerSource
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
    }
) : SyncMethod {

    override val mode: SyncMode = SyncMode.EMBEDDED

    private val replication = AppReplication(
        peers = peers,
        store = store,
        transports = transports,
        activity = activity,
        weights = weights
    )

    override val lastPlan: TransportPlan?
        get() = replication.lastPlan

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
    private val store: AppStreams
) : SyncMethod {

    private val convergence = StreamConvergence(store)

    override suspend fun converge(): Int {
        val url = baseUrl().trim()
        if (url.isEmpty()) return 0
        val remote = client.list(url, token()) ?: return 0
        return convergence.converge(
            remoteList = remote,
            pull = { appId, atenaId -> client.pull(url, token(), appId, atenaId) },
            push = { snapshot -> client.push(url, token(), snapshot) }
        )
    }

    override fun close() {
        client.close()
    }
}

/** Factories that keep app code free of client construction details. */
object SyncMethods {

    fun embedded(
        peers: PeerSource,
        store: AppStreams,
        transports: List<AppTransport>,
        activity: ((AppReplicationEvent) -> Unit)? = null,
        weights: () -> com.openappslabs.atena.sdk.selection.TransportWeights = {
            com.openappslabs.atena.sdk.selection.TransportWeights()
        }
    ): SyncMethod = EmbeddedSyncMethod(peers, store, transports, activity, weights)

    fun service(
        baseUrl: () -> String,
        token: () -> String,
        store: AppStreams
    ): SyncMethod = RemoteSyncMethod(
        mode = SyncMode.SERVICE,
        baseUrl = baseUrl,
        token = token,
        client = AppStreamClient(AppStreamClient.PATH_APPS_DAEMON),
        store = store
    )

    fun hub(
        baseUrl: () -> String,
        token: () -> String,
        store: AppStreams
    ): SyncMethod = RemoteSyncMethod(
        mode = SyncMode.HUB,
        baseUrl = baseUrl,
        token = token,
        client = AppStreamClient(AppStreamClient.PATH_APPS_HUB),
        store = store
    )
}
