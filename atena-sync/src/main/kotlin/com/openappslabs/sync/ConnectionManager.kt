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
import kotlin.math.min
import kotlin.math.pow

enum class LinkKind {
    LAN,
    WIFI_DIRECT,
    BLUETOOTH,
    HUB_WIFI,
    HUB_CELLULAR
}

enum class SyncOperation {
    /** Light text/notes/agenda sync — may fall back to hub. */
    JOTTER_TEXT,
    /** Heavy media — never uses cellular hub paths. */
    HEAVY
}

data class LinkCandidate(
    val id: String,
    val kind: LinkKind,
    val available: Boolean,
    val latencyMs: Long? = null,
    val successCount: Long = 0,
    val failCount: Long = 0,
    val consecutiveFailures: Int = 0,
    /** Epoch ms; while now < nextProbeAt the link stays out of the ladder. */
    val nextProbeAt: Long = 0L,
    val batteryImpact: Int = 0,
    val label: String = "",
    val peerHost: String? = null,
    val peerPort: Int? = null,
    val peerDeviceId: String? = null
) {
    val stability: Double
        get() {
            val total = successCount + failCount
            if (total == 0L) return 1.0
            return successCount.toDouble() / total.toDouble()
        }

    /** Ladder tier: lower is tried first. */
    val tier: Int
        get() = when (kind) {
            LinkKind.LAN -> 0
            LinkKind.WIFI_DIRECT -> 1
            LinkKind.BLUETOOTH -> 2
            LinkKind.HUB_WIFI -> 3
            LinkKind.HUB_CELLULAR -> 4
        }

    /** Lower is cheaper (kept for API DTO compatibility). */
    val cost: Int
        get() = when (kind) {
            LinkKind.LAN -> 0
            LinkKind.WIFI_DIRECT -> 1
            LinkKind.BLUETOOTH -> 2
            LinkKind.HUB_WIFI -> 8
            LinkKind.HUB_CELLULAR -> 100
        }

    fun score(): Double? {
        if (!available) return null
        val latencyScore = latencyMs?.let { 1_000.0 / (1_000.0 + it) } ?: 0.5
        val batteryPenalty = batteryImpact / 100.0
        return (100.0 - cost * 10.0) + latencyScore * 20.0 + stability * 10.0 - batteryPenalty
    }

    fun toDto(): LinkDto = LinkDto(
        id = id,
        kind = kind.name.lowercase(),
        available = available,
        latencyMs = latencyMs,
        stability = stability,
        cost = cost,
        batteryImpact = batteryImpact,
        label = label,
        score = score() ?: -1.0
    )
}

/**
 * Ranks transports with a lexicographic ladder: tier, then latency.
 * Failures apply exponential backoff via [LinkCandidate.nextProbeAt].
 */
class ConnectionManager(
    private val policy: TransportPolicy = TransportPolicy()
) {

    private val links = ConcurrentHashMap<String, LinkCandidate>()

    fun policy(): TransportPolicy = policy

    fun upsert(link: LinkCandidate) {
        val existing = links[link.id]
        links[link.id] = if (existing == null) {
            link
        } else {
            link.copy(
                successCount = existing.successCount,
                failCount = existing.failCount,
                consecutiveFailures = existing.consecutiveFailures,
                nextProbeAt = existing.nextProbeAt,
                latencyMs = link.latencyMs ?: existing.latencyMs
            )
        }
    }

    fun remove(id: String) {
        links.remove(id)
    }

    fun recordSuccess(id: String, latencyMs: Long?) {
        links.computeIfPresent(id) { _, current ->
            current.copy(
                available = true,
                latencyMs = latencyMs ?: current.latencyMs,
                successCount = current.successCount + 1,
                consecutiveFailures = 0,
                nextProbeAt = 0L
            )
        }
    }

    fun recordFailure(id: String, nowMs: Long = System.currentTimeMillis()) {
        links.computeIfPresent(id) { _, current ->
            val failures = current.consecutiveFailures + 1
            val capMs = if (current.kind == LinkKind.HUB_WIFI || current.kind == LinkKind.HUB_CELLULAR) {
                HUB_BACKOFF_CAP_MS
            } else {
                BACKOFF_CAP_MS
            }
            val delayMs = min(capMs, BACKOFF_BASE_MS * 2.0.pow((failures - 1).coerceAtMost(5)).toLong())
            current.copy(
                failCount = current.failCount + 1,
                consecutiveFailures = failures,
                nextProbeAt = nowMs + delayMs,
                available = true
            )
        }
    }

    fun all(): List<LinkCandidate> = links.values.sortedWith(ladderComparator())

    /**
     * Enabled + available + past backoff, ordered for failover in one tick.
     */
    fun ranked(operation: SyncOperation, nowMs: Long = System.currentTimeMillis()): List<LinkCandidate> {
        return links.values.mapNotNull { link ->
            if (!link.available) return@mapNotNull null
            if (!policy.isEnabled(link.kind)) return@mapNotNull null
            if (link.nextProbeAt > nowMs) return@mapNotNull null
            if (!allowed(operation, link.kind)) return@mapNotNull null
            link
        }.sortedWith(ladderComparator())
    }

    fun bestFor(operation: SyncOperation, nowMs: Long = System.currentTimeMillis()): LinkCandidate? =
        ranked(operation, nowMs).firstOrNull()

    fun preferredId(operation: SyncOperation): String? = bestFor(operation)?.id

    private fun allowed(operation: SyncOperation, kind: LinkKind): Boolean = when (operation) {
        SyncOperation.HEAVY -> kind != LinkKind.HUB_CELLULAR
        SyncOperation.JOTTER_TEXT -> true
    }

    private fun ladderComparator(): Comparator<LinkCandidate> =
        compareBy<LinkCandidate> { it.tier }
            .thenBy { it.latencyMs ?: Long.MAX_VALUE / 4 }
            .thenByDescending { it.stability }

    companion object {
        private const val BACKOFF_BASE_MS = 5_000L
        private const val BACKOFF_CAP_MS = 120_000L
        private const val HUB_BACKOFF_CAP_MS = 30_000L

        fun lanId(peerDeviceId: String) = "lan:$peerDeviceId"
        const val HUB_WIFI_ID = "hub_wifi"
        const val HUB_CELLULAR_ID = "hub_cellular"

        /** @deprecated Prefer [HUB_WIFI_ID] / [HUB_CELLULAR_ID]. Kept for callers mid-migration. */
        const val HUB_ID = HUB_WIFI_ID
    }
}
