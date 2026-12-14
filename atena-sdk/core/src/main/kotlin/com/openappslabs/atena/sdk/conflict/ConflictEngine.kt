/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.conflict

import com.openappslabs.atena.sdk.model.AppStreamDto
import com.openappslabs.atena.sdk.sha256Hex
import kotlinx.serialization.json.JsonElement

class ResolutionException(message: String, cause: Throwable? = null) : Exception(message, cause)

enum class MergeAction {
    /** Remote is causally newer (or same): store it locally. */
    APPLY_REMOTE,
    /** Local is already causally and temporally ahead: nothing to write. */
    KEEP_LOCAL,
    /** Local is causally ahead but its timestamp lost: bump it so the transport accepts it. */
    REBASE_LOCAL,
    /** Concurrent heads were resolved (merge/preserve/manual) into a new active version. */
    RESOLVED
}

sealed interface ResolutionDescriptor {
    data class Auto(
        val method: ResolutionMethod,
        val mergedFields: List<String> = emptyList(),
        val preserved: List<ConflictVersion> = emptyList()
    ) : ResolutionDescriptor

    data class Preserved(
        val conflictId: String,
        val reason: String,
        val preserved: List<ConflictVersion>
    ) : ResolutionDescriptor

    data class Manual(
        val conflictId: String,
        val fields: List<String>,
        val preserved: List<ConflictVersion>
    ) : ResolutionDescriptor
}

data class MergeOutcome(
    val action: MergeAction,
    val document: ConflictDocument,
    val resolution: ResolutionDescriptor? = null
)

/**
 * Pure resolution core shared by LAN/P2P, Atena Sync and Atena Hub paths.
 *
 * The same document, causal metadata and policy always produce the same
 * active version, independent of the transport or arrival order.
 */
object ConflictEngine {

    fun valueHash(value: JsonElement?): String =
        sha256Hex(ConflictEnvelopeCodec.canonical(value))

    fun bump(updatedAt: Long): Long = if (updatedAt >= Long.MAX_VALUE) Long.MAX_VALUE else updatedAt + 1L

    fun compareVersions(a: ConflictVersion, b: ConflictVersion): Int {
        var cmp = a.updatedAt.compareTo(b.updatedAt)
        if (cmp != 0) return cmp
        cmp = a.originDeviceId.compareTo(b.originDeviceId)
        if (cmp != 0) return cmp
        return a.versionId.compareTo(b.versionId)
    }

    /** Synthesizes causal metadata for a legacy raw snapshot (no envelope). */
    fun legacyDocument(dto: AppStreamDto): ConflictDocument {
        val deleted = dto.deleted
        val value = if (deleted) null else dto.data
        val hash = valueHash(value)
        val origin = dto.originDeviceId
        val clock = if (origin.isNotBlank()) VectorClock(mapOf(origin to 1L)) else VectorClock()
        val id = "legacy-" + sha256Hex(
            "${dto.updatedAt}|$origin|$hash|$deleted|${dto.contract}"
        ).take(24)
        val active = ConflictVersion(
            versionId = id,
            originDeviceId = origin,
            updatedAt = dto.updatedAt.coerceAtLeast(0L),
            clock = clock,
            deleted = deleted,
            policyVersion = 1,
            policyLevel = ConflictLevel.STANDARD.name,
            valueHash = hash,
            value = if (deleted) null else value
        )
        return ConflictDocument(
            active = active,
            history = emptyList(),
            policyLevel = ConflictLevel.STANDARD.name,
            policyVersion = 1
        )
    }

    /** Wraps a decoded stream into a document. */
    fun documentFor(decoded: DecodedStream, dto: AppStreamDto): ConflictDocument? = when (decoded) {
        is DecodedStream.Document -> decoded.document
        is DecodedStream.Legacy -> legacyDocument(dto.copy(data = decoded.value, deleted = decoded.deleted))
        is DecodedStream.Undecodable -> null
    }

    /**
     * Creates the next local causal version. The clock always ticks and the
     * app clock is monotonic per stream, even when the device wall clock is
     * behind the previous writer.
     */
    fun createLocalDocument(
        current: ConflictDocument?,
        value: JsonElement?,
        deleted: Boolean,
        requestedUpdatedAt: Long,
        originDeviceId: String,
        policy: ConflictPolicy,
        operationId: String
    ): ConflictDocument {
        val previous = current?.active
        val origin = originDeviceId.trim().take(128).ifEmpty { "local" }
        val clock = (previous?.clock ?: VectorClock()).tick(origin)
        val minimum = previous?.let { bump(it.updatedAt) } ?: 0L
        val updatedAt = maxOf(requestedUpdatedAt.coerceAtLeast(0L), minimum)
        val actualValue = if (deleted) null else value
        val hash = valueHash(actualValue)
        val opId = operationId.ifBlank {
            "op-" + sha256Hex(
                "$origin|$updatedAt|${clock.canonical()}|${previous?.versionId.orEmpty()}|$hash|$deleted"
            ).take(24)
        }
        val versionId = "v-" + sha256Hex(
            "$origin|$updatedAt|${clock.canonical()}|${previous?.versionId.orEmpty()}|$opId|$hash|$deleted"
        ).take(24)
        val active = ConflictVersion(
            versionId = versionId,
            originDeviceId = origin,
            updatedAt = updatedAt,
            clock = clock,
            parentVersionId = previous?.versionId,
            deleted = deleted,
            policyVersion = policy.policyVersion,
            policyLevel = policy.level.name,
            operationId = opId,
            valueHash = hash,
            preservedReason = "",
            value = actualValue
        )
        val candidates = mutableListOf<ConflictVersion>()
        previous?.let {
            candidates += it.copy(
                preservedReason = if (it.preservedReason.isBlank()) "ancestor" else it.preservedReason
            )
        }
        current?.history?.let { candidates += it }
        val history = compactHistory(candidates, active.versionId, policy, protectConflicts = false)
        return ConflictDocument(
            active = active,
            history = history,
            policyLevel = policy.level.name,
            policyVersion = policy.policyVersion,
            pendingManual = false,
            conflictId = "",
            resolvedBy = "",
            unresolvedFields = emptyList()
        )
    }

    /**
     * Merges a local document with an incoming remote document using causal
     * metadata first and the application's effective policy second.
     */
    fun resolve(
        appId: String,
        atenaId: String,
        contract: String,
        localDto: AppStreamDto,
        localDoc: ConflictDocument,
        remoteDto: AppStreamDto,
        remoteDoc: ConflictDocument,
        localPolicy: ConflictPolicy,
        resolvers: Map<String, ConflictResolver>,
        crdtType: CrdtType?,
        now: Long
    ): MergeOutcome {
        val versions = LinkedHashMap<String, ConflictVersion>()
        fun add(version: ConflictVersion) {
            if (version.versionId.isEmpty()) return
            val existing = versions[version.versionId]
            versions[version.versionId] = if (existing == null) version else {
                val withValue = when {
                    existing.value == null && version.value != null -> version
                    existing.value != null && version.value == null -> existing
                    else -> if (compareVersions(version, existing) > 0) version else existing
                }
                withValue.copy(
                    preservedReason = when {
                        existing.preservedReason.startsWith("manual") -> existing.preservedReason
                        version.preservedReason.startsWith("manual") -> version.preservedReason
                        existing.preservedReason.isNotEmpty() -> existing.preservedReason
                        else -> version.preservedReason
                    }
                )
            }
        }
        add(localDoc.active)
        localDoc.history.forEach(::add)
        add(remoteDoc.active)
        remoteDoc.history.forEach(::add)

        val localActive = localDoc.active
        val remoteActive = remoteDoc.active

        // Same semantic version: keep the representation with the newest metadata.
        if (localActive.versionId == remoteActive.versionId) {
            val remoteWins = compareVersions(remoteActive, localActive) > 0
            return if (remoteWins && remoteDto.updatedAt >= localActive.updatedAt) {
                MergeOutcome(MergeAction.APPLY_REMOTE, remoteDoc)
            } else {
                MergeOutcome(MergeAction.KEEP_LOCAL, localDoc)
            }
        }

        // Compute causal heads from all known versions. Equal clocks represent
        // the same causal point (e.g. two different merge groupings of the
        // same concurrent events); collapse them deterministically so history
        // differences cannot keep inventing new merge identities.
        val allVersions = versions.values.toList()
        val maximal = allVersions.filter { candidate ->
            allVersions.none { other ->
                other.versionId != candidate.versionId &&
                    other.clock.relation(candidate.clock) == CausalRelation.DOMINATES
            }
        }
        val heads = maximal
            .groupBy { Triple(it.clock.canonical(), it.deleted, it.valueHash) }
            .values
            .map { group -> group.maxWith(::compareVersions) }
            .sortedWith(compareBy({ it.clock.canonical() }, { it.deleted }, { it.valueHash }, { it.versionId }))

        val relation = localActive.clock.relation(remoteActive.clock)
        val remoteDominatesAllHeads = relation == CausalRelation.DOMINATED &&
            heads.all { it.versionId == remoteActive.versionId || remoteActive.clock.covers(it.clock) }
        if (remoteDominatesAllHeads) {
            val policy = effectivePolicy(localDoc, remoteDoc, localPolicy, versions)
            val history = buildHistory(
                versions = versions,
                activeId = remoteActive.versionId,
                overrides = mapOf(localActive.versionId to "ancestor"),
                policy = policy,
                protectConflicts = remoteDoc.policyVersion > localPolicy.policyVersion,
                now = now
            )
            // Causality wins even when the writer's wall clock is behind:
            // bump the wire timestamp so transports never regress it back to
            // the dominated local snapshot.
            val wireFloor = maxOf(localDto.updatedAt, remoteDto.updatedAt, remoteActive.updatedAt)
            val rebased = if (remoteActive.updatedAt < wireFloor) {
                remoteActive.copy(updatedAt = bump(wireFloor))
            } else {
                remoteActive
            }
            val doc = remoteDoc.copy(
                active = rebased.copy(
                    policyLevel = policy.level.name,
                    policyVersion = policy.policyVersion
                ),
                history = history,
                policyLevel = policy.level.name,
                policyVersion = policy.policyVersion
            )
            return MergeOutcome(MergeAction.APPLY_REMOTE, doc)
        }

        val localDominatesRemote = relation == CausalRelation.DOMINATES
        if (localDominatesRemote) {
            // Causality says local is newer. If the wire timestamp suggests the
            // opposite (clock skew or a stale peer), bump the local wire clock
            // without inventing a new causal version, so peers converge back.
            val remoteWinsWire = compareVersions(
                remoteActive.copy(versionId = localActive.versionId),
                localActive
            ) >= 0 || remoteDto.updatedAt > localActive.updatedAt
            return if (remoteWinsWire) {
                val newUpdated = bump(
                    maxOf(localActive.updatedAt, remoteActive.updatedAt, remoteDto.updatedAt)
                )
                val origin = localActive.originDeviceId.ifEmpty { remoteActive.originDeviceId }
                val rebased = localActive.copy(updatedAt = newUpdated, originDeviceId = origin)
                MergeOutcome(
                    MergeAction.REBASE_LOCAL,
                    localDoc.copy(
                        active = rebased,
                        history = localDoc.history,
                        policyLevel = localDoc.policyLevel,
                        policyVersion = localDoc.policyVersion
                    )
                )
            } else {
                MergeOutcome(MergeAction.KEEP_LOCAL, localDoc)
            }
        }

        // Equal clocks with the same semantic content can arise from
        // different merge groupings of the same concurrent events. Pick one
        // canonical active identity and merge histories instead of inventing
        // a new merge identity on every exchange (which would prevent
        // convergence). Equal clocks with different values stay conflicts.
        if (relation == CausalRelation.EQUAL &&
            localActive.deleted == remoteActive.deleted &&
            localActive.valueHash == remoteActive.valueHash
        ) {
            val canonicalIsRemote = compareVersions(remoteActive, localActive) >= 0
            val canonical = if (canonicalIsRemote) remoteActive else localActive
            val owner = if (canonicalIsRemote) remoteDoc else localDoc
            val policy = effectivePolicy(localDoc, remoteDoc, localPolicy, versions)
            val protectConflicts = remoteDoc.policyVersion > localPolicy.policyVersion ||
                maxOf(localDoc.policyVersion, remoteDoc.policyVersion) > localPolicy.policyVersion
            val history = buildHistory(
                versions = versions,
                activeId = canonical.versionId,
                overrides = emptyMap(),
                policy = policy,
                protectConflicts = protectConflicts,
                now = now
            )
            val wireFloor = maxOf(
                localActive.updatedAt,
                remoteActive.updatedAt,
                localDto.updatedAt,
                remoteDto.updatedAt
            )
            val active = canonical.copy(
                updatedAt = bump(wireFloor),
                policyLevel = policy.level.name,
                policyVersion = policy.policyVersion
            )
            val doc = owner.copy(
                active = active,
                history = history,
                policyLevel = policy.level.name,
                policyVersion = policy.policyVersion
            )
            return MergeOutcome(MergeAction.APPLY_REMOTE, doc)
        }

        // Concurrent (or equal clocks with different values): resolve with policy.
        val policy = effectivePolicy(localDoc, remoteDoc, localPolicy, versions)
        val protectConflicts = remoteDoc.policyVersion > localPolicy.policyVersion ||
            maxOf(localDoc.policyVersion, remoteDoc.policyVersion) > localPolicy.policyVersion
        val winner = heads.maxWithOrNull(::compareVersions) ?: remoteActive
        val conflictId = "c-" + sha256Hex(
            heads.map { it.versionId }.sorted().joinToString("|")
        ).take(20)
        val mergedClock = heads.map { it.clock }.fold(VectorClock()) { acc, clock -> acc.merge(clock) }
        val baseUpdated = maxOf(
            localActive.updatedAt,
            remoteActive.updatedAt,
            localDto.updatedAt,
            remoteDto.updatedAt,
            heads.maxOfOrNull { it.updatedAt } ?: 0L
        )
        val newUpdatedAt = bump(baseUpdated)

        fun resolvedActive(
            value: JsonElement?,
            deleted: Boolean,
            method: String
        ): ConflictVersion {
            val hash = valueHash(if (deleted) null else value)
            // Derive the resolved identity from the merged causal point and
            // content, not from the intermediate head identities, so any
            // arrival order that reaches the same causal state converges to
            // the same active version id.
            val versionId = "r-" + sha256Hex(
                "${mergedClock.canonical()}|$hash|$deleted|$method|${policy.policyVersion}"
            ).take(24)
            return ConflictVersion(
                versionId = versionId,
                originDeviceId = winner.originDeviceId.ifEmpty { "atena-merge" },
                updatedAt = newUpdatedAt,
                clock = mergedClock,
                parentVersionId = winner.versionId,
                deleted = deleted,
                policyVersion = policy.policyVersion,
                policyLevel = policy.level.name,
                operationId = "resolve-$conflictId",
                valueHash = hash,
                value = if (deleted) null else value
            )
        }

        fun priorProtectedHistory(): List<ConflictVersion> = versions.values
            .filter { it.versionId !in heads.map { h -> h.versionId }.toSet() }
            .filter { it.preservedReason.startsWith("conflict") || it.preservedReason.startsWith("manual") }
            .map { it.copy() }

        return when (policy.level) {
            ConflictLevel.MINIMAL -> {
                // Traditional LWW: active is the deterministic winner, no new
                // conflict history. Pre-existing protected versions from a peer
                // are not destroyed.
                val history = compactHistory(
                    priorProtectedHistory(),
                    winner.versionId,
                    policy.copy(retention = RetentionPolicy(maxHistoryVersions = policy.retention.maxHistoryVersions.coerceAtLeast(0))),
                    protectConflicts = false
                )
                val doc = ConflictDocument(
                    active = winner.copy(
                        policyLevel = policy.level.name,
                        policyVersion = policy.policyVersion
                    ),
                    history = history,
                    policyLevel = policy.level.name,
                    policyVersion = policy.policyVersion,
                    pendingManual = false,
                    conflictId = "",
                    resolvedBy = "lww",
                    unresolvedFields = emptyList()
                )
                return MergeOutcome(
                    MergeAction.RESOLVED,
                    doc,
                    ResolutionDescriptor.Auto(ResolutionMethod.LWW)
                )
            }

            ConflictLevel.STANDARD -> {
                val active = resolvedActive(
                    winner.value,
                    winner.deleted,
                    method = "lww"
                )
                val losers = heads.filter { it.versionId != winner.versionId }
                val overrides = heads.associate {
                    it.versionId to if (it.versionId == winner.versionId) "resolved-head" else "conflict"
                }
                val history = buildHistory(
                    versions = versions,
                    activeId = active.versionId,
                    overrides = overrides,
                    policy = policy,
                    protectConflicts = protectConflicts,
                    now = now
                )
                val doc = ConflictDocument(
                    active = active,
                    history = history,
                    policyLevel = policy.level.name,
                    policyVersion = policy.policyVersion,
                    pendingManual = false,
                    conflictId = conflictId,
                    resolvedBy = "lww",
                    unresolvedFields = emptyList()
                )
                return MergeOutcome(
                    MergeAction.RESOLVED,
                    doc,
                    ResolutionDescriptor.Preserved(
                        conflictId = conflictId,
                        reason = "lww-loser-preserved",
                        preserved = losers.map { it.withReason("conflict", versions) }
                    )
                )
            }

            ConflictLevel.ENHANCED -> {
                val tombstoneHeads = heads.filter { it.deleted }
                val liveHeads = heads.filterNot { it.deleted }
                if (tombstoneHeads.isNotEmpty() && liveHeads.isNotEmpty()) {
                    val active = resolvedActive(null, deleted = true, method = "tombstone")
                    val overrides = heads.associate {
                        it.versionId to if (it.deleted) "resolved-head" else "conflict"
                    }
                    val history = buildHistory(
                        versions = versions,
                        activeId = active.versionId,
                        overrides = overrides,
                        policy = policy,
                        protectConflicts = protectConflicts,
                        now = now
                    )
                    val doc = ConflictDocument(
                        active = active,
                        history = history,
                        policyLevel = policy.level.name,
                        policyVersion = policy.policyVersion,
                        pendingManual = false,
                        conflictId = conflictId,
                        resolvedBy = "tombstone-delete-wins",
                        unresolvedFields = emptyList()
                    )
                    return MergeOutcome(
                        MergeAction.RESOLVED,
                        doc,
                        ResolutionDescriptor.Preserved(
                            conflictId = conflictId,
                            reason = "concurrent-tombstone-wins",
                            preserved = liveHeads.map { it.withReason("conflict", versions) }
                        )
                    )
                }
                val ancestor = findCommonAncestor(heads, versions.values)
                val merge = if (ancestor != null) {
                    JsonMerge.threeWay(ancestor.value, heads.map { it.value })
                } else {
                    JsonMerge.twoWay(heads.map { it.value })
                }
                return if (merge.conflicts.isEmpty() && (merge.value != null || heads.all { it.deleted })) {
                    val active = resolvedActive(
                        merge.value,
                        deleted = false,
                        method = if (ancestor != null) "enhanced-three-way" else "enhanced-field-merge"
                    )
                    val history = buildHistory(
                        versions = versions,
                        activeId = active.versionId,
                        overrides = heads.associate { it.versionId to "ancestor" },
                        policy = policy,
                        protectConflicts = protectConflicts,
                        now = now
                    )
                    val doc = ConflictDocument(
                        active = active,
                        history = history,
                        policyLevel = policy.level.name,
                        policyVersion = policy.policyVersion,
                        pendingManual = false,
                        conflictId = conflictId,
                        resolvedBy = activeMethodLabel(ancestor != null),
                        unresolvedFields = emptyList()
                    )
                    MergeOutcome(
                        MergeAction.RESOLVED,
                        doc,
                        ResolutionDescriptor.Auto(
                            method = ResolutionMethod.FIELD_MERGE,
                            mergedFields = merge.mergedFields,
                            preserved = emptyList()
                        )
                    )
                } else {
                    val active = resolvedActive(
                        winner.value,
                        winner.deleted,
                        method = "enhanced-unsafe-lww"
                    )
                    val history = buildHistory(
                        versions = versions,
                        activeId = active.versionId,
                        overrides = heads.associate { it.versionId to "conflict" },
                        policy = policy,
                        protectConflicts = protectConflicts,
                        now = now
                    )
                    val doc = ConflictDocument(
                        active = active,
                        history = history,
                        policyLevel = policy.level.name,
                        policyVersion = policy.policyVersion,
                        pendingManual = false,
                        conflictId = conflictId,
                        resolvedBy = "lww-unsafe-merge",
                        unresolvedFields = merge.conflicts
                    )
                    MergeOutcome(
                        MergeAction.RESOLVED,
                        doc,
                        ResolutionDescriptor.Preserved(
                            conflictId = conflictId,
                            reason = "incompatible-fields:${merge.conflicts.joinToString(",")}",
                            preserved = heads.map { it.withReason("conflict", versions) }
                        )
                    )
                }
            }

            ConflictLevel.ADVANCED -> {
                val tombstoneHeads = heads.filter { it.deleted }
                val liveHeads = heads.filterNot { it.deleted }
                if (tombstoneHeads.isNotEmpty() && liveHeads.isNotEmpty()) {
                    val active = resolvedActive(null, deleted = true, method = "tombstone")
                    val overrides = heads.associate {
                        it.versionId to if (it.deleted) "resolved-head" else "conflict"
                    }
                    val history = buildHistory(
                        versions = versions,
                        activeId = active.versionId,
                        overrides = overrides,
                        policy = policy,
                        protectConflicts = protectConflicts,
                        now = now
                    )
                    val doc = ConflictDocument(
                        active = active,
                        history = history,
                        policyLevel = policy.level.name,
                        policyVersion = policy.policyVersion,
                        pendingManual = false,
                        conflictId = conflictId,
                        resolvedBy = "tombstone-delete-wins",
                        unresolvedFields = emptyList()
                    )
                    return MergeOutcome(
                        MergeAction.RESOLVED,
                        doc,
                        ResolutionDescriptor.Preserved(
                            conflictId = conflictId,
                            reason = "concurrent-tombstone-wins",
                            preserved = liveHeads.map { it.withReason("conflict", versions) }
                        )
                    )
                }

                val ancestor = findCommonAncestor(heads, versions.values)
                val probe = if (ancestor != null) {
                    JsonMerge.threeWay(ancestor.value, heads.map { it.value })
                } else {
                    JsonMerge.twoWay(heads.map { it.value })
                }

                if (crdtType != null) {
                    val merged = CrdtMerger.merge(crdtType, heads.map { it.value })
                    if (merged != null) {
                        val active = resolvedActive(merged, deleted = false, method = "crdt-${crdtType.name}")
                        val history = buildHistory(
                            versions = versions,
                            activeId = active.versionId,
                            overrides = heads.associate { it.versionId to "ancestor" },
                            policy = policy,
                            protectConflicts = protectConflicts,
                            now = now
                        )
                        val doc = ConflictDocument(
                            active = active,
                            history = history,
                            policyLevel = policy.level.name,
                            policyVersion = policy.policyVersion,
                            pendingManual = false,
                            conflictId = conflictId,
                            resolvedBy = "crdt:${crdtType.name}",
                            unresolvedFields = emptyList()
                        )
                        return MergeOutcome(
                            MergeAction.RESOLVED,
                            doc,
                            ResolutionDescriptor.Auto(ResolutionMethod.CRDT)
                        )
                    }
                }

                val resolver = resolvers[contract]
                    ?: resolvers["$appId|$contract"]
                if (resolver != null) {
                    val orderedHeads = heads.sortedBy { it.versionId }
                    val context = ConflictContext(
                        appId = appId,
                        atenaId = atenaId,
                        contract = contract,
                        base = ancestor?.value,
                        heads = orderedHeads.map { HeadValue(it, it.value) },
                        local = localActive.value,
                        remote = remoteActive.value,
                        conflicts = probe.conflicts
                    )
                    val decision = try {
                        resolver.resolve(context)
                    } catch (error: Throwable) {
                        throw ResolutionException(
                            "custom resolver '${resolver.name}' failed: ${error.message}",
                            error
                        )
                    }
                    when (decision) {
                        is ResolverDecision.Resolved -> {
                            val active = resolvedActive(decision.value, deleted = false, method = "custom-${resolver.name}")
                            val history = buildHistory(
                                versions = versions,
                                activeId = active.versionId,
                                overrides = heads.associate { it.versionId to "ancestor" },
                                policy = policy,
                                protectConflicts = protectConflicts,
                                now = now
                            )
                            val doc = ConflictDocument(
                                active = active,
                                history = history,
                                policyLevel = policy.level.name,
                                policyVersion = policy.policyVersion,
                                pendingManual = false,
                                conflictId = conflictId,
                                resolvedBy = "custom:${resolver.name}",
                                unresolvedFields = emptyList()
                            )
                            return MergeOutcome(
                                MergeAction.RESOLVED,
                                doc,
                                ResolutionDescriptor.Auto(ResolutionMethod.CUSTOM)
                            )
                        }
                        ResolverDecision.Manual -> {
                            return manualOutcome(
                                heads, winner, { v, d, m -> resolvedActive(v, d, m) }, versions, policy,
                                conflictId, probe.conflicts, protectConflicts, now
                            )
                        }
                        ResolverDecision.Unresolved -> Unit
                    }
                }

                if (probe.conflicts.isEmpty() && (probe.value != null || heads.all { it.deleted })) {
                    val active = resolvedActive(
                        probe.value,
                        deleted = false,
                        method = if (ancestor != null) "advanced-three-way" else "advanced-field-merge"
                    )
                    val history = buildHistory(
                        versions = versions,
                        activeId = active.versionId,
                        overrides = heads.associate { it.versionId to "ancestor" },
                        policy = policy,
                        protectConflicts = protectConflicts,
                        now = now
                    )
                    val doc = ConflictDocument(
                        active = active,
                        history = history,
                        policyLevel = policy.level.name,
                        policyVersion = policy.policyVersion,
                        pendingManual = false,
                        conflictId = conflictId,
                        resolvedBy = if (ancestor != null) "three-way" else "field-merge",
                        unresolvedFields = emptyList()
                    )
                    return MergeOutcome(
                        MergeAction.RESOLVED,
                        doc,
                        ResolutionDescriptor.Auto(
                            method = if (ancestor != null) ResolutionMethod.THREE_WAY else ResolutionMethod.FIELD_MERGE,
                            mergedFields = probe.mergedFields
                        )
                    )
                }

                if (policy.allowManualResolution) {
                    return manualOutcome(
                        heads, winner, { v, d, m -> resolvedActive(v, d, m) }, versions, policy,
                        conflictId, probe.conflicts, protectConflicts, now
                    )
                }
                val active = resolvedActive(winner.value, winner.deleted, method = "advanced-lww")
                val history = buildHistory(
                    versions = versions,
                    activeId = active.versionId,
                    overrides = heads.associate { it.versionId to "conflict" },
                    policy = policy,
                    protectConflicts = protectConflicts,
                    now = now
                )
                val doc = ConflictDocument(
                    active = active,
                    history = history,
                    policyLevel = policy.level.name,
                    policyVersion = policy.policyVersion,
                    pendingManual = false,
                    conflictId = conflictId,
                    resolvedBy = "lww",
                    unresolvedFields = probe.conflicts
                )
                return MergeOutcome(
                    MergeAction.RESOLVED,
                    doc,
                    ResolutionDescriptor.Preserved(
                        conflictId = conflictId,
                        reason = "incompatible-fields:${probe.conflicts.joinToString(",")}",
                        preserved = heads.map { it.withReason("conflict", versions) }
                    )
                )
            }
        }
    }

    private fun manualOutcome(
        heads: List<ConflictVersion>,
        winner: ConflictVersion,
        resolvedActive: (JsonElement?, Boolean, String) -> ConflictVersion,
        versions: Map<String, ConflictVersion>,
        policy: ConflictPolicy,
        conflictId: String,
        fields: List<String>,
        protectConflicts: Boolean,
        now: Long
    ): MergeOutcome {
        val active = resolvedActive(winner.value, winner.deleted, "manual-pending")
        val history = buildHistory(
            versions = versions,
            activeId = active.versionId,
            overrides = heads.associate { it.versionId to "manual" },
            policy = policy,
            protectConflicts = protectConflicts,
            now = now
        )
        val doc = ConflictDocument(
            active = active,
            history = history,
            policyLevel = policy.level.name,
            policyVersion = policy.policyVersion,
            pendingManual = true,
            conflictId = conflictId,
            resolvedBy = "manual-pending",
            unresolvedFields = fields
        )
        return MergeOutcome(
            MergeAction.RESOLVED,
            doc,
            ResolutionDescriptor.Manual(
                conflictId = conflictId,
                fields = fields,
                preserved = heads.map { it.withReason("manual", versions) }
            )
        )
    }

    /** Applies a developer's manual decision on top of a pending conflict. */
    fun resolveManualDocument(
        current: ConflictDocument,
        value: JsonElement?,
        deleted: Boolean,
        policy: ConflictPolicy,
        deviceId: String,
        now: Long
    ): ConflictDocument {
        val previous = current.active
        val origin = deviceId.ifBlank { previous.originDeviceId.ifBlank { "manual" } }
        val clock = previous.clock.tick(origin)
        val updatedAt = bump(maxOf(previous.updatedAt, now))
        val actualValue = if (deleted) null else value
        val hash = valueHash(actualValue)
        val versionId = "m-" + sha256Hex(
            "${previous.versionId}|$origin|$updatedAt|${clock.canonical()}|$hash|$deleted"
        ).take(24)
        val active = ConflictVersion(
            versionId = versionId,
            originDeviceId = origin,
            updatedAt = updatedAt,
            clock = clock,
            parentVersionId = previous.versionId,
            deleted = deleted,
            policyVersion = policy.policyVersion,
            policyLevel = policy.level.name,
            operationId = "manual-${current.conflictId}",
            valueHash = hash,
            preservedReason = "",
            value = actualValue
        )
        val candidates = mutableListOf<ConflictVersion>()
        candidates += previous.copy(
            preservedReason = if (previous.preservedReason.isBlank()) "ancestor" else previous.preservedReason
        )
        current.history.forEach {
            // Manual decisions close pending manual versions but keep them in
            // the bounded history as recoverable conflict versions.
            candidates += it
        }
        val history = compactHistory(candidates, active.versionId, policy, protectConflicts = false)
        return ConflictDocument(
            active = active,
            history = history,
            policyLevel = policy.level.name,
            policyVersion = policy.policyVersion,
            pendingManual = false,
            conflictId = "",
            resolvedBy = "manual",
            unresolvedFields = emptyList()
        )
    }

    fun effectivePolicy(
        localDoc: ConflictDocument,
        remoteDoc: ConflictDocument,
        localPolicy: ConflictPolicy,
        versions: Map<String, ConflictVersion>
    ): ConflictPolicy {
        val remoteVersion = maxOf(
            remoteDoc.policyVersion,
            remoteDoc.active.policyVersion,
            remoteDoc.history.maxOfOrNull { it.policyVersion } ?: 1,
            versions.values.maxOfOrNull { it.policyVersion } ?: 1
        )
        val remoteLevel = listOf(
            remoteDoc.active.level(),
            ConflictLevel.parse(remoteDoc.policyLevel),
            versions.values.map { it.level() }.maxByOrNull { it.ordinal } ?: ConflictLevel.MINIMAL
        ).maxByOrNull { it.ordinal } ?: ConflictLevel.MINIMAL
        return if (localPolicy.policyVersion >= remoteVersion) {
            localPolicy.copy(policyVersion = localPolicy.policyVersion)
        } else {
            // A device with an outdated policy cannot destroy what a newer
            // policy still preserves: raise to the stricter level.
            localPolicy.copy(
                level = ConflictPolicyRegistry.maxLevel(localPolicy.level, remoteLevel),
                policyVersion = remoteVersion
            )
        }
    }

    private fun maxOfLevel(a: ConflictLevel, b: ConflictLevel): ConflictLevel =
        if (a.ordinal >= b.ordinal) a else b

    private fun activeMethodLabel(hasAncestor: Boolean): String =
        if (hasAncestor) "field-merge-with-ancestor" else "field-merge"

    fun findCommonAncestor(
        heads: List<ConflictVersion>,
        all: Collection<ConflictVersion>
    ): ConflictVersion? {
        val headIds = heads.map { it.versionId }.toSet()
        return all.filter { candidate ->
            candidate.versionId !in headIds &&
                heads.all { head -> head.clock.covers(candidate.clock) }
        }.maxWithOrNull(
            compareBy<ConflictVersion>(
                { it.clock.entries.values.sum() },
                { it.updatedAt },
                { it.versionId }
            )
        )
    }

    private fun ConflictVersion.withReason(reason: String, versions: Map<String, ConflictVersion>): ConflictVersion {
        val merged = versions[versionId] ?: this
        return merged.copy(preservedReason = reason)
    }

    fun buildHistory(
        versions: Map<String, ConflictVersion>,
        activeId: String,
        overrides: Map<String, String>,
        policy: ConflictPolicy,
        protectConflicts: Boolean,
        now: Long
    ): List<ConflictVersion> {
        val candidates = versions.values
            .filter { it.versionId != activeId }
            .map { version ->
                val override = overrides[version.versionId]
                val reason = when {
                    // Applying a causally newer resolved document must not
                    // demote a version that was already protected there.
                    override == "ancestor" && version.requiresProtection() -> version.preservedReason
                    override == "resolved-head" && version.requiresProtection() -> version.preservedReason
                    else -> override ?: version.preservedReason
                }
                version.copy(preservedReason = reason)
            }
        return compactHistory(candidates, activeId, policy, protectConflicts, now)
    }

    /**
     * Bounded, deterministic compaction. Never drops the active version or
     * pending-manual versions; conflict versions are kept within retention
     * (or without cap when protecting against an outdated policy).
     */
    fun compactHistory(
        input: Collection<ConflictVersion>,
        activeId: String,
        policy: ConflictPolicy,
        protectConflicts: Boolean,
        now: Long = System.currentTimeMillis()
    ): List<ConflictVersion> {
        val dedup = LinkedHashMap<String, ConflictVersion>()
        for (version in input) {
            if (version.versionId == activeId) continue
            val existing = dedup[version.versionId]
            if (existing == null) {
                dedup[version.versionId] = version
            } else if (existing.preservedReason.startsWith("manual") || !version.preservedReason.startsWith("manual")) {
                dedup[version.versionId] = if (version.value != null || existing.value == null) version else existing
            }
        }
        val all = dedup.values.toList()
        val manual = all.filter { it.preservedReason.startsWith("manual") }
        val conflicts = all.filter {
            !it.preservedReason.startsWith("manual") &&
                (it.preservedReason.startsWith("conflict") || it.preservedReason.startsWith("resolved"))
        }
        val others = all.filterNot { it in manual || it in conflicts }

        val retention = policy.retention
        val nowSafe = now
        fun ageAllowed(v: ConflictVersion): Boolean {
            if (retention.maxAgeMs <= 0L || v.updatedAt <= 0L) return true
            return nowSafe - v.updatedAt <= retention.maxAgeMs
        }
        val orderedOthers = others
            .filter(::ageAllowed)
            .sortedWith(
                compareByDescending<ConflictVersion> { it.updatedAt }
                    .thenByDescending { it.versionId }
            )
        val maxCount = retention.maxHistoryVersions.coerceAtLeast(0)
        val selected = mutableListOf<ConflictVersion>()
        selected += manual
        if (protectConflicts) {
            selected += conflicts
            val remaining = (maxCount - selected.size).coerceAtLeast(0)
            selected += orderedOthers.take(remaining)
        } else {
            val conflictBudget = maxCount
            val orderedConflicts = conflicts
                .filter(::ageAllowed)
                .sortedWith(
                    compareByDescending<ConflictVersion> { it.updatedAt }
                        .thenByDescending { it.versionId }
                )
            val keptConflicts = if (protectConflicts) orderedConflicts else orderedConflicts.take(conflictBudget)
            selected += keptConflicts
            val remaining = (maxCount - selected.size).coerceAtLeast(0)
            selected += orderedOthers.take(remaining)
        }

        // Byte budget: drop lowest-priority non-manual versions first.
        var result = selected.toMutableList()
        if (retention.maxBytes > 0L) {
            fun sizeOf(v: ConflictVersion): Long =
                (ConflictEnvelopeCodec.canonical(v.value).length + v.versionId.length + 64).toLong()
            var total = result.sumOf { sizeOf(it) }
            val dropOrder = result
                .filterNot { it.preservedReason.startsWith("manual") }
                .filterNot { protectConflicts && it.preservedReason.startsWith("conflict") }
                .sortedWith(
                    compareBy<ConflictVersion> { it.updatedAt }
                        .thenBy { it.versionId }
                )
            for (candidate in dropOrder) {
                if (total <= retention.maxBytes) break
                result.remove(candidate)
                total -= sizeOf(candidate)
            }
        }
        // Deterministic order independent of arrival order.
        return result.distinctBy { it.versionId }
            .sortedWith(compareBy<ConflictVersion> { it.updatedAt }.thenBy { it.versionId })
    }
}
