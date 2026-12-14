/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.conflict

/**
 * Per-application conflict configuration passed to [com.openappslabs.atena.sdk.AtenaSync].
 *
 * Nothing here is global: two applications, or two contracts of the same
 * application, keep independent policies and metadata. Resolution priority:
 * contract override -> application default -> STANDARD.
 */
data class ConflictConfig(
    /** Default policy of this application. */
    val defaultLevel: ConflictLevel = ConflictLevel.STANDARD,
    /** Contract-specific overrides, keyed by the full contract (`app/name@N`). */
    val contractLevels: Map<String, ConflictLevel> = emptyMap(),
    /** Version of the configured policy (used for policy migration compatibility). */
    val policyVersion: Int = 1,
    val retention: RetentionPolicy = RetentionPolicy(),
    val allowManualResolution: Boolean = true,
    /** Supported CRDT type per contract; contracts not listed are not CRDTs. */
    val crdtContracts: Map<String, CrdtType> = emptyMap(),
    /** Optional end-to-end cipher; the Hub/Sync only see sealed envelopes. */
    val cipher: ConflictPayloadCipher = ConflictPayloadCipher.NONE,
    /** Optional conflict metadata store; defaults to a durable file store. */
    val conflictStore: ConflictStore? = null
) {
    init {
        require(policyVersion >= 1) { "policyVersion must be >= 1" }
    }

    fun buildRegistry(appId: String): ConflictPolicyRegistry {
        val base = ConflictPolicy(
            level = defaultLevel,
            policyVersion = policyVersion,
            retention = retention,
            allowManualResolution = allowManualResolution
        )
        var registry = ConflictPolicyRegistry(defaultPolicy = base)
            .withAppPolicy(appId, base)
        for ((contract, level) in contractLevels) {
            registry = registry.withContractPolicy(
                appId,
                contract,
                base.copy(level = level)
            )
        }
        return registry
    }
}
