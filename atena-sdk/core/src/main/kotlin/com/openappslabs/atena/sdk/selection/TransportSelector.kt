/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.selection

import java.util.concurrent.ConcurrentHashMap

/**
 * Picks one lane per peer and keeps it for a while.
 *
 * The rules exist to stop the obvious failure mode of a pure "highest score
 * wins" loop: two lanes whose scores differ by noise would ping-pong forever.
 *
 * 1. A lane is only considered when it says it is eligible *now*.
 * 2. A challenger must beat the current lane by `hysteresis` to be worth a
 *    look, and the current lane has to have served `minDwellMs`.
 * 3. Two switches are at least `cooldownMs` apart.
 * 4. A lane that failed is penalised and then rested with exponential backoff.
 * 5. If the current lane becomes ineligible (lost Wi-Fi, restriction violated,
 *    endpoint gone) the switch is **immediate** — the stability rules never
 *    pin the engine to a lane that cannot carry the traffic.
 *
 * All state is per `deviceId`, so one peer's problems never reorder another's.
 */
class TransportSelector(
    private val weights: () -> TransportWeights = { TransportWeights() },
    private val clock: () -> Long = System::currentTimeMillis
) {

    private val states = ConcurrentHashMap<String, PeerState>()
    private val lock = Any()

    /** Decision for [deviceId] given the lanes the caller could see. */
    fun plan(deviceId: String, candidates: List<TransportCandidate>): TransportPlan = synchronized(lock) {
        val now = clock()
        val config = weights()
        val scorer = TransportScorer(config)
        val state = states.getOrPut(deviceId) { PeerState() }

        // 1. Score everything; blocked lanes keep their reasons.
        val choices = candidates.map { candidate ->
            val failures = state.failures[candidate.method] ?: 0
            val breakdown = scorer.score(candidate.method, candidate.facts, failures, now)
            val nextRetry = if (failures > 0) {
                (state.lastAttemptAt[candidate.method] ?: 0L) + scorer.backoffMs(failures)
            } else {
                0L
            }
            val reasons = buildList {
                addAll(candidate.facts.blockers)
                if (breakdown == null && candidate.facts.blockers.isEmpty()) add("not_eligible")
                if (nextRetry > now) add("backoff")
            }
            TransportChoice(
                method = candidate.method.id,
                score = breakdown?.total,
                breakdown = breakdown,
                eligible = breakdown != null,
                blockers = reasons,
                inCooldown = nextRetry > now,
                nextRetryAt = nextRetry,
                consecutiveFailures = failures,
                interfaceName = candidate.facts.interfaceName,
                rateBytesPerSec = candidate.facts.rateBytesPerSec,
                speedMeasured = breakdown?.speedMeasured == true,
                latencyMs = candidate.facts.latencyMs,
                label = candidate.facts.label
            )
        }

        val usable = choices.filter { it.eligible && !it.inCooldown }
            .sortedWith(choiceComparator())
        val currentChoice = choices.firstOrNull { it.method == state.method }
        val currentUsable = currentChoice != null && currentChoice.eligible && !currentChoice.inCooldown

        var switchedNow = false
        var holdReason: String? = null
        val best = usable.firstOrNull()

        if (currentUsable) {
            if (best == null || best.method == currentChoice?.method) {
                holdReason = "best_score"
            } else {
                val gain = (best.score ?: 0.0) - (currentChoice?.score ?: 0.0)
                val dwellOk = now - state.selectedAt >= config.stability.minDwellMs
                val cooldownOk = now - state.lastSwitchAt >= config.stability.cooldownMs
                when {
                    gain <= config.stability.hysteresis -> holdReason = "hysteresis"
                    !dwellOk -> holdReason = "min_dwell"
                    !cooldownOk -> holdReason = "cooldown"
                    else -> {
                        switchTo(state, deviceId, state.method, best.method, now, "better_score")
                        switchedNow = true
                    }
                }
            }
        } else if (best != null) {
            // The lane we were on cannot carry traffic anymore: no waiting.
            val reason = when {
                currentChoice == null -> "no_previous"
                currentChoice.inCooldown -> "current_backoff"
                else -> "current_ineligible"
            }
            switchTo(state, deviceId, state.method, best.method, now, reason)
            switchedNow = true
        } else {
            state.method = null
        }

        val selectedId = state.method
        val selectedChoice = choices.firstOrNull { it.method == selectedId }
        TransportPlan(
            deviceId = deviceId,
            selected = selectedId,
            selectedLabel = selectedChoice?.label ?: "",
            candidates = choices.sortedWith(choiceComparator()),
            switchedNow = switchedNow,
            holdReason = holdReason,
            createdAt = now
        )
    }

    /** Records a successful hop: clears failures and restarts the backoff. */
    fun reportSuccess(deviceId: String, method: TransportMethod) = synchronized(lock) {
        val state = states.getOrPut(deviceId) { PeerState() }
        state.failures.remove(method)
        state.lastAttemptAt[method] = clock()
    }

    /** Records a failed hop: penalty applies and the lane rests. */
    fun reportFailure(deviceId: String, method: TransportMethod) = synchronized(lock) {
        val state = states.getOrPut(deviceId) { PeerState() }
        state.failures[method] = (state.failures[method] ?: 0) + 1
        state.lastAttemptAt[method] = clock()
    }

    /** Notes that the lane was actually used, so dwell counts from the hop. */
    fun reportAttempt(deviceId: String, method: TransportMethod) = synchronized(lock) {
        val state = states.getOrPut(deviceId) { PeerState() }
        state.lastAttemptAt[method] = clock()
    }

    fun current(deviceId: String): TransportMethod? = synchronized(lock) {
        states[deviceId]?.method?.let(TransportMethod::fromId)
    }

    fun history(deviceId: String, limit: Int = 20): List<TransportSwitch> = synchronized(lock) {
        val entries = states[deviceId]?.history?.toList().orEmpty()
        if (limit <= 0) entries else entries.takeLast(limit)
    }

    fun snapshot(): SelectorSnapshot = synchronized(lock) {
        SelectorSnapshot(
            peers = states.mapValues { (_, state) ->
                PeerSnapshot(
                    method = state.method,
                    selectedAt = state.selectedAt,
                    lastSwitchAt = state.lastSwitchAt,
                    failures = state.failures.mapKeys { it.key.id }
                )
            }
        )
    }

    fun restore(snapshot: SelectorSnapshot) = synchronized(lock) {
        for ((deviceId, peer) in snapshot.peers) {
            val state = states.getOrPut(deviceId) { PeerState() }
            state.method = peer.method?.let(TransportMethod::fromId)?.id
            state.selectedAt = peer.selectedAt
            state.lastSwitchAt = peer.lastSwitchAt
            state.failures.clear()
            for ((raw, count) in peer.failures) {
                val method = TransportMethod.fromId(raw) ?: continue
                if (count > 0) state.failures[method] = count
            }
        }
    }

    private fun switchTo(
        state: PeerState,
        deviceId: String,
        from: String?,
        to: String,
        now: Long,
        reason: String
    ) {
        if (from == to) return
        state.method = to
        state.selectedAt = now
        state.lastSwitchAt = now
        state.history.addLast(TransportSwitch(from = from, to = to, at = now, reason = reason))
        while (state.history.size > HISTORY_CAP) state.history.removeFirst()
    }

    /** Highest score first; blocked lanes last, then stable by method id. */
    private fun choiceComparator(): Comparator<TransportChoice> =
        compareByDescending<TransportChoice> { it.eligible && !it.inCooldown }
            .thenByDescending { it.score ?: Double.NEGATIVE_INFINITY }
            .thenByDescending { it.speedMeasured }
            .thenBy { it.latencyMs ?: Long.MAX_VALUE }
            .thenBy { it.method }

    private class PeerState {
        var method: String? = null
        var selectedAt: Long = 0L
        var lastSwitchAt: Long = 0L
        val failures = mutableMapOf<TransportMethod, Int>()
        val lastAttemptAt = mutableMapOf<TransportMethod, Long>()
        val history = ArrayDeque<TransportSwitch>()
    }

    private companion object {
        const val HISTORY_CAP = 40
    }
}
