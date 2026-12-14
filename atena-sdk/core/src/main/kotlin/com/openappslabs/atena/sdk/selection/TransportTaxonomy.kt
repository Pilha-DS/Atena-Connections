/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.selection

/**
 * Physical network a transport lane rides on.
 *
 * The medium is the first level of the taxonomy shown to users and clients;
 * [TransportRole] is the second level (how the two sides talk inside that
 * medium). Keeping them separate is what lets the UI say "LAN · P2P" or
 * "AP · Cliente/Servidor" instead of a mixed list of technologies.
 */
enum class TransportMedium(val id: String, val label: String) {
    LAN("lan", "LAN"),
    AP("ap", "AP"),
    INTERNET("internet", "Internet"),
    WIFI_DIRECT("wifi_direct", "Wi-Fi Direct"),
    BLUETOOTH("bluetooth", "Bluetooth");

    companion object {
        fun fromId(raw: String): TransportMedium? =
            entries.firstOrNull { it.id == raw.trim().lowercase().replace('-', '_') }
    }
}

/**
 * Topology used inside a [TransportMedium].
 *
 * - [P2P]: the apps talk directly to each other (embedded mode, no daemon).
 * - [CLIENT_SERVER]: the local Atena Sync daemon is the server/client that
 *   talks to the other side.
 * - [HUB]: traffic is stored and relayed by the remote Atena Hub.
 */
enum class TransportRole(val id: String, val label: String) {
    P2P("p2p", "P2P"),
    CLIENT_SERVER("client_server", "Cliente/Servidor"),
    HUB("hub", "HUB");

    companion object {
        fun fromId(raw: String): TransportRole? =
            entries.firstOrNull { it.id == raw.trim().lowercase().replace('-', '_') }
    }
}

/**
 * Human label (`LAN · Cliente/Servidor`, `Internet · HUB`, …) for a lane id
 * returned by the SDK/daemon. Unknown values are returned trimmed and unchanged
 * so diagnostics never lose information.
 */
fun transportLabel(raw: String): String {
    val trimmed = raw.trim()
    TransportMethod.fromId(trimmed)?.let { return it.displayLabel }
    return when (trimmed.lowercase().replace('-', '_')) {
        "lan" -> TransportMedium.LAN.label
        "ap" -> TransportMedium.AP.label
        "internet" -> TransportMedium.INTERNET.label
        "wifi_direct" -> "${TransportMedium.WIFI_DIRECT.label} · ${TransportRole.P2P.label}"
        "bluetooth" -> "${TransportMedium.BLUETOOTH.label} · ${TransportRole.P2P.label}"
        "embedded" -> "Embarcado"
        else -> trimmed
    }
}
