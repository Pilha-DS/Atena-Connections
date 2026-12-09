/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.selection

import kotlinx.serialization.Serializable

/** Every parcel of a score, so the UI can explain a decision instead of hiding it. */
@Serializable
data class ScoreBreakdown(
    val base: Double,
    val wifi: Double? = null,
    val cellular: Double? = null,
    val fast: Double? = null,
    val losesWifi: Double? = null,
    val failurePenalty: Double = 0.0,
    val total: Double = 0.0,
    /** False when the speed bonus was suppressed for lack of a fresh measurement. */
    val speedMeasured: Boolean = false
)

/**
 * Pure scoring: no clock, no state, no I/O. The selector owns the state; this
 * only turns weights + facts into a number.
 *
 * The order of the terms follows the table: base, then each condition that is
 * true, then the failure penalty. A `null` term means the condition does not
 * apply, not "zero".
 */
class TransportScorer(private val weights: TransportWeights) {

    fun score(
        method: TransportMethod,
        facts: TransportFacts,
        consecutiveFailures: Int = 0,
        nowMs: Long = System.currentTimeMillis()
    ): ScoreBreakdown? {
        if (!facts.eligible) return null
        val w = weights.of(method)
        val wifi = if (facts.usesWifi) w.ifWifi else null
        val cellular = if (facts.usesCellular) w.ifCellular else null
        val measured = facts.isFast(weights, nowMs)
        val fast = if (measured) w.ifFast else null
        val loses = if (facts.losesWifi) w.losesWifi else null
        val penalty = penaltyFor(consecutiveFailures)
        val total = w.base +
            (wifi ?: 0.0) +
            (cellular ?: 0.0) +
            (fast ?: 0.0) +
            (loses ?: 0.0) -
            penalty
        return ScoreBreakdown(
            base = w.base,
            wifi = wifi,
            cellular = cellular,
            fast = fast,
            losesWifi = loses,
            failurePenalty = penalty,
            total = total,
            speedMeasured = measured
        )
    }

    /** Linear up to the cap: one failure must not bury a lane forever. */
    fun penaltyFor(consecutiveFailures: Int): Double {
        if (consecutiveFailures <= 0) return 0.0
        val config = weights.stability
        return (config.failurePenalty * consecutiveFailures).coerceAtMost(config.maxFailurePenalty)
    }

    /** Delay before this lane may be tried again. */
    fun backoffMs(consecutiveFailures: Int): Long {
        if (consecutiveFailures <= 0) return 0L
        val config = weights.stability
        var delay = config.backoffBaseMs
        repeat((consecutiveFailures - 1).coerceAtMost(8)) {
            delay = (delay * 2).coerceAtMost(config.backoffCapMs)
        }
        return delay.coerceAtMost(config.backoffCapMs)
    }
}
