/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 *
 * Atena Sync is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * Atena Sync is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with Atena Sync.
 * If not, see <https://www.gnu.org/licenses/>.
 */

package com.openappslabs.sync

import java.util.concurrent.ConcurrentHashMap

/**
 * Which remote transports the daemon may use. Loopback app↔daemon is always on.
 *
 * Defaults: LAN + hub-over-Wi‑Fi on; hub-over-cellular off; Wi‑Fi Direct /
 * Bluetooth off (not implemented yet).
 */
class TransportPolicy {

    private val enabled = ConcurrentHashMap<String, Boolean>().apply {
        put(ID_LAN, true)
        put(ID_HUB_WIFI, true)
        put(ID_HUB_CELLULAR, false)
        put(ID_WIFI_DIRECT, false)
        put(ID_BLUETOOTH, false)
    }

    fun isEnabled(kind: LinkKind): Boolean = when (kind) {
        // The private AP is a local lane too; it follows the same toggle.
        LinkKind.LAN, LinkKind.AP -> enabled[ID_LAN] == true
        LinkKind.HUB_WIFI -> enabled[ID_HUB_WIFI] == true
        LinkKind.HUB_CELLULAR -> enabled[ID_HUB_CELLULAR] == true
        LinkKind.WIFI_DIRECT -> enabled[ID_WIFI_DIRECT] == true
        LinkKind.BLUETOOTH -> enabled[ID_BLUETOOTH] == true
    }

    fun isEnabled(id: String): Boolean = enabled[normalizeId(id)] == true

    fun snapshot(): Map<String, Boolean> = TRANSPORT_IDS.associateWith { enabled[it] == true }

    fun apply(updates: Map<String, Boolean?>) {
        for ((raw, value) in updates) {
            if (value == null) continue
            val id = normalizeId(raw) ?: continue
            if (id !in TRANSPORT_IDS) continue
            enabled[id] = value
        }
    }

    fun loadFromCsv(csv: String?) {
        if (csv.isNullOrBlank()) return
        val wanted = csv.split(',')
            .map { it.trim().lowercase().replace('-', '_') }
            .filter { it.isNotEmpty() }
            .toSet()
        if (wanted.isEmpty()) return
        for (id in TRANSPORT_IDS) {
            enabled[id] = id in wanted || id.replace('_', '-') in wanted
        }
    }

    fun loadFromDatabase(database: Database) {
        val raw = database.transportFlags() ?: return
        val parts = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return
        for (id in TRANSPORT_IDS) {
            enabled[id] = false
        }
        for (part in parts) {
            val id = normalizeId(part) ?: continue
            enabled[id] = true
        }
    }

    fun persist(database: Database) {
        val csv = TRANSPORT_IDS.filter { enabled[it] == true }.joinToString(",")
        database.setTransportFlags(csv)
    }

    fun toDtoList(
        connections: ConnectionManager,
        hubConfigured: Boolean,
        network: NetworkKind
    ): List<TransportDto> {
        return TRANSPORT_IDS.map { id ->
            val kind = idToKind(id)
            val enabledFlag = enabled[id] == true
            val implemented = id in IMPLEMENTED_IDS
            val (available, reason) = when {
                !implemented -> false to "not_implemented"
                !enabledFlag -> false to "disabled"
                id == ID_LAN -> {
                    val hasPeer = connections.all().any { it.kind == LinkKind.LAN && it.available }
                    if (hasPeer) true to "ok" else false to "no_peers"
                }
                id == ID_HUB_WIFI -> when {
                    !hubConfigured -> false to "hub_not_configured"
                    network == NetworkKind.CELLULAR -> false to "network_is_cellular"
                    else -> true to "ok"
                }
                id == ID_HUB_CELLULAR -> when {
                    !hubConfigured -> false to "hub_not_configured"
                    network != NetworkKind.CELLULAR -> false to "network_not_cellular"
                    else -> true to "ok"
                }
                else -> false to "not_implemented"
            }
            TransportDto(
                id = id,
                enabled = enabledFlag,
                available = available && enabledFlag,
                reason = reason,
                implemented = implemented
            )
        }
    }

    companion object {
        const val ID_LAN = "lan"
        const val ID_HUB_WIFI = "hub_wifi"
        const val ID_HUB_CELLULAR = "hub_cellular"
        const val ID_WIFI_DIRECT = "wifi_direct"
        const val ID_BLUETOOTH = "bluetooth"

        val TRANSPORT_IDS = listOf(
            ID_LAN, ID_HUB_WIFI, ID_HUB_CELLULAR, ID_WIFI_DIRECT, ID_BLUETOOTH
        )

        private val IMPLEMENTED_IDS = setOf(ID_LAN, ID_HUB_WIFI, ID_HUB_CELLULAR)

        fun normalizeId(raw: String): String? {
            val id = raw.trim().lowercase().replace('-', '_')
            return if (id in TRANSPORT_IDS) id else null
        }

        fun idToKind(id: String): LinkKind? = when (id) {
            ID_LAN -> LinkKind.LAN
            ID_HUB_WIFI -> LinkKind.HUB_WIFI
            ID_HUB_CELLULAR -> LinkKind.HUB_CELLULAR
            ID_WIFI_DIRECT -> LinkKind.WIFI_DIRECT
            ID_BLUETOOTH -> LinkKind.BLUETOOTH
            else -> null
        }
    }
}

enum class NetworkKind {
    WIFI_OR_ETHERNET,
    CELLULAR,
    UNKNOWN
}

/** Detects metered/cellular networks on Android. */
object NetworkDetector {
    @Volatile
    private var appContext: android.content.Context? = null

    fun bind(context: android.content.Context) {
        appContext = context.applicationContext
    }

    fun current(): NetworkKind {
        val context = appContext ?: return NetworkKind.WIFI_OR_ETHERNET
        val cm = context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
            as? android.net.ConnectivityManager ?: return NetworkKind.UNKNOWN
        val network = cm.activeNetwork ?: return NetworkKind.UNKNOWN
        val caps = cm.getNetworkCapabilities(network) ?: return NetworkKind.UNKNOWN
        return when {
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) ->
                NetworkKind.CELLULAR
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ->
                NetworkKind.WIFI_OR_ETHERNET
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) ->
                NetworkKind.WIFI_OR_ETHERNET
            else -> NetworkKind.UNKNOWN
        }
    }
}
