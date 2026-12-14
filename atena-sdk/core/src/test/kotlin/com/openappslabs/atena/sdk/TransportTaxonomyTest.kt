/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk

import com.openappslabs.atena.sdk.selection.TransportMedium
import com.openappslabs.atena.sdk.selection.TransportMethod
import com.openappslabs.atena.sdk.selection.TransportRole
import com.openappslabs.atena.sdk.selection.transportLabel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class TransportTaxonomyTest {

    @Test
    fun `each method has the expected medium and role`() {
        val expected = mapOf(
            TransportMethod.P2P_LAN to (TransportMedium.LAN to TransportRole.P2P),
            TransportMethod.CLIENT_LAN to (TransportMedium.LAN to TransportRole.CLIENT_SERVER),
            TransportMethod.P2P_AP_PC_HOST to (TransportMedium.AP to TransportRole.P2P),
            TransportMethod.P2P_AP_PHONE_HOST to (TransportMedium.AP to TransportRole.P2P),
            TransportMethod.CLIENT_AP_PC_HOST to (TransportMedium.AP to TransportRole.CLIENT_SERVER),
            TransportMethod.CLIENT_AP_PHONE_HOST to (TransportMedium.AP to TransportRole.CLIENT_SERVER),
            TransportMethod.SYNC_P2P_LAN to (TransportMedium.LAN to TransportRole.P2P),
            TransportMethod.SYNC_P2P_AP_PC_HOST to (TransportMedium.AP to TransportRole.P2P),
            TransportMethod.SYNC_P2P_AP_PHONE_HOST to (TransportMedium.AP to TransportRole.P2P),
            TransportMethod.P2P_REMOTE to (TransportMedium.INTERNET to TransportRole.P2P),
            TransportMethod.HUB to (TransportMedium.INTERNET to TransportRole.HUB),
            TransportMethod.WIFI_DIRECT to (TransportMedium.WIFI_DIRECT to TransportRole.P2P),
            TransportMethod.BLUETOOTH to (TransportMedium.BLUETOOTH to TransportRole.P2P)
        )
        assertEquals(TransportMethod.entries.toSet(), expected.keys)
        for ((method, pair) in expected) {
            assertEquals(pair.first, method.medium, "medium ${method.id}")
            assertEquals(pair.second, method.role, "role ${method.id}")
        }
    }

    @Test
    fun `display labels combine medium and role`() {
        assertEquals("LAN · P2P", TransportMethod.P2P_LAN.displayLabel)
        assertEquals("LAN · Cliente/Servidor", TransportMethod.CLIENT_LAN.displayLabel)
        assertEquals("Internet · P2P", TransportMethod.P2P_REMOTE.displayLabel)
        assertEquals("Internet · HUB", TransportMethod.HUB.displayLabel)
        assertEquals("Wi-Fi Direct · P2P", TransportMethod.WIFI_DIRECT.displayLabel)
        assertEquals("Bluetooth · P2P", TransportMethod.BLUETOOTH.displayLabel)
        assertEquals("AP · P2P (PC hospeda)", TransportMethod.P2P_AP_PC_HOST.displayLabel)
        assertEquals(
            "AP · Cliente/Servidor (celular hospeda)",
            TransportMethod.CLIENT_AP_PHONE_HOST.displayLabel
        )
        assertEquals("LAN · P2P (Sync)", TransportMethod.SYNC_P2P_LAN.displayLabel)
        assertEquals("AP · P2P (Sync, PC hospeda)", TransportMethod.SYNC_P2P_AP_PC_HOST.displayLabel)
        assertEquals(
            "AP · P2P (Sync, celular hospeda)",
            TransportMethod.SYNC_P2P_AP_PHONE_HOST.displayLabel
        )
    }

    @Test
    fun `transportLabel resolves lane ids and legacy toggle names`() {
        assertEquals("LAN · Cliente/Servidor", transportLabel("client_lan"))
        assertEquals("Internet · HUB", transportLabel("hub"))
        assertEquals("Wi-Fi Direct · P2P", transportLabel("wifi_direct"))
        assertEquals("Bluetooth · P2P", transportLabel("bluetooth"))
        assertEquals("LAN", transportLabel("lan"))
        assertEquals("hub_custom", transportLabel(" hub_custom "))
    }

    @Test
    fun `medium and role ids round-trip`() {
        for (medium in TransportMedium.entries) {
            assertNotNull(TransportMedium.fromId(medium.id))
        }
        for (role in TransportRole.entries) {
            assertNotNull(TransportRole.fromId(role.id))
        }
    }
}
