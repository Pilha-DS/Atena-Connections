/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.selection

import kotlinx.serialization.Serializable

/** One lane as the selector sees it, with the reason for every number. */
@Serializable
data class TransportChoice(
    val method: String,
    /** `null` when the lane is not eligible; the reasons are in [blockers]. */
    val score: Double? = null,
    val breakdown: ScoreBreakdown? = null,
    val eligible: Boolean = true,
    val blockers: List<String> = emptyList(),
    /** Blocked only by the exponential backoff after failures. */
    val inCooldown: Boolean = false,
    val nextRetryAt: Long = 0L,
    val consecutiveFailures: Int = 0,
    val interfaceName: String? = null,
    val rateBytesPerSec: Double = 0.0,
    /** True only when the rate is inside the TTL and earned the speed bonus. */
    val speedMeasured: Boolean = false,
    val latencyMs: Long? = null,
    val label: String = ""
)

/** Why the selection changed, for the history list. */
@Serializable
data class TransportSwitch(
    val from: String? = null,
    val to: String = "",
    val at: Long = 0L,
    val reason: String = ""
)

/**
 * The decision for **one peer**. Selection is per destination, never global:
 * the phone can be reachable on the LAN while another device is only reachable
 * through the hub.
 */
@Serializable
data class TransportPlan(
    val deviceId: String = "",
    /** The lane the engine should use now; `null` when everything is blocked. */
    val selected: String? = null,
    val selectedLabel: String = "",
    /** All candidates, best first; blocked lanes keep their blockers. */
    val candidates: List<TransportChoice> = emptyList(),
    val switchedNow: Boolean = false,
    /** Why the selected lane was kept instead of switching to a better score. */
    val holdReason: String? = null,
    val createdAt: Long = 0L
) {
    fun choice(method: TransportMethod): TransportChoice? =
        candidates.firstOrNull { it.method == method.id }
}

/** Persistable part of the selector: survives a daemon restart. */
@Serializable
data class SelectorSnapshot(
    val peers: Map<String, PeerSnapshot> = emptyMap()
) {
    fun toJson(): String = json.encodeToString(serializer(), this)

    companion object {
        private val json = kotlinx.serialization.json.Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun fromJson(raw: String?): SelectorSnapshot {
            if (raw.isNullOrBlank()) return SelectorSnapshot()
            return runCatching { json.decodeFromString(serializer(), raw) }
                .getOrDefault(SelectorSnapshot())
        }
    }
}

@Serializable
data class PeerSnapshot(
    val method: String? = null,
    val selectedAt: Long = 0L,
    val lastSwitchAt: Long = 0L,
    val failures: Map<String, Int> = emptyMap()
)
