/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

        // Backoff base is 5s (BACKOFF_BASE_MS), so probe after it expires.
        val afterBackoff = manager.ranked(SyncOperation.JOTTER_TEXT, nowMs = now + 6_000L)
        assertEquals("lan:dead", afterBackoff.first().id)
    }

    @Test
    fun directionAuditTracksBothWays() {
        val manager = ConnectionManager()
        manager.upsert(
            LinkCandidate(id = "lan:a", kind = LinkKind.LAN, available = true, peerDeviceId = "a")
        )
        manager.recordOut("lan:a", latencyMs = 12, bytes = 100, items = 3, nowMs = 1_000L)
        manager.recordIn("lan:a", latencyMs = 15, bytes = 250, items = 7, nowMs = 1_010L)

        val link = manager.all().single()
        assertTrue(link.outbound.ok, "outbound should be ok")
        assertTrue(link.inbound.ok, "inbound should be ok")
        assertEquals(100L, link.outbound.bytes)
        assertEquals(250L, link.inbound.bytes)
        assertEquals(7L, link.inbound.items)

        manager.recordIn("lan:a", ok = false, nowMs = 2_000L)
        val afterFail = manager.all().single()
        assertTrue(afterFail.outbound.ok, "outbound stays healthy")
        assertFalse(afterFail.inbound.ok, "inbound now fails")
        assertEquals(1, afterFail.inbound.failures)
    }

    @Test
    fun fasterLaneWinsBetweenLanAndAp() {
        val manager = ConnectionManager()
        manager.upsert(LinkCandidate(id = "lan:a", kind = LinkKind.LAN, available = true, peerDeviceId = "a"))
        manager.upsert(LinkCandidate(id = "ap:a", kind = LinkKind.AP, available = true, peerDeviceId = "a"))

        // Warm-up sets the sampling clock; the second hop measures the rate.
        manager.recordOut("lan:a", bytes = 0, nowMs = 1_000L)
        manager.recordOut("lan:a", bytes = 50_000, nowMs = 2_000L)
        manager.recordIn("lan:a", bytes = 50_000, nowMs = 2_000L)

        manager.recordOut("ap:a", bytes = 0, nowMs = 1_000L)
        manager.recordOut("ap:a", bytes = 300_000, nowMs = 2_000L)
        manager.recordIn("ap:a", bytes = 300_000, nowMs = 2_000L)

        val ranked = manager.ranked(SyncOperation.JOTTER_TEXT, nowMs = 3_000L)
        assertEquals("ap:a", ranked.first().id, "AP measured faster, so it must win")
        assertTrue(ranked.first().throughputBytesPerSec > ranked.last().throughputBytesPerSec)
    }

    @Test
    fun slowerDirectionLimitsThroughput() {
        val manager = ConnectionManager()
        manager.upsert(LinkCandidate(id = "ap:a", kind = LinkKind.AP, available = true, peerDeviceId = "a"))
        manager.recordOut("ap:a", bytes = 0, nowMs = 1_000L)
        manager.recordOut("ap:a", bytes = 400_000, nowMs = 2_000L)
        manager.recordIn("ap:a", bytes = 0, nowMs = 1_000L)
        manager.recordIn("ap:a", bytes = 20_000, nowMs = 2_000L)

        val link = manager.all().single()
        assertEquals(20_000.0, link.throughputBytesPerSec, 1.0)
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
