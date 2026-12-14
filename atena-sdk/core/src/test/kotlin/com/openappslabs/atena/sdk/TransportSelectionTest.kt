/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.selection

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TransportSelectionTest {

    private var now = 1_000_000L

    private fun selector(weights: TransportWeights = TransportWeights()) =
        TransportSelector(weights = { weights }, clock = { now })

    private fun facts(
        eligible: Boolean = true,
        wifi: Boolean = false,
        cellular: Boolean = false,
        losesWifi: Boolean = false,
        rate: Double = 0.0,
        measuredAt: Long = 0L,
        latency: Long? = null,
        blockers: List<String> = emptyList()
    ) = TransportFacts(
        eligible = eligible,
        blockers = blockers,
        usesWifi = wifi,
        usesCellular = cellular,
        losesWifi = losesWifi,
        rateBytesPerSec = rate,
        measuredAt = measuredAt,
        latencyMs = latency
    )

    @Test
    fun `table defaults match the specification`() {
        val w = TransportWeights()
        fun check(method: TransportMethod, base: Double, wifi: Double?, cell: Double?, fast: Double?, loses: Double?) {
            val m = w.of(method)
            assertEquals(base, m.base, "base ${method.id}")
            assertEquals(wifi, m.ifWifi, "wifi ${method.id}")
            assertEquals(cell, m.ifCellular, "cellular ${method.id}")
            assertEquals(fast, m.ifFast, "fast ${method.id}")
            assertEquals(loses, m.losesWifi, "losesWifi ${method.id}")
        }
        check(TransportMethod.P2P_LAN, 1.0, 0.2, null, 0.4, -0.1)
        check(TransportMethod.P2P_AP_PC_HOST, 0.9, 0.2, null, 0.4, -0.1)
        check(TransportMethod.P2P_AP_PHONE_HOST, 0.4, 0.1, -0.2, 0.2, -0.1)
        check(TransportMethod.CLIENT_LAN, 0.5, 0.2, null, 0.4, -0.1)
        check(TransportMethod.CLIENT_AP_PHONE_HOST, 0.4, 0.1, -0.1, 0.2, -0.1)
        check(TransportMethod.CLIENT_AP_PC_HOST, 0.6, 0.2, null, 0.4, -0.1)
        check(TransportMethod.SYNC_P2P_LAN, 0.9, 0.2, null, 0.4, -0.1)
        check(TransportMethod.SYNC_P2P_AP_PC_HOST, 0.8, 0.2, null, 0.4, -0.1)
        check(TransportMethod.SYNC_P2P_AP_PHONE_HOST, 0.5, 0.1, -0.1, 0.2, -0.1)
        check(TransportMethod.P2P_REMOTE, 0.8, 0.3, -0.5, 0.4, -0.1)
        check(TransportMethod.HUB, 0.7, 0.3, -0.4, 0.4, -0.1)
        check(TransportMethod.WIFI_DIRECT, 0.3, null, null, 0.3, -0.1)
        check(TransportMethod.BLUETOOTH, 0.5, null, null, 0.3, -0.1)
    }

    @Test
    fun `null condition does not add anything`() {
        val scorer = TransportScorer(TransportWeights())
        val lan = scorer.score(
            TransportMethod.P2P_LAN,
            facts(wifi = true, cellular = true, losesWifi = true),
            nowMs = now
        )!!
        // p2p_lan: 1.0 + 0.2 (wifi) + null (cellular) - 0.1 (loses wifi)
        assertEquals(1.1, lan.total, 1e-9)
        assertNull(lan.cellular)
        assertEquals(-0.1, lan.losesWifi)
    }

    @Test
    fun `speed bonus needs a fresh measurement`() {
        val scorer = TransportScorer(TransportWeights())
        val fresh = scorer.score(
            TransportMethod.P2P_LAN,
            facts(wifi = true, rate = 40.0 * 1024 * 1024, measuredAt = now - 1_000L),
            nowMs = now
        )!!
        assertEquals(0.4, fresh.fast)
        assertTrue(fresh.speedMeasured)

        val stale = scorer.score(
            TransportMethod.P2P_LAN,
            facts(wifi = true, rate = 40.0 * 1024 * 1024, measuredAt = now - 600_000L),
            nowMs = now
        )!!
        assertNull(stale.fast)
        assertEquals(1.2, stale.total, 1e-9)
    }

    @Test
    fun `slow measurement does not earn the bonus`() {
        val scorer = TransportScorer(TransportWeights())
        val slow = scorer.score(
            TransportMethod.P2P_LAN,
            facts(rate = 5.0 * 1024 * 1024, measuredAt = now - 500L),
            nowMs = now
        )!!
        assertNull(slow.fast)
    }

    @Test
    fun `failure applies penalty and backoff`() {
        val weights = TransportWeights()
        val scorer = TransportScorer(weights)
        assertEquals(0.25, scorer.penaltyFor(1), 1e-9)
        assertEquals(0.5, scorer.penaltyFor(2), 1e-9)
        // capped at maxFailurePenalty
        assertEquals(0.75, scorer.penaltyFor(9), 1e-9)

        val sel = selector(weights)
        val candidates = listOf(
            TransportCandidate(TransportMethod.P2P_LAN, facts(wifi = true), consecutiveFailures = 0),
            TransportCandidate(TransportMethod.HUB, facts(wifi = true))
        )
        val first = sel.plan("phone", candidates)
        assertEquals(TransportMethod.P2P_LAN.id, first.selected)

        sel.reportFailure("phone", TransportMethod.P2P_LAN)
        val afterFailure = sel.plan("phone", candidates)
        // LAN is in backoff, so the selection must move immediately.
        assertEquals(TransportMethod.HUB.id, afterFailure.selected)
        assertTrue(afterFailure.switchedNow)

        now += 6_000L
        val back = sel.plan("phone", candidates)
        // The lane is out of backoff again, but it still carries the failure
        // penalty, so the stable HUB keeps the lane until a success clears it.
        assertEquals(false, back.choice(TransportMethod.P2P_LAN)?.inCooldown)
        assertEquals(TransportMethod.HUB.id, back.selected)
        sel.reportSuccess("phone", TransportMethod.P2P_LAN)
        now += 20_000L
        assertEquals(TransportMethod.P2P_LAN.id, sel.plan("phone", candidates).selected)
    }

    @Test
    fun `hysteresis keeps a slightly worse lane`() {
        // LAN 0.7 vs HUB 0.8: the challenger is better, but only by less than
        // the 0.15 hysteresis, so the current lane must stay.
        val weights = TransportWeights().withMethods(
            mapOf(
                TransportMethod.P2P_LAN.id to MethodWeights(base = 0.5, ifWifi = 0.2),
                TransportMethod.HUB.id to MethodWeights(base = 0.7, ifWifi = 0.1)
            )
        )
        val sel = selector(weights)
        val candidates = listOf(
            TransportCandidate(TransportMethod.P2P_LAN, facts(wifi = true, latency = 5)),
            TransportCandidate(TransportMethod.HUB, facts(wifi = true, latency = 9))
        )
        // Start on the LAN alone, then let the slightly better HUB appear.
        now += 20_000L
        val plan = sel.plan("phone", listOf(candidates.first()))
        assertEquals(TransportMethod.P2P_LAN.id, plan.selected)

        // A challenger within the hysteresis margin must not steal the lane.
        val tighter = listOf(
            TransportCandidate(TransportMethod.P2P_LAN, facts(wifi = true)),
            TransportCandidate(TransportMethod.HUB, facts(wifi = true))
        )
        now += 20_000L
        val held = sel.plan("phone", tighter)
        assertEquals(TransportMethod.P2P_LAN.id, held.selected)
        assertEquals("hysteresis", held.holdReason)
    }

    @Test
    fun `ineligible lane switches immediately ignoring dwell`() {
        val sel = selector()
        val candidates = listOf(
            TransportCandidate(TransportMethod.P2P_LAN, facts(wifi = true)),
            TransportCandidate(TransportMethod.HUB, facts(wifi = true))
        )
        val first = sel.plan("phone", candidates)
        assertEquals(TransportMethod.P2P_LAN.id, first.selected)

        // One second later the LAN lane loses eligibility: no dwell/cool-down.
        now += 1_000L
        val blocked = listOf(
            TransportCandidate(
                TransportMethod.P2P_LAN,
                facts(eligible = false, blockers = listOf("not_available"))
            ),
            TransportCandidate(TransportMethod.HUB, facts(wifi = true))
        )
        val plan = sel.plan("phone", blocked)
        assertEquals(TransportMethod.HUB.id, plan.selected)
        assertTrue(plan.switchedNow)
        assertEquals(listOf("not_available"), plan.choice(TransportMethod.P2P_LAN)?.blockers)
    }

    @Test
    fun `min dwell blocks a better lane until it expires`() {
        // Make the AP lane clearly better so hysteresis is not the reason.
        val weights = TransportWeights().withMethods(
            mapOf(
                TransportMethod.CLIENT_LAN.id to MethodWeights(base = 0.5, ifWifi = 0.2),
                TransportMethod.CLIENT_AP_PC_HOST.id to MethodWeights(base = 2.0, ifWifi = 0.2)
            )
        )
        val sel = selector(weights)
        val started = listOf(
            TransportCandidate(TransportMethod.CLIENT_LAN, TransportFacts(usesWifi = true, eligible = true)),
            TransportCandidate(
                TransportMethod.CLIENT_AP_PC_HOST,
                TransportFacts(eligible = false, blockers = listOf("not_available"))
            )
        )
        assertEquals(TransportMethod.CLIENT_LAN.id, sel.plan("tablet", started).selected)

        now += 2_000L
        val challenger = listOf(
            TransportCandidate(TransportMethod.CLIENT_LAN, TransportFacts(usesWifi = true, eligible = true)),
            TransportCandidate(TransportMethod.CLIENT_AP_PC_HOST, TransportFacts(usesWifi = true, eligible = true))
        )
        val plan = sel.plan("tablet", challenger)
        assertEquals(TransportMethod.CLIENT_LAN.id, plan.selected)
        assertEquals("min_dwell", plan.holdReason)

        now += 20_000L
        val after = sel.plan("tablet", challenger)
        assertEquals(TransportMethod.CLIENT_AP_PC_HOST.id, after.selected)
        assertTrue(after.switchedNow)
    }

    @Test
    fun `no usable lane selects nothing but explains why`() {
        val sel = selector()
        val plan = sel.plan(
            "laptop",
            listOf(
                TransportCandidate(TransportMethod.HUB, TransportFacts(eligible = false, blockers = listOf("hub_not_configured"))),
                TransportCandidate(TransportMethod.P2P_LAN, TransportFacts(eligible = false, blockers = listOf("no_peers")))
            )
        )
        assertNull(plan.selected)
        assertEquals(2, plan.candidates.size)
        assertTrue(plan.candidates.all { !it.eligible })
        assertNotNull(plan.candidates.first().blockers.ifEmpty { null })
    }

    @Test
    fun `selection is independent per peer`() {
        val sel = selector()
        val forPhone = listOf(
            TransportCandidate(TransportMethod.P2P_LAN, facts(wifi = true)),
            TransportCandidate(TransportMethod.HUB, facts(wifi = true))
        )
        val forLaptop = listOf(
            TransportCandidate(TransportMethod.HUB, facts(wifi = true))
        )
        assertEquals(TransportMethod.P2P_LAN.id, sel.plan("phone", forPhone).selected)
        assertEquals(TransportMethod.HUB.id, sel.plan("laptop", forLaptop).selected)
        assertEquals(TransportMethod.P2P_LAN, sel.current("phone"))
        assertEquals(TransportMethod.HUB, sel.current("laptop"))
    }

    @Test
    fun `runtime weights change the winner without restart`() {
        var weights = TransportWeights()
        val sel = TransportSelector(weights = { weights }, clock = { now })
        val candidates = listOf(
            TransportCandidate(TransportMethod.P2P_LAN, facts(wifi = true)),
            TransportCandidate(TransportMethod.HUB, facts(wifi = true))
        )
        assertEquals(TransportMethod.P2P_LAN.id, sel.plan("phone", candidates).selected)

        weights = weights.withMethods(
            mapOf(
                TransportMethod.P2P_LAN.id to MethodWeights(base = 0.1, ifWifi = 0.0, losesWifi = -0.1),
                TransportMethod.HUB.id to MethodWeights(base = 2.0, ifWifi = 0.0, losesWifi = -0.1)
            )
        )
        now += 30_000L
        assertEquals(TransportMethod.HUB.id, sel.plan("phone", candidates).selected)
    }

    @Test
    fun `snapshot round trip keeps the current lane`() {
        val sel = selector()
        val candidates = listOf(
            TransportCandidate(TransportMethod.P2P_LAN, facts(wifi = true)),
            TransportCandidate(TransportMethod.HUB, facts(wifi = true))
        )
        sel.plan("phone", candidates)
        sel.reportFailure("phone", TransportMethod.HUB)

        val restored = selector()
        restored.restore(sel.snapshot())
        assertEquals(TransportMethod.P2P_LAN, restored.current("phone"))
        assertEquals(1, restored.snapshot().peers["phone"]?.failures?.get("hub"))
    }

    @Test
    fun `history records the switches with a reason`() {
        val sel = selector()
        val withLan = listOf(
            TransportCandidate(TransportMethod.P2P_LAN, facts(wifi = true)),
            TransportCandidate(TransportMethod.HUB, facts(wifi = true))
        )
        sel.plan("phone", withLan)
        now += 20_000L
        sel.plan(
            "phone",
            listOf(
                TransportCandidate(TransportMethod.P2P_LAN, facts(eligible = false, blockers = listOf("not_available"))),
                TransportCandidate(TransportMethod.HUB, facts(wifi = true))
            )
        )
        val history = sel.history("phone")
        assertEquals(2, history.size)
        assertEquals(TransportMethod.P2P_LAN.id, history.last().from)
        assertEquals(TransportMethod.HUB.id, history.last().to)
        assertEquals("current_ineligible", history.last().reason)
    }
}
