/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.discovery

import java.util.concurrent.ConcurrentHashMap

/** One device that answered discovery (or was typed in by the user). */
data class DiscoveredPeer(
    val deviceId: String,
    val deviceName: String,
    val host: String,
    val port: Int,
    val lastSeenAt: Long = System.currentTimeMillis(),
    val latencyMs: Long? = null
) {
    fun baseUrl(): String = httpBaseUrl(host, port)
}

/**
 * Builds an HTTP base URL for a peer. Discovery can hand back an IPv6 literal
 * (sometimes a link-local one without a scope), and `http://fe80::1:18766` is
 * not a valid URL: the host has to be bracketed.
 */
fun httpBaseUrl(host: String, port: Int): String {
    val trimmed = host.trim()
    val bracketed = when {
        trimmed.isEmpty() -> trimmed
        trimmed.startsWith("[") -> trimmed
        trimmed.contains(':') -> "[$trimmed]"
        else -> trimmed
    }
    return "http://$bracketed:$port"
}

/**
 * Where peers come from. The replication loop only needs [peers]; how the list
 * is produced — mDNS, NSD, a manual `host:port` — is a platform detail.
 */
fun interface PeerSource {
    fun peers(): List<DiscoveredPeer>
}

/**
 * A platform discovery service. `:jvm` implements mDNS and `:android`
 * implements NSD; both publish what they find into a [PeerRegistry].
 */
interface PeerDiscovery : AutoCloseable {
    val serviceType: String
    fun start()
}

/** In-memory list that discoveries and the user's manual peers write into. */
class PeerRegistry : PeerSource {

    private val peers = ConcurrentHashMap<String, DiscoveredPeer>()

    @Volatile
    var listener: PeerListener? = null

    fun upsert(peer: DiscoveredPeer) {
        val previous = peers.put(peer.deviceId, peer)
        if (previous == null) listener?.onPeerConnected(peer)
    }

    fun touch(deviceId: String, latencyMs: Long) {
        peers.computeIfPresent(deviceId) { _, current ->
            current.copy(latencyMs = latencyMs, lastSeenAt = System.currentTimeMillis())
        }
    }

    fun remove(deviceId: String): DiscoveredPeer? {
        val removed = peers.remove(deviceId)
        if (removed != null) listener?.onPeerDisconnected(removed)
        return removed
    }

    fun get(deviceId: String): DiscoveredPeer? = peers[deviceId]

    override fun peers(): List<DiscoveredPeer> = peers.values.sortedByDescending { it.lastSeenAt }

    fun all(): List<DiscoveredPeer> = peers()

    /** Drops peers not seen for [olderThanMs]; returns the removed ids. */
    fun prune(olderThanMs: Long = 60_000L): List<String> {
        val cutoff = System.currentTimeMillis() - olderThanMs
        val removed = mutableListOf<String>()
        peers.entries.removeIf { entry ->
            if (entry.value.lastSeenAt < cutoff) {
                removed.add(entry.key)
                listener?.onPeerDisconnected(entry.value)
                true
            } else {
                false
            }
        }
        return removed
    }

    fun clear() {
        peers.clear()
    }
}

interface PeerListener {
    fun onPeerConnected(peer: DiscoveredPeer)
    fun onPeerDisconnected(peer: DiscoveredPeer)
}

/** Peers the user typed in (`host:port`), for networks that block mDNS/NSD. */
class ManualDiscovery(
    private val endpoints: () -> List<Pair<String, Int>>
) : PeerSource {
    override fun peers(): List<DiscoveredPeer> = endpoints().map { (host, port) ->
        DiscoveredPeer(deviceId = "manual:$host:$port", deviceName = "$host:$port", host = host, port = port)
    }
}

/** Combines several sources, de-duplicating by device id. */
class CompositePeerSource(private vararg val sources: PeerSource) : PeerSource {
    override fun peers(): List<DiscoveredPeer> =
        sources.flatMap { it.peers() }.associateBy { it.deviceId }.values.toList()
}
