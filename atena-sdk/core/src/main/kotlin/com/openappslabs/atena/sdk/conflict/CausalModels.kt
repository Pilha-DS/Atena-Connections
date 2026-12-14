/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.conflict

import com.openappslabs.atena.sdk.model.AppStreamDto
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** Causal relation between two vector clocks. */
enum class CausalRelation { EQUAL, DOMINATES, DOMINATED, CONCURRENT }

/**
 * Vector clock per stream. Keys are device ids; counters are per-device logical
 * clocks. It detects concurrency independently of wall clocks.
 */
@Serializable
data class VectorClock(
    val entries: Map<String, Long> = emptyMap()
) {
    init {
        // Keep a canonical order so serialization and version ids are deterministic.
    }

    fun tick(deviceId: String): VectorClock {
        val key = deviceId.ifBlank { "unknown" }
        val next = (entries[key] ?: 0L) + 1L
        return VectorClock((entries + (key to next)).toSortedMap())
    }

    fun merge(other: VectorClock): VectorClock {
        val keys = entries.keys + other.entries.keys
        val merged = sortedMapOf<String, Long>()
        for (key in keys) {
            val value = maxOf(entries[key] ?: 0L, other.entries[key] ?: 0L)
            if (value > 0L) merged[key] = value
        }
        return VectorClock(merged)
    }

    fun mergeAll(others: Iterable<VectorClock>): VectorClock =
        others.fold(this) { acc, clock -> acc.merge(clock) }

    fun relation(other: VectorClock): CausalRelation {
        val keys = entries.keys + other.entries.keys
        var greater = false
        var less = false
        for (key in keys) {
            val a = entries[key] ?: 0L
            val b = other.entries[key] ?: 0L
            if (a > b) greater = true
            if (a < b) less = true
        }
        return when {
            greater && !less -> CausalRelation.DOMINATES
            less && !greater -> CausalRelation.DOMINATED
            greater && less -> CausalRelation.CONCURRENT
            else -> CausalRelation.EQUAL
        }
    }

    fun dominates(other: VectorClock): Boolean =
        relation(other) == CausalRelation.DOMINATES

    /** Equal clocks plus dominance; used for heads, not for strict ordering. */
    fun covers(other: VectorClock): Boolean {
        val relation = relation(other)
        return relation == CausalRelation.DOMINATES || relation == CausalRelation.EQUAL
    }

    fun isEmpty(): Boolean = entries.isEmpty()

    fun canonical(): String =
        entries.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }
}

/** One causal version of a stream, including the value when retained. */
@Serializable
data class ConflictVersion(
    val versionId: String = "",
    val originDeviceId: String = "",
    val updatedAt: Long = 0L,
    val clock: VectorClock = VectorClock(),
    val parentVersionId: String? = null,
    val deleted: Boolean = false,
    val policyVersion: Int = 1,
    val policyLevel: String = ConflictLevel.STANDARD.name,
    val operationId: String = "",
    val valueHash: String = "",
    /** Empty for an ancestor/sequential version; "conflict"/"manual"/... for preserved ones. */
    val preservedReason: String = "",
    /** Application value in plaintext inside the local conflict store/document. */
    val value: JsonElement? = null
) {
    fun level(): ConflictLevel = ConflictLevel.parse(policyLevel)

    fun isPreserved(): Boolean =
        preservedReason.isNotEmpty() &&
            preservedReason != "ancestor" &&
            preservedReason != "resolved-head"

    fun requiresProtection(): Boolean =
        preservedReason.startsWith("manual") || preservedReason.startsWith("conflict")
}

/**
 * The conflict-aware document carried inside `AppStreamDto.data`.
 *
 * Servers (Hub/Sync) still store it as opaque JSON: they never read or merge
 * it. Devices authorized by the application use this document to detect
 * concurrency and resolve conflicts with the shared SDK engine.
 */
@Serializable
data class ConflictDocument(
    val format: Int = 1,
    val active: ConflictVersion,
    /** Bounded set of ancestors and preserved/recoverable versions. */
    val history: List<ConflictVersion> = emptyList(),
    val policyLevel: String = ConflictLevel.STANDARD.name,
    val policyVersion: Int = 1,
    val pendingManual: Boolean = false,
    val conflictId: String = "",
    val resolvedBy: String = "",
    val unresolvedFields: List<String> = emptyList()
)

/** Version metadata exposed to applications (without forcing the value). */
data class VersionInfo(
    val versionId: String,
    val originDeviceId: String,
    val updatedAt: Long,
    val deleted: Boolean,
    val clock: VectorClock,
    val parentVersionId: String?,
    val preservedReason: String,
    val operationId: String,
    val value: JsonElement?,
    val policyVersion: Int,
    val policyLevel: ConflictLevel
)

fun ConflictVersion.toInfo(): VersionInfo = VersionInfo(
    versionId = versionId,
    originDeviceId = originDeviceId,
    updatedAt = updatedAt,
    deleted = deleted,
    clock = clock,
    parentVersionId = parentVersionId,
    preservedReason = preservedReason,
    operationId = operationId,
    value = value,
    policyVersion = policyVersion,
    policyLevel = level()
)

/** Structured result exposed by the SDK for every write/merge operation. */
sealed interface ConflictResolutionResult {
    val stream: AppStreamDto?

    /** Applied without conflict. */
    data class Applied(override val stream: AppStreamDto) : ConflictResolutionResult

    /** Resolved automatically by field merge, three-way, custom resolver or CRDT. */
    data class AutoResolved(
        override val stream: AppStreamDto,
        val method: ResolutionMethod,
        val mergedFields: List<String> = emptyList(),
        val preservedVersions: List<VersionInfo> = emptyList()
    ) : ConflictResolutionResult

    /** Active version chosen (LWW or tombstone) and losing versions preserved. */
    data class ConflictPreserved(
        override val stream: AppStreamDto,
        val conflictId: String,
        val preservedVersions: List<VersionInfo>,
        val reason: String = ""
    ) : ConflictResolutionResult

    /** Conflict preserved and waiting for the application's manual decision. */
    data class ManualResolutionRequired(
        override val stream: AppStreamDto,
        val conflictId: String,
        val fields: List<String>,
        val preservedVersions: List<VersionInfo>,
        val activeVersion: VersionInfo? = null
    ) : ConflictResolutionResult

    /** Persistence or resolution failed; nothing was silently confirmed. */
    data class Failed(
        val reason: String,
        val persistence: Boolean = false,
        override val stream: AppStreamDto? = null
    ) : ConflictResolutionResult
}

enum class ResolutionMethod {
    LWW,
    FIELD_MERGE,
    THREE_WAY,
    CUSTOM,
    CRDT,
    TOMBSTONE,
    MANUAL
}

/** Snapshot of a stream's conflict state, for diagnostics and manual UI. */
data class ConflictState(
    val appId: String,
    val atenaId: String,
    val contract: String,
    val policy: ConflictPolicy,
    val active: VersionInfo,
    val preserved: List<VersionInfo>,
    val history: List<VersionInfo>,
    val pendingManual: Boolean,
    val conflictId: String?,
    val unresolvedFields: List<String>,
    val resolvedBy: String
)

/** Lightweight list item for applications that show pending conflicts. */
data class ConflictSummary(
    val appId: String,
    val atenaId: String,
    val contract: String,
    val conflictId: String,
    val fields: List<String>,
    val activeVersionId: String,
    val preservedCount: Int,
    val policyLevel: ConflictLevel,
    val pendingManual: Boolean
)

/** Decoded, possibly legacy, representation of an application stream. */
sealed interface DecodedStream {
    data class Document(val document: ConflictDocument, val encrypted: Boolean) : DecodedStream
    data class Legacy(val value: JsonElement?, val deleted: Boolean) : DecodedStream
    data class Undecodable(val reason: String) : DecodedStream
}
