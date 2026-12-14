/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.engine

import com.openappslabs.atena.sdk.selection.StabilityConfig
import com.openappslabs.atena.sdk.selection.TransportWeights
import kotlinx.serialization.Serializable

/**
 * How the SDK chooses the sync method. This is a separate dimension from the
 * transport lane: the method says WHERE the sync runs (embedded, service or
 * hub), the transport says WHICH lane reaches the peer, and this policy says
 * whether the choice is automatic or explicitly configured by the developer.
 */
enum class SelectionPolicy {
    AUTO,
    MANUAL
}

/**
 * Observed state of one method. Health here is about the method itself (is
 * the service installed/running? is the endpoint configured and reachable?),
 * never about one remote connection made by the service: a failed hub hop
 * does not make the Atena Sync service unavailable.
 */
data class SyncMethodCandidate(
    val mode: SyncMode,
    val configured: Boolean = true,
    val authorized: Boolean = true,
    val available: Boolean = true,
    val healthy: Boolean = true,
    /** Higher wins inside the same category (user preference). */
    val priority: Int = 0,
    val reason: String? = null
) {
    val eligible: Boolean get() = configured && authorized && available && healthy

    fun blocker(): String? = when {
        !configured -> "not_configured"
        !authorized -> "not_authorized"
        !available -> "unavailable"
        !healthy -> "unhealthy"
        else -> reason
    }
}

@Serializable
data class MethodChoiceDto(
    val mode: String,
    val eligible: Boolean = false,
    val score: Int = 0,
    val blockers: List<String> = emptyList()
)

/**
 * Result of one method selection. [effectiveModes] are the methods that may
 * run in this round; when the Sync service owns the flow, Embedded and direct
 * Hub are suppressed to avoid duplicating its work.
 */
data class SyncMethodPlan(
    val policy: SelectionPolicy = SelectionPolicy.AUTO,
    val selected: SyncMode? = null,
    val effectiveModes: List<SyncMode> = emptyList(),
    val candidates: List<SyncMethodCandidate> = emptyList(),
    val reason: String = "",
    val switchedNow: Boolean = false,
    val holdReason: String? = null,
    val createdAt: Long = 0L
) {
    fun isActive(mode: SyncMode): Boolean = mode in effectiveModes
}

@Serializable
data class MethodSelectorSnapshot(
    val current: String? = null,
    val selectedAt: Long = 0L,
    val lastSwitchAt: Long = 0L,
    val failures: Map<String, Int> = emptyMap()
)

/**
 * Chooses the sync method for AUTO and MANUAL policies, reusing the same
 * stability rules as [com.openappslabs.atena.sdk.selection.TransportSelector]
 * (hysteresis, minimum dwell, cooldown and exponential failure backoff).
 *
 * AUTO:
 *  - SERVICE, when available, configured, authorized and healthy, is the
 *    centralizer and owns the whole flow (no redundant Embedded/Hub work).
 *  - Otherwise EMBEDDED and HUB direct become candidates, subject to the same
 *    policy gates and user preferences.
 *
 * MANUAL:
 *  - Only methods listed by the developer participate, in the declared order
 *    (higher priority first). The SDK still enforces authorization, network
 *    policy and duplicate-work prevention.
 */
class SyncMethodSelector(
    private val weights: () -> TransportWeights = { TransportWeights() },
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val lock = Any()
    private var current: SyncMode? = null
    private var selectedAt: Long = 0L
    private var lastSwitchAt: Long = 0L
    private val failures = mutableMapOf<SyncMode, Int>()
    private val lastFailureAt = mutableMapOf<SyncMode, Long>()

    fun plan(
        policy: SelectionPolicy,
        candidates: List<SyncMethodCandidate>,
        manualOrder: List<SyncMode> = DEFAULT_AUTO_ORDER
    ): SyncMethodPlan = synchronized(lock) {
        val now = clock()
        val stability = weights().stability
        val normalized = candidates
            .filter { it.mode in ALL_MODES }
            .groupBy { it.mode }
            .map { (_, list) -> list.first() }

        val byMode = normalized.associateBy { it.mode }
        val order = if (policy == SelectionPolicy.MANUAL) {
            manualOrder.filter { it in ALL_MODES }.ifEmpty { DEFAULT_AUTO_ORDER }
        } else {
            DEFAULT_AUTO_ORDER
        }

        val choices = order.map { mode ->
            val candidate = byMode[mode]
            val failed = failures[mode] ?: 0
            val backoff = backoffMs(failed, stability)
            val retryAt = (lastFailureAt[mode] ?: 0L) + backoff
            val inBackoff = failed > 0 && retryAt > now
            val eligible = candidate != null && candidate.eligible && !inBackoff
            val blockers = buildList {
                candidate?.blocker()?.let { add(it) }
                if (inBackoff) add("backoff")
                if (candidate == null) add("not_configured")
            }
            MethodChoiceDto(
                mode = mode.name,
                eligible = eligible,
                score = if (eligible) priorityScore(mode, candidate!!, policy) else Int.MIN_VALUE,
                blockers = blockers
            )
        }

        val usable = choices.filter { it.eligible }.sortedWith(
            compareByDescending<MethodChoiceDto> { it.score }
                .thenBy { modeOrder(it.mode, order) }
        )

        // AUTO: Sync is the centralizer. When it is usable, it alone owns the
        // flow so Embedded and direct Hub do not repeat its work.
        val autoService = policy == SelectionPolicy.AUTO && usable.any { it.mode == SyncMode.SERVICE.name }
        val effectiveModes: List<SyncMode> = when {
            autoService -> listOf(SyncMode.SERVICE)
            else -> usable.mapNotNull { runCatching { SyncMode.valueOf(it.mode) }.getOrNull() }
        }

        val best = effectiveModes.firstOrNull()
        var switched = false
        var hold: String? = null

        if (best == null) {
            if (current != null) {
                current = null
            }
        } else {
            val currentMode = current
            val currentUsable = currentMode != null && currentMode in effectiveModes
            if (currentUsable && currentMode != best) {
                val currentScore = scoreFor(currentMode, byMode[currentMode], policy)
                val bestScore = scoreFor(best, byMode[best], policy)
                val dwellOk = now - selectedAt >= stability.minDwellMs
                val cooldownOk = now - lastSwitchAt >= stability.cooldownMs
                val gain = bestScore - currentScore
                when {
                    gain <= 0 -> hold = "priority"
                    gain.toDouble() <= stability.hysteresis -> hold = "hysteresis"
                    !dwellOk -> hold = "min_dwell"
                    !cooldownOk -> hold = "cooldown"
                    else -> {
                        switchTo(best, now)
                        switched = true
                    }
                }
            } else if (!currentUsable) {
                val reason = when {
                    currentMode == null -> "no_previous"
                    currentMode !in effectiveModes && autoService -> "service_centralizes"
                    else -> "current_ineligible"
                }
                switchTo(best, now)
                switched = true
                hold = reason
            } else {
                hold = "best_score"
            }
        }

        val selected = current?.takeIf { it in effectiveModes } ?: best?.also {
            if (current != it) switchTo(it, now)
        }
        val chosenEffective = if (selected != null && selected in effectiveModes) {
            // Keep selected first so the primary method leads the round.
            listOf(selected) + effectiveModes.filter { it != selected }
        } else {
            effectiveModes
        }

        val reason = when {
            chosenEffective.isEmpty() -> "no_eligible_method"
            autoService -> "service_preferred"
            policy == SelectionPolicy.MANUAL -> "manual_order:${chosenEffective.joinToString(",") { it.name }}"
            hold != null -> hold!!
            else -> "auto_fallback"
        }

        SyncMethodPlan(
            policy = policy,
            selected = selected,
            effectiveModes = chosenEffective,
            candidates = normalized.map { candidate ->
                val choice = choices.firstOrNull { it.mode == candidate.mode.name }
                candidate.copy(
                    reason = candidate.blocker()
                )
                // Keep the original candidate; blockers/reasons are in the DTO
                // only for diagnostics and do not alter the contract.
            },
            reason = reason,
            switchedNow = switched,
            holdReason = hold,
            createdAt = now
        )
    }

    fun reportSuccess(mode: SyncMode) = synchronized(lock) {
        failures.remove(mode)
        lastFailureAt.remove(mode)
    }

    fun reportFailure(mode: SyncMode) = synchronized(lock) {
        failures[mode] = (failures[mode] ?: 0) + 1
        lastFailureAt[mode] = clock()
    }

    fun snapshot(): MethodSelectorSnapshot = synchronized(lock) {
        MethodSelectorSnapshot(
            current = current?.name,
            selectedAt = selectedAt,
            lastSwitchAt = lastSwitchAt,
            failures = failures.mapKeys { it.key.name }
        )
    }

    fun restore(snapshot: MethodSelectorSnapshot) = synchronized(lock) {
        current = snapshot.current?.let { runCatching { SyncMode.valueOf(it) }.getOrNull() }
        selectedAt = snapshot.selectedAt
        lastSwitchAt = snapshot.lastSwitchAt
        failures.clear()
        for ((raw, count) in snapshot.failures) {
            val mode = runCatching { SyncMode.valueOf(raw) }.getOrNull() ?: continue
            if (count > 0) failures[mode] = count
        }
    }

    private fun switchTo(mode: SyncMode, now: Long) {
        if (current == mode) {
            if (selectedAt == 0L) selectedAt = now
            return
        }
        current = mode
        selectedAt = now
        lastSwitchAt = now
    }

    private fun priorityScore(mode: SyncMode, candidate: SyncMethodCandidate, policy: SelectionPolicy): Int {
        val base = if (policy == SelectionPolicy.AUTO) {
            when (mode) {
                SyncMode.SERVICE -> 100
                SyncMode.EMBEDDED -> 50
                SyncMode.HUB -> 40
            }
        } else {
            50
        }
        return base + candidate.priority
    }

    private fun scoreFor(mode: SyncMode?, candidate: SyncMethodCandidate?, policy: SelectionPolicy): Int =
        if (mode == null || candidate == null || !candidate.eligible) Int.MIN_VALUE
        else priorityScore(mode, candidate, policy)

    private fun modeOrder(raw: String, order: List<SyncMode>): Int =
        order.indexOfFirst { it.name == raw }.let { if (it < 0) Int.MAX_VALUE else it }

    private fun backoffMs(failures: Int, stability: StabilityConfig): Long {
        if (failures <= 0) return 0L
        var delay = stability.backoffBaseMs
        repeat((failures - 1).coerceAtMost(8)) {
            delay = (delay * 2).coerceAtMost(stability.backoffCapMs)
        }
        return delay.coerceAtMost(stability.backoffCapMs)
    }

    companion object {
        val ALL_MODES: Set<SyncMode> = SyncMode.entries.toSet()

        /** AUTO fallback order: centralizer first, then local peer, then remote. */
        val DEFAULT_AUTO_ORDER: List<SyncMode> = listOf(
            SyncMode.SERVICE,
            SyncMode.EMBEDDED,
            SyncMode.HUB
        )
    }
}
