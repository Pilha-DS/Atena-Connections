/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import com.openappslabs.atena.sdk.selection.NetworkFacts
import com.openappslabs.atena.sdk.selection.NetworkFactsProvider

/**
 * Android network facts from the network that actually carries the traffic.
 *
 * The important asymmetry: a *local* P2P LAN lane is free even when the phone
 * is on mobile data. Only lanes that leave the local network (hub, remote P2P)
 * inherit the cellular/metered cost, so callers must use these facts for the
 * lane interface, not for the device's default route alone.
 */
class AndroidNetworkFacts(context: Context) : NetworkFactsProvider {

    private val manager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    override fun current(): NetworkFacts {
        val network = manager?.activeNetwork ?: return NetworkFacts.UNKNOWN
        val capabilities = manager.getNetworkCapabilities(network) ?: return NetworkFacts.UNKNOWN
        val properties = manager.getLinkProperties(network)
        val cellular = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        val wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val ethernet = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        val vpn = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        // Hotspot detection is not reliable across Android versions; the
        // interface classification (Wi-Fi/Ethernet/cellular) is authoritative.
        val hotspot = false
        return NetworkFacts(
            interfaceName = properties?.interfaceName,
            wifi = wifi,
            cellular = cellular,
            metered = metered,
            ethernet = ethernet,
            vpn = vpn,
            hotspot = hotspot
        )
    }

    /** True when the current route is free enough to move heavy content. */
    fun allowsHeavy(): Boolean = current().allowsHeavy

    /** `LinkProperties` of the active network, for callers that need addresses. */
    fun linkProperties(): LinkProperties? =
        manager?.activeNetwork?.let { manager.getLinkProperties(it) }
}
