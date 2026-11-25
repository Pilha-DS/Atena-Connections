/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConnectionManagerTest {

    @Test
    fun failureDropsLinkThenBackoffExpires() {
        val policy = TransportPolicy()
        val manager = ConnectionManager(policy)
        manager.upsert(
            LinkCandidate(
                id = "lan:dead",
                kind = LinkKind.LAN,
                available = true,
                peerDeviceId = "dead",
                label = "dead"
            )
        )
        manager.upsert(
            LinkCandidate(
                id = ConnectionManager.HUB_WIFI_ID,
                kind = LinkKind.HUB_WIFI,
                available = true,
                label = "hub"
            )
        )

        val now = 1_000_000L
        manager.recordFailure("lan:dead", nowMs = now)
        val ranked = manager.ranked(SyncOperation.JOTTER_TEXT, nowMs = now)
        assertEquals(ConnectionManager.HUB_WIFI_ID, ranked.first().id)
        assertTrue(ranked.none { it.id == "lan:dead" })

        val afterBackoff = manager.ranked(SyncOperation.JOTTER_TEXT, nowMs = now + 3_000L)
        assertEquals("lan:dead", afterBackoff.first().id)
    }

    @Test
    fun disabledTransportSkipped() {
        val policy = TransportPolicy()
        policy.apply(mapOf(TransportPolicy.ID_LAN to false))
        val manager = ConnectionManager(policy)
        manager.upsert(
            LinkCandidate(id = "lan:a", kind = LinkKind.LAN, available = true, peerDeviceId = "a")
        )
        manager.upsert(
            LinkCandidate(
                id = ConnectionManager.HUB_WIFI_ID,
                kind = LinkKind.HUB_WIFI,
                available = true,
                label = "hub"
            )
        )
        val ranked = manager.ranked(SyncOperation.JOTTER_TEXT)
        assertEquals(listOf(ConnectionManager.HUB_WIFI_ID), ranked.map { it.id })
    }

    @Test
    fun successClearsBackoff() {
        val manager = ConnectionManager()
        manager.upsert(
            LinkCandidate(id = "lan:a", kind = LinkKind.LAN, available = true, peerDeviceId = "a")
        )
        val now = 5_000L
        manager.recordFailure("lan:a", nowMs = now)
        manager.recordSuccess("lan:a", latencyMs = 12)
        val ranked = manager.ranked(SyncOperation.JOTTER_TEXT, nowMs = now)
        assertEquals("lan:a", ranked.single().id)
        assertEquals(0, ranked.single().consecutiveFailures)
    }
}
