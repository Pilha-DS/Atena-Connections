/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.engine

import com.openappslabs.atena.sdk.client.AppStreamClient
import com.openappslabs.atena.sdk.discovery.CompositePeerSource
import com.openappslabs.atena.sdk.discovery.ManualDiscovery
import com.openappslabs.atena.sdk.discovery.PeerDiscovery
import com.openappslabs.atena.sdk.discovery.PeerListener
import com.openappslabs.atena.sdk.discovery.PeerRegistry
import com.openappslabs.atena.sdk.discovery.PeerSource
import com.openappslabs.atena.sdk.network.NetworkGate
import com.openappslabs.atena.sdk.peer.PeerServer
import com.openappslabs.atena.sdk.replication.AppReplicationEvent
import com.openappslabs.atena.sdk.selection.TransportWeights
import com.openappslabs.atena.sdk.store.AppStreams
import com.openappslabs.atena.sdk.store.BlobBytes
import com.openappslabs.atena.sdk.transport.RemoteAppTransport
import org.slf4j.LoggerFactory

/**
 * Platform pieces needed to run the embedded peer server inside the SDK. The
 * SDK owns the server, registry, transport, discovery lifecycle and
 * close/reopen behaviour; the platform only supplies blob storage and a
 * discovery factory (Android NSD, JVM mDNS or a test double).
 */
data class EmbeddedBinding(
    val port: Int,
    val token: String,
    val deviceName: String,
    val blobs: BlobBytes,
    /**
     * Creates and starts the platform discovery once the server has an
     * actual port. It must publish found peers into [registry].
     */
    val discovery: ((deviceId: String, deviceName: String, port: Int, registry: PeerRegistry) -> PeerDiscovery?)? = null,
    /** Optional manual `host:port` endpoints for networks that block mDNS. */
    val manualPeers: List<Pair<String, Int>> = emptyList(),
    val maxBlobBytes: Long = 256L * 1024 * 1024,
    val maxSnapshotBytes: Long = 8L * 1024 * 1024
)

/** Lifecycle owner of the embedded server and discovery. */
internal class EmbeddedRuntime(
    private val deviceId: String,
    private val binding: EmbeddedBinding,
    private val store: AppStreams,
    private val weights: () -> TransportWeights,
    private val networkGate: NetworkGate,
    private val onPeerActivity: (com.openappslabs.atena.sdk.peer.AppStreamActivity) -> Unit,
    private val onReplicationEvent: (AppReplicationEvent) -> Unit,
    private val onPeerFound: () -> Unit,
    private val peerSecurity: com.openappslabs.atena.sdk.security.PeerSecurity? = null
) {
    private val log = LoggerFactory.getLogger(EmbeddedRuntime::class.java)
    private var server: PeerServer? = null
    private var discovery: PeerDiscovery? = null
    private var client: AppStreamClient? = null
    private var method: SyncMethod? = null
    private var registry: PeerRegistry? = null

    @Volatile
    var running: Boolean = false
        private set

    val lastPlan: com.openappslabs.atena.sdk.selection.TransportPlan?
        get() = method?.lastPlan

    @Synchronized
    fun start(): SyncMethod {
        method?.takeIf { running }?.let { return it }
        closeLocked()

        val token = binding.token
        require(token.isNotBlank()) { "embedded token is required" }
        val peerRegistry = PeerRegistry().also { registry = it }
        val peerServer = PeerServer(
            port = binding.port,
            store = store,
            blobs = binding.blobs,
            tokenValidator = { it == token },
            deviceId = deviceId,
            deviceName = binding.deviceName,
            maxBlobBytes = binding.maxBlobBytes,
            maxSnapshotBytes = binding.maxSnapshotBytes,
            onActivity = { activity ->
                onPeerActivity(activity)
            },
            peerSecurity = peerSecurity
        )
        peerServer.start()
        server = peerServer
        peerRegistry.listener = object : PeerListener {
            override fun onPeerConnected(peer: com.openappslabs.atena.sdk.discovery.DiscoveredPeer) {
                onPeerFound()
            }

            override fun onPeerDisconnected(peer: com.openappslabs.atena.sdk.discovery.DiscoveredPeer) = Unit
        }
        discovery = runCatching {
            binding.discovery?.invoke(deviceId, binding.deviceName, peerServer.actualPort, peerRegistry)
                ?.also { it.start() }
        }.onFailure {
            log.warn("embedded discovery failed to start: {}", it.message)
        }.getOrNull()

        val manual = if (binding.manualPeers.isNotEmpty()) {
            ManualDiscovery { binding.manualPeers }
        } else {
            null
        }
        val source: PeerSource = if (manual != null) {
            CompositePeerSource(peerRegistry, manual)
        } else {
            peerRegistry
        }
        val streamClient = AppStreamClient().also { client = it }
        val transport = RemoteAppTransport(
            id = "lan",
            client = streamClient,
            token = { binding.token }
        )
        val embedded = SyncMethods.embedded(
            peers = source,
            store = store,
            transports = listOf(transport),
            activity = onReplicationEvent,
            weights = weights,
            networkGate = networkGate
        )
        method = embedded
        running = true
        return embedded
    }

    @Synchronized
    fun stop() {
        if (!running && server == null && discovery == null) return
        closeLocked()
        running = false
    }

    private fun closeLocked() {
        runCatching { discovery?.close() }
        discovery = null
        runCatching { server?.close() }
        server = null
        runCatching { method?.close() }
        method = null
        runCatching { client?.close() }
        client = null
        registry = null
    }
}
