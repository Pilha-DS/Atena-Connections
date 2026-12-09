/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.selection

/**
 * What the selector knows about one lane at this instant.
 *
 * Everything here is *observed*, never guessed: the caller fills it from the
 * network interface the lane really uses, from the measurements the transport
 * itself produced, and from the policy that says whether the lane is allowed.
 */
data class TransportFacts(
    /** Hard gate: policy, pairing, endpoint. A false here means "not usable". */
    val eligible: Boolean = true,
    /** Machine-readable reasons, shown in the diagnostics page. */
    val blockers: List<String> = emptyList(),
    /** The lane rides Wi-Fi (shared router, AP or Direct). */
    val usesWifi: Boolean = false,
    /** The lane actually uses mobile data, not merely "mobile data is on". */
    val usesCellular: Boolean = false,
    /** Using the lane would drop the Wi-Fi this device is connected to. */
    val losesWifi: Boolean = false,
    /** Interface the lane leaves through, e.g. `wlp63s0`, `wlan0`, `rmnet0`. */
    val interfaceName: String? = null,
    /** Goodput measured from real traffic; 0 when never measured. */
    val rateBytesPerSec: Double = 0.0,
    /** When [rateBytesPerSec] was last sampled; 0 when never measured. */
    val measuredAt: Long = 0L,
    val latencyMs: Long? = null,
    /** Human label of the endpoint (peer name, hub URL). */
    val label: String = ""
) {
    /** A measurement exists and is inside the TTL. */
    fun hasFreshMeasurement(weights: TransportWeights, nowMs: Long): Boolean =
        rateBytesPerSec > 0.0 && measuredAt > 0L && nowMs - measuredAt <= weights.metricTtlMs

    /** Speed bonus applies only with a fresh measurement above the threshold. */
    fun isFast(weights: TransportWeights, nowMs: Long): Boolean =
        hasFreshMeasurement(weights, nowMs) && rateBytesPerSec > weights.fastThresholdBytesPerSec
}

/**
 * One candidate lane handed to the selector.
 *
 * [consecutiveFailures] and [lastAttemptAt] are the selector's own bookkeeping
 * kept by the caller (or by the daemon), so the fairness rules survive a
 * restart when they are persisted.
 */
data class TransportCandidate(
    val method: TransportMethod,
    val facts: TransportFacts = TransportFacts(),
    val consecutiveFailures: Int = 0,
    val lastAttemptAt: Long = 0L
)
