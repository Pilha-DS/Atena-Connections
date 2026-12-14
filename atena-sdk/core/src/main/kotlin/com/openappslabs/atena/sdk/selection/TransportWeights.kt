/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.selection

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Identity of a transport lane, not of the technology behind it.
 *
 * The same wire (Wi-Fi, hotspot, internet) can produce two lanes with very
 * different costs, so what the selector ranks is the *lane*:
 *
 * | id | who carries the traffic |
 * | --- | --- |
 * | `p2p_lan` | app's own server, peer on the shared router/Wi-Fi |
 * | `p2p_ap_pc_host` | app's own server, peer joined the PC's access point |
 * | `p2p_ap_phone_host` | app's own server, peer joined the phone's hotspot |
 * | `client_lan` | Atena Sync daemon, peer on the shared router/Wi-Fi |
 * | `client_ap_pc_host` | Atena Sync daemon, peer joined the PC's access point |
 * | `client_ap_phone_host` | Atena Sync daemon, peer joined the phone's hotspot |
 * | `sync_p2p_lan` | Atena Sync daemon, direct P2P on the shared router/Wi-Fi |
 * | `sync_p2p_ap_pc_host` | Atena Sync daemon P2P, peer joined the PC's access point |
 * | `sync_p2p_ap_phone_host` | Atena Sync daemon P2P, peer joined the phone's hotspot |
 * | `p2p_remote` | rendezvous through the hub, datagrams direct when possible |
 * | `hub` | the hub stores and relays the streams |
 * | `wifi_direct` | Wi-Fi Direct (declared, not implemented yet) |
 * | `bluetooth` | Bluetooth (declared, not implemented yet) |
 *
 * The AP lanes are named after **who hosts the access point**, so both ends
 * agree on the id regardless of which device is evaluating.
 */
@Serializable
enum class TransportMethod(val id: String) {
    P2P_LAN("p2p_lan"),
    P2P_AP_PC_HOST("p2p_ap_pc_host"),
    P2P_AP_PHONE_HOST("p2p_ap_phone_host"),
    CLIENT_LAN("client_lan"),
    CLIENT_AP_PC_HOST("client_ap_pc_host"),
    CLIENT_AP_PHONE_HOST("client_ap_phone_host"),
    SYNC_P2P_LAN("sync_p2p_lan"),
    SYNC_P2P_AP_PC_HOST("sync_p2p_ap_pc_host"),
    SYNC_P2P_AP_PHONE_HOST("sync_p2p_ap_phone_host"),
    P2P_REMOTE("p2p_remote"),
    HUB("hub"),
    WIFI_DIRECT("wifi_direct"),
    BLUETOOTH("bluetooth");

    /** True when the lane lives inside the app (EMBEDDED method). */
    val isPeerToPeer: Boolean
        get() = this == P2P_LAN || this == P2P_AP_PC_HOST || this == P2P_AP_PHONE_HOST

    /** True when the lane is the daemon's own P2P transport. */
    val isSyncPeerToPeer: Boolean
        get() = this == SYNC_P2P_LAN || this == SYNC_P2P_AP_PC_HOST || this == SYNC_P2P_AP_PHONE_HOST

    /** True when the lane is served by the daemon (SERVICE method). */
    val isService: Boolean
        get() = this == CLIENT_LAN || this == CLIENT_AP_PC_HOST || this == CLIENT_AP_PHONE_HOST

    /** Lanes that leave the local network. */
    val isRemote: Boolean
        get() = this == P2P_REMOTE || this == HUB

    /** Network medium this lane rides on. */
    val medium: TransportMedium
        get() = when (this) {
            P2P_LAN, CLIENT_LAN, SYNC_P2P_LAN -> TransportMedium.LAN
            P2P_AP_PC_HOST, P2P_AP_PHONE_HOST,
            CLIENT_AP_PC_HOST, CLIENT_AP_PHONE_HOST,
            SYNC_P2P_AP_PC_HOST, SYNC_P2P_AP_PHONE_HOST -> TransportMedium.AP
            P2P_REMOTE, HUB -> TransportMedium.INTERNET
            WIFI_DIRECT -> TransportMedium.WIFI_DIRECT
            BLUETOOTH -> TransportMedium.BLUETOOTH
        }

    /** Topology used inside [medium]. */
    val role: TransportRole
        get() = when (this) {
            P2P_LAN, P2P_AP_PC_HOST, P2P_AP_PHONE_HOST,
            SYNC_P2P_LAN, SYNC_P2P_AP_PC_HOST, SYNC_P2P_AP_PHONE_HOST,
            P2P_REMOTE, WIFI_DIRECT, BLUETOOTH -> TransportRole.P2P
            CLIENT_LAN, CLIENT_AP_PC_HOST, CLIENT_AP_PHONE_HOST -> TransportRole.CLIENT_SERVER
            HUB -> TransportRole.HUB
        }

    /** Human label combining medium and role, e.g. `LAN · P2P`. */
    val displayLabel: String
        get() {
            val base = "${medium.label} · ${role.label}"
            return when (this) {
                P2P_AP_PC_HOST, CLIENT_AP_PC_HOST -> "$base (PC hospeda)"
                P2P_AP_PHONE_HOST, CLIENT_AP_PHONE_HOST -> "$base (celular hospeda)"
                SYNC_P2P_LAN -> "$base (Sync)"
                SYNC_P2P_AP_PC_HOST -> "$base (Sync, PC hospeda)"
                SYNC_P2P_AP_PHONE_HOST -> "$base (Sync, celular hospeda)"
                else -> base
            }
        }

    companion object {
        fun fromId(raw: String): TransportMethod? =
            entries.firstOrNull { it.id == raw.trim().lowercase().replace('-', '_') }
    }
}

/**
 * Points of one method. `null` means "this condition does not change the
 * score", which is different from a zero bonus: the UI can then tell the user
 * the condition does not apply instead of pretending it was measured.
 */
@Serializable
data class MethodWeights(
    val base: Double = 0.0,
    val ifWifi: Double? = null,
    val ifCellular: Double? = null,
    val ifFast: Double? = null,
    val losesWifi: Double? = null
)

/**
 * Stability rules. They are separate from the table on purpose: tuning "how
 * long before I may switch again" is an operational decision, while the table
 * is the product's opinion about each lane.
 */
@Serializable
data class StabilityConfig(
    /** A challenger must beat the current lane by this margin. */
    val hysteresis: Double = 0.15,
    /** Minimum time on a lane before a non-urgent switch. */
    val minDwellMs: Long = 15_000L,
    /** Minimum time between two switches. */
    val cooldownMs: Long = 10_000L,
    /** Score subtracted per consecutive failure. */
    val failurePenalty: Double = 0.25,
    /** Cap of the failure penalty so one lane cannot go infinitely negative. */
    val maxFailurePenalty: Double = 0.75,
    /** Exponential backoff between attempts of a failing lane. */
    val backoffBaseMs: Long = 5_000L,
    val backoffCapMs: Long = 120_000L,
    /** Minimum spacing between hub rounds while the lane is cellular. */
    val cellularMinIntervalMs: Long = 20_000L
)

/**
 * The whole scoring configuration: one entry per method plus the stability
 * rules. It is JSON in the daemon database, so it can be changed at runtime.
 */
@Serializable
data class TransportWeights(
    val methods: Map<String, MethodWeights> = DEFAULT_METHODS,
    val stability: StabilityConfig = StabilityConfig(),
    /** A measurement older than this does not earn the speed bonus. */
    val metricTtlMs: Long = 120_000L,
    /** "Fast" means the measured goodput is above this. 30 MB/s. */
    val fastThresholdBytesPerSec: Long = 30L * 1024L * 1024L
) {

    /** Weights of [method]; missing entries fall back to the built-in table. */
    fun of(method: TransportMethod): MethodWeights =
        methods[method.id] ?: DEFAULT_METHODS[method.id] ?: MethodWeights()

    fun withMethods(updates: Map<String, MethodWeights>): TransportWeights {
        val merged = methods.toMutableMap()
        for ((raw, value) in updates) {
            val id = TransportMethod.fromId(raw)?.id ?: continue
            merged[id] = value
        }
        return copy(methods = merged)
    }

    fun withStability(update: StabilityConfig): TransportWeights = copy(stability = update)

    fun toJson(): String = json.encodeToString(serializer(), this)

    companion object {
        /**
         * The product's initial table. Values come from the transport spec:
         * base, Wi-Fi bonus, cellular bonus, speed bonus, Wi-Fi loss penalty.
         */
        val DEFAULT_METHODS: Map<String, MethodWeights> = mapOf(
            TransportMethod.P2P_LAN.id to MethodWeights(1.0, 0.2, null, 0.4, -0.1),
            TransportMethod.P2P_AP_PC_HOST.id to MethodWeights(0.9, 0.2, null, 0.4, -0.1),
            TransportMethod.P2P_AP_PHONE_HOST.id to MethodWeights(0.4, 0.1, -0.2, 0.2, -0.1),
            TransportMethod.CLIENT_LAN.id to MethodWeights(0.5, 0.2, null, 0.4, -0.1),
            TransportMethod.CLIENT_AP_PHONE_HOST.id to MethodWeights(0.4, 0.1, -0.1, 0.2, -0.1),
            TransportMethod.CLIENT_AP_PC_HOST.id to MethodWeights(0.6, 0.2, null, 0.4, -0.1),
            TransportMethod.SYNC_P2P_LAN.id to MethodWeights(0.9, 0.2, null, 0.4, -0.1),
            TransportMethod.SYNC_P2P_AP_PC_HOST.id to MethodWeights(0.8, 0.2, null, 0.4, -0.1),
            TransportMethod.SYNC_P2P_AP_PHONE_HOST.id to MethodWeights(0.5, 0.1, -0.1, 0.2, -0.1),
            TransportMethod.P2P_REMOTE.id to MethodWeights(0.8, 0.3, -0.5, 0.4, -0.1),
            TransportMethod.HUB.id to MethodWeights(0.7, 0.3, -0.4, 0.4, -0.1),
            TransportMethod.WIFI_DIRECT.id to MethodWeights(0.3, null, null, 0.3, -0.1),
            TransportMethod.BLUETOOTH.id to MethodWeights(0.5, null, null, 0.3, -0.1)
        )

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = true
        }

        /** Never throws: an unreadable blob becomes the built-in table. */
        fun fromJson(raw: String?): TransportWeights {
            if (raw.isNullOrBlank()) return TransportWeights()
            return runCatching { json.decodeFromString(serializer(), raw) }
                .getOrDefault(TransportWeights())
                .let { decoded -> TransportWeights(DEFAULT_METHODS + decoded.methods, decoded.stability, decoded.metricTtlMs, decoded.fastThresholdBytesPerSec) }
        }
    }
}
