/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.transport

import com.openappslabs.atena.sdk.client.AppStreamClient
import com.openappslabs.atena.sdk.discovery.DiscoveredPeer
import com.openappslabs.atena.sdk.model.AppStreamDto
import com.openappslabs.atena.sdk.model.AppStreamSummaryDto

/**
 * How the universal streams reach one peer.
 *
 * The contract is the same over every transport, so a new one (Wi‑Fi Direct,
 * Bluetooth, USB) only has to implement these four calls — the replication
 * loop does not change.
 */
interface AppTransport {

    /** Stable id, also shown in the sync history ("lan", "ap", "manual"). */
    val id: String

    /**
     * True when this lane leaves the local network (remote P2P, hub). Local
     * LAN/AP lanes never spend mobile data, so the network policy allows them
     * even when the device's default route is cellular.
     */
    val usesInternet: Boolean get() = false

    /** Whether this lane can carry a connection to [peer] right now. */
    fun available(peer: DiscoveredPeer): Boolean

    suspend fun list(peer: DiscoveredPeer): List<AppStreamSummaryDto>?

    suspend fun pull(peer: DiscoveredPeer, appId: String, atenaId: String): AppStreamDto?

    suspend fun push(peer: DiscoveredPeer, snapshot: AppStreamDto): Boolean
}

/**
 * Generic HTTP transport over [AppStreamClient]. The availability predicate is
 * what used to be hard-coded as "LAN" vs "AP" inside the daemon.
 */
class RemoteAppTransport(
    override val id: String,
    private val client: AppStreamClient,
    private val token: () -> String,
    private val availability: (DiscoveredPeer) -> Boolean = { true },
    override val usesInternet: Boolean = id in setOf("remote", "hub", "p2p_remote")
) : AppTransport {

    override fun available(peer: DiscoveredPeer): Boolean = availability(peer)

    override suspend fun list(peer: DiscoveredPeer): List<AppStreamSummaryDto>? =
        client.list(peer.baseUrl(), token())

    override suspend fun pull(peer: DiscoveredPeer, appId: String, atenaId: String): AppStreamDto? =
        client.pull(peer.baseUrl(), token(), appId, atenaId)

    override suspend fun push(peer: DiscoveredPeer, snapshot: AppStreamDto): Boolean =
        client.push(peer.baseUrl(), token(), snapshot)
}
