/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk

import com.openappslabs.atena.sdk.client.AppStreamClient
import com.openappslabs.atena.sdk.hub.HubClient
import com.openappslabs.atena.sdk.network.NetworkGate
import com.openappslabs.atena.sdk.network.NetworkPolicy
import com.openappslabs.atena.sdk.selection.NetworkFacts
import com.openappslabs.atena.sdk.selection.NetworkFactsProvider
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NetworkPolicyTest {

    private val wifi = NetworkFacts(interfaceName = "wlan0", wifi = true)
    private val cellular = NetworkFacts(interfaceName = "rmnet0", cellular = true, metered = true)
    private val meteredWifi = NetworkFacts(interfaceName = "wlan0", wifi = true, metered = true)
    private val ethernet = NetworkFacts(interfaceName = "eth0", ethernet = true)
    private val vpn = NetworkFacts(interfaceName = "tun0", wifi = true, vpn = true)
    private val unknown = NetworkFacts.UNKNOWN

    @Test
    fun defaultPolicyAllowsOnlyUnmeteredWifiAndEthernet() {
        val policy = NetworkPolicy.WIFI_ONLY
        assertTrue(NetworkGate.evaluate(wifi, policy).allowed)
        assertTrue(NetworkGate.evaluate(ethernet, policy).allowed)

        val cell = NetworkGate.evaluate(cellular, policy)
        assertFalse(cell.allowed)
        assertEquals("mobile_data_disabled", cell.reason)

        val metered = NetworkGate.evaluate(meteredWifi, policy)
        assertFalse(metered.allowed)
        assertEquals("metered_network_disabled", metered.reason)

        val vpnDecision = NetworkGate.evaluate(vpn, policy)
        assertFalse(vpnDecision.allowed)
        assertEquals("vpn_network_restricted", vpnDecision.reason)

        val unknownDecision = NetworkGate.evaluate(unknown, policy)
        assertFalse(unknownDecision.allowed)
        assertEquals("network_unknown", unknownDecision.reason)
    }

    @Test
    fun mobileDataRequiresExplicitOptIn() {
        val policy = NetworkPolicy(allowMobileData = true)
        assertTrue(NetworkGate.evaluate(cellular, policy).allowed)
        assertTrue(NetworkGate.evaluate(wifi, policy).allowed)
        // A metered Wi-Fi network is still blocked: allowMobileData only
        // concerns the cellular route.
        assertFalse(NetworkGate.evaluate(meteredWifi, policy).allowed)
    }

    @Test
    fun mostRestrictivePolicyWins() {
        val developer = NetworkPolicy(allowMobileData = true, allowMetered = true)
        val user = NetworkPolicy(allowMobileData = false, allowMetered = true)
        val effective = developer.intersect(user)
        assertFalse(effective.allowMobileData)
        assertTrue(effective.allowMetered)
        assertFalse(effective.allowUnknown)
    }

    @Test
    fun blockedGatePreventsAppStreamClientFromReachingServer() = runBlocking {
        TestSyncServer().start().use { server ->
            val blockedFacts = NetworkFactsProvider { cellular }
            val client = AppStreamClient(networkGate = NetworkGate(facts = blockedFacts))
            try {
                assertFalse(client.ping(server.baseUrl, server.token))
                assertNull(client.list(server.baseUrl, server.token))
                assertEquals(0, server.requests.get())
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun blockedGatePreventsHubClientPreferenceCalls() = runBlocking {
        TestSyncServer().start().use { server ->
            val blockedFacts = NetworkFactsProvider { cellular }
            val hub = HubClient(server.baseUrl, networkGate = NetworkGate(facts = blockedFacts))
            try {
                // No request should leave the device while the policy blocks it.
                assertFalse(hub.ping(server.token))
                assertEquals(0, server.requests.get())
            } finally {
                hub.close()
            }
        }
    }

    @Test
    fun wifiMigrationMidTransferIsObservedByGate() {
        var facts = wifi
        val gate = NetworkGate(facts = NetworkFactsProvider { facts })
        assertTrue(gate.allowed())
        facts = cellular
        val decision = gate.check()
        assertFalse(decision.allowed)
        assertNotNull(decision.reason)
        facts = wifi
        assertTrue(gate.allowed())
    }
}
