/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.conflict

import kotlinx.serialization.Serializable

/**
 * The four resolution levels of Atena Connections.
 *
 * The policy is always resolved per `(app_id, contract)`; there is no mutable
 * global setting shared between applications.
 */
@Serializable
enum class ConflictLevel {
    /** Traditional LWW, deterministic tie-break, no extra conflict history. */
    MINIMAL,

    /** LWW active version, concurrent losers preserved for recovery. Default. */
    STANDARD,

    /** STANDARD + automatic field merge, limited history and ancestor lookup. */
    ENHANCED,

    /** ENHANCED + three-way merge, custom resolvers, supported CRDTs and manual resolution. */
    ADVANCED;

    companion object {
        fun parse(value: String?): ConflictLevel =
            entries.firstOrNull { it.name.equals(value?.trim(), ignoreCase = true) } ?: STANDARD
    }
}

/**
 * Retention of conflict versions. History is always bounded; versions still
 * needed for manual resolution are kept regardless of the limits below.
 */
@Serializable
data class RetentionPolicy(
    /** Maximum number of non-active versions kept per stream. */
    val maxHistoryVersions: Int = 32,
    /** Optional age limit in milliseconds (0 disables age-based compaction). */
    val maxAgeMs: Long = 0L,
    /** Optional serialized-history budget in bytes (0 disables byte compaction). */
    val maxBytes: Long = 0L
)

/** Effective policy of one stream. [policyVersion] versions policy migrations. */
@Serializable
data class ConflictPolicy(
    val level: ConflictLevel = ConflictLevel.STANDARD,
    val policyVersion: Int = 1,
    val retention: RetentionPolicy = RetentionPolicy(),
    val allowManualResolution: Boolean = true
) {
    init {
        require(policyVersion >= 1) { "policyVersion must be >= 1" }
    }
}

/** Key used to isolate contract policies by application. */
data class ContractPolicyKey(val appId: String, val contract: String)

/**
 * Immutable registry of per-application and per-contract policies.
 *
 * Resolution order: specific contract policy -> application policy ->
 * [ConflictPolicy] with STANDARD. Applications never affect each other.
 */
class ConflictPolicyRegistry(
    private val appPolicies: Map<String, ConflictPolicy> = emptyMap(),
    private val contractPolicies: Map<ContractPolicyKey, ConflictPolicy> = emptyMap(),
    private val defaultPolicy: ConflictPolicy = ConflictPolicy(ConflictLevel.STANDARD, 1)
) {
    fun policyFor(appId: String, contract: String): ConflictPolicy =
        contractPolicies[ContractPolicyKey(appId, contract)]
            ?: appPolicies[appId]
            ?: ConflictPolicy(
                level = ConflictLevel.STANDARD,
                policyVersion = defaultPolicy.policyVersion,
                retention = defaultPolicy.retention,
                allowManualResolution = defaultPolicy.allowManualResolution
            )

    fun withAppPolicy(appId: String, policy: ConflictPolicy): ConflictPolicyRegistry =
        ConflictPolicyRegistry(appPolicies + (appId to policy), contractPolicies, defaultPolicy)

    fun withContractPolicy(appId: String, contract: String, policy: ConflictPolicy): ConflictPolicyRegistry =
        ConflictPolicyRegistry(
            appPolicies,
            contractPolicies + (ContractPolicyKey(appId, contract) to policy),
            defaultPolicy
        )

    fun appPolicy(appId: String): ConflictPolicy? = appPolicies[appId]

    fun contractPolicy(appId: String, contract: String): ConflictPolicy? =
        contractPolicies[ContractPolicyKey(appId, contract)]

    /**
     * Merge two policies of the same stream after a policy migration. The
     * result keeps the highest version; an outdated device cannot lower the
     * guarantees of a version it does not know yet.
     */
    fun evolve(appId: String, contract: String, local: ConflictPolicy, incomingVersion: Int, incomingLevel: ConflictLevel?): ConflictPolicy {
        val knownVersion = maxOf(local.policyVersion, incomingVersion)
        val level = if (local.policyVersion >= incomingVersion && incomingLevel != null && local.policyVersion > incomingVersion) {
            local.level
        } else if (incomingVersion > local.policyVersion && incomingLevel != null) {
            maxLevel(local.level, incomingLevel)
        } else {
            local.level
        }
        return local.copy(level = level, policyVersion = knownVersion)
    }

    companion object {
        fun maxLevel(a: ConflictLevel, b: ConflictLevel): ConflictLevel =
            if (a.ordinal >= b.ordinal) a else b
    }
}

/** Immutable descriptor passed to the engine for one stream resolution. */
data class ResolvedPolicy(
    val level: ConflictLevel,
    val policyVersion: Int,
    val retention: RetentionPolicy,
    val allowManualResolution: Boolean
)
