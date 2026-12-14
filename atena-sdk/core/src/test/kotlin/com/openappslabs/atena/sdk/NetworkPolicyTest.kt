/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk

import com.openappslabs.atena.sdk.client.AppStreamClient
import com.openappslabs.atena.sdk.hub.HubClient
import com.openappslabs.atena.sdk.network.NetworkEndpoints
import com.openappslabs.atena.sdk.network.NetworkGate
import com.openappslabs.atena.sdk.network.NetworkPolicy
import com.openappslabs.atena.sdk.network.NetworkScope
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
    fun loopbackServiceRemainsReachableWhileMobileDataIsBlocked() = runBlocking {
        TestSyncServer().start().use { server ->
            val blockedFacts = NetworkFactsProvider { cellular }
            val gate = NetworkGate(facts = blockedFacts)
            assertFalse(gate.allowed())
            val client = AppStreamClient(networkGate = gate)
            try {
                assertTrue(client.ping(server.baseUrl, server.token))
                assertNotNull(client.list(server.baseUrl, server.token))
                assertTrue(server.requests.get() > 0)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun remoteEndpointIsStillBlockedByPolicyAndLoopbackIsNot() = runBlocking {
        TestSyncServer().start().use { server ->
            val blockedFacts = NetworkFactsProvider { cellular }
            val client = AppStreamClient(networkGate = NetworkGate(facts = blockedFacts))
            try {
                val remote = "http://203.0.113.10:18765"
                assertFalse(client.ping(remote, server.token))
                assertNull(client.list(remote, server.token))
                assertEquals(0, server.requests.get())
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun blockedGatePreventsHubClientFromCallingRemoteHub() = runBlocking {
        TestSyncServer().start().use { server ->
            val blockedFacts = NetworkFactsProvider { cellular }
            val hub = HubClient("http://203.0.113.10", networkGate = NetworkGate(facts = blockedFacts))
            try {
                // Remote hub: no request should leave the device.
                assertFalse(hub.ping(server.token))
                assertEquals(0, server.requests.get())
            } finally {
                hub.close()
            }
        }
    }

    @Test
    fun endpointClassificationSeparatesLoopbackLanApAndInternet() {
        assertEquals(NetworkScope.LOOPBACK, NetworkEndpoints.scopeOf("http://localhost:18765"))
        assertEquals(NetworkScope.LOOPBACK, NetworkEndpoints.scopeOf("http://127.0.0.1:18765/v1/apps"))
        assertEquals(NetworkScope.LOOPBACK, NetworkEndpoints.scopeOf("http://[::1]:18765"))
        assertEquals(NetworkScope.LOOPBACK, NetworkEndpoints.scopeOf("https://127.1.2.3"))

        assertEquals(NetworkScope.LOCAL, NetworkEndpoints.scopeOf("http://192.168.0.10:18765"))
        assertEquals(NetworkScope.LOCAL, NetworkEndpoints.scopeOf("http://10.42.0.1:18765"))
        assertEquals(NetworkScope.LOCAL, NetworkEndpoints.scopeOf("http://172.16.5.4:18765"))
        assertEquals(NetworkScope.LOCAL, NetworkEndpoints.scopeOf("http://169.254.10.2:18765"))
        assertEquals(NetworkScope.LOCAL, NetworkEndpoints.scopeOf("http://[fe80::1]:18765"))
        assertEquals(NetworkScope.LOCAL, NetworkEndpoints.scopeOf("http://[fd00::1]:18765"))
        assertEquals(NetworkScope.LOCAL, NetworkEndpoints.scopeOf("http://device.local:18765"))

        assertEquals(NetworkScope.REMOTE, NetworkEndpoints.scopeOf("https://hub.atena.example"))
        assertEquals(NetworkScope.REMOTE, NetworkEndpoints.scopeOf("https://203.0.113.10"))
        assertEquals(NetworkScope.REMOTE, NetworkEndpoints.scopeOf("http://8.8.8.8"))
        assertEquals(NetworkScope.REMOTE, NetworkEndpoints.scopeOf("http://172.32.0.1"))
        assertEquals(NetworkScope.REMOTE, NetworkEndpoints.scopeOf("https://fd.example.com"))
        assertEquals(NetworkScope.REMOTE, NetworkEndpoints.scopeOf("https://fcbarcelona.com"))
    }

    @Test
    fun localAndLoopbackEndpointsAllowedButRemoteStillUsesPolicy() {
        val cellularGate = NetworkGate(facts = NetworkFactsProvider { cellular })
        assertTrue(cellularGate.allowsEndpoint("http://127.0.0.1:18765"))
        assertTrue(cellularGate.allowsEndpoint("http://localhost:18765"))
        assertTrue(cellularGate.allowsEndpoint("http://192.168.1.20:18765"))
        assertTrue(cellularGate.allowsEndpoint("http://10.42.0.5:18765"))
        assertFalse(cellularGate.allowsEndpoint("https://hub.example.com"))
        assertEquals(
            "mobile_data_disabled",
            cellularGate.checkEndpoint("https://203.0.113.10").reason
        )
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
