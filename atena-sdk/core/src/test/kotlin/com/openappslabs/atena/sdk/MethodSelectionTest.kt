/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk

import com.openappslabs.atena.sdk.engine.SelectionPolicy
import com.openappslabs.atena.sdk.engine.SyncMethodCandidate
import com.openappslabs.atena.sdk.engine.SyncMethodSelector
import com.openappslabs.atena.sdk.engine.SyncMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MethodSelectionTest {

    private fun candidates(
        serviceAvailable: Boolean = true,
        embeddedAvailable: Boolean = true,
        hubAvailable: Boolean = true
    ) = listOf(
        SyncMethodCandidate(
            mode = SyncMode.SERVICE,
            available = serviceAvailable,
            healthy = serviceAvailable,
            reason = if (serviceAvailable) null else "service_unreachable"
        ),
        SyncMethodCandidate(
            mode = SyncMode.EMBEDDED,
            available = embeddedAvailable,
            healthy = embeddedAvailable
        ),
        SyncMethodCandidate(
            mode = SyncMode.HUB,
            available = hubAvailable,
            healthy = hubAvailable
        )
    )

    @Test
    fun autoPrefersServiceAndSuppressesOtherMethods() {
        val selector = SyncMethodSelector(clock = { 1_000L })
        val plan = selector.plan(SelectionPolicy.AUTO, candidates())
        assertEquals(SyncMode.SERVICE, plan.selected)
        assertEquals(listOf(SyncMode.SERVICE), plan.effectiveModes)
        assertEquals("service_preferred", plan.reason)
    }

    @Test
    fun autoFallsBackToEmbeddedThenHubWhenServiceUnavailable() {
        val selector = SyncMethodSelector(clock = { 1_000L })
        val noService = selector.plan(
            SelectionPolicy.AUTO,
            candidates(serviceAvailable = false, embeddedAvailable = true, hubAvailable = true)
        )
        assertEquals(SyncMode.EMBEDDED, noService.selected)
        assertEquals(listOf(SyncMode.EMBEDDED, SyncMode.HUB), noService.effectiveModes)

        val hubOnly = selector.plan(
            SelectionPolicy.AUTO,
            candidates(serviceAvailable = false, embeddedAvailable = false, hubAvailable = true)
        )
        assertEquals(SyncMode.HUB, hubOnly.selected)
        assertEquals(listOf(SyncMode.HUB), hubOnly.effectiveModes)
    }

    @Test
    fun manualPolicyFollowsConfiguredOrder() {
        val selector = SyncMethodSelector(clock = { 1_000L })
        val plan = selector.plan(
            policy = SelectionPolicy.MANUAL,
            candidates = candidates(),
            manualOrder = listOf(SyncMode.HUB, SyncMode.SERVICE)
        )
        assertEquals(SyncMode.HUB, plan.selected)
        assertEquals(SyncMode.HUB, plan.effectiveModes.first())
        assertTrue(plan.reason.startsWith("manual_order:"))
        assertTrue(plan.isActive(SyncMode.SERVICE))
    }

    @Test
    fun failureBackoffTemporarilyExcludesMethodAndExpires() {
        var now = 1_000L
        val selector = SyncMethodSelector(clock = { now })
        val first = selector.plan(SelectionPolicy.AUTO, candidates())
        assertEquals(SyncMode.SERVICE, first.selected)

        selector.reportFailure(SyncMode.SERVICE)
        val backedOff = selector.plan(SelectionPolicy.AUTO, candidates())
        assertEquals(SyncMode.EMBEDDED, backedOff.selected)
        assertFalse(backedOff.isActive(SyncMode.SERVICE))

        // Long after the exponential backoff (cap is a few minutes), the
        // service becomes eligible again and AUTO switches back.
        now += 60 * 60 * 1000L
        val recovered = selector.plan(SelectionPolicy.AUTO, candidates())
        assertEquals(SyncMode.SERVICE, recovered.selected)
        assertTrue(recovered.isActive(SyncMode.SERVICE))
    }

    @Test
    fun snapshotPreservesSelectionAndFailuresAcrossRestart() {
        var now = 1_000L
        val selector = SyncMethodSelector(clock = { now })
        selector.plan(SelectionPolicy.AUTO, candidates(serviceAvailable = false))
        selector.reportFailure(SyncMode.HUB)
        val snapshot = selector.snapshot()
        assertEquals(SyncMode.EMBEDDED.name, snapshot.current)
        assertEquals(1, snapshot.failures[SyncMode.HUB.name])

        val restored = SyncMethodSelector(clock = { now })
        restored.restore(snapshot)
        assertEquals(SyncMode.EMBEDDED.name, restored.snapshot().current)
        assertEquals(1, restored.snapshot().failures[SyncMode.HUB.name])
    }
}
