/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * Whether a sync pass is worth starting right now.
 *
 * Embedded/daemon sync runs on the LAN and costs almost nothing; the hub may
 * be reached over mobile data. The app decides the policy; this only reports
 * the facts Android exposes.
 */
class AndroidNetworkCost(context: Context) {

    private val manager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    fun isOnline(): Boolean = capabilities()?.let {
        it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } ?: false

    /**
     * Mobile data or a metered hotspot: the hub may cost the user money.
     * Default policy treats cellular as disallowed even if the OS does not
     * flag it as metered, so check the transport too.
     */
    fun isMetered(): Boolean = capabilities()?.let {
        it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
            !it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    } ?: false

    /** True only on clearly unmetered Wi-Fi/Ethernet (default SDK policy). */
    fun allowsByDefault(): Boolean = capabilities()?.let {
        val local = it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        val cellular = it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        val unmetered = it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val vpn = it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        local && !cellular && unmetered && !vpn
    } ?: false

    /** `"wifi"`, `"ethernet"`, `"cellular"`, `"none"`. */
    fun activeTransport(): String {
        val capabilities = capabilities() ?: return "none"
        return when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            else -> "other"
        }
    }

    private fun capabilities(): NetworkCapabilities? {
        val network = manager?.activeNetwork ?: return null
        return manager.getNetworkCapabilities(network)
    }
}
