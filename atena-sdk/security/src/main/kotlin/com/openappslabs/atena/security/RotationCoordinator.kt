/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.security

data class CommitDecision(
    val accepted: Boolean,
    val loser: Boolean,
    val winner: RotationCommit,
    val idempotent: Boolean = false
)

/**
 * Deterministic resolution for concurrent rotations. Proposals and commits are
 * signed and ordered without contacting the Hub: higher authority epoch wins,
 * then lower issuer device id, then lower attempt id. Retransmissions are
 * idempotent by opId.
 */
class RotationCoordinator(
    private val verifier: SecurityVerifier,
    private val device: DeviceIdentity,
    private val clock: SecurityClock = SecurityClock.System
) {
    private val proposals = HashMap<String, LinkedHashMap<String, RotationProposal>>()
    // All observed commits per context keyed by opId (winners and historical losers).
    private val commits = HashMap<String, LinkedHashMap<String, RotationCommit>>()
    // Current winner per context+generation.
    private val generationWinners = HashMap<String, RotationCommit>()
    // Accepted winner lookup by context+attemptId.
    private val attemptWinners = HashMap<Pair<String, String>, RotationCommit>()

    fun propose(
        contextId: String,
        targetGeneration: Long,
        baseGeneration: Long,
        authorityEpoch: Long = verifier.authorityEpoch,
        now: Long = clock.now()
    ): RotationProposal {
        val attemptId = CryptoRandom.id(16)
        val opId = "proposal:$contextId:$attemptId"
        val unsigned = RotationProposal(
            contextId = contextId,
            opId = opId,
            attemptId = attemptId,
            baseGeneration = baseGeneration,
            targetGeneration = targetGeneration,
            issuerIdentityId = device.identityId,
            issuerDeviceId = device.deviceId,
            authorityEpoch = authorityEpoch,
            createdAt = now
        )
        val signed = unsigned.copy(signature = Encoding.b64(device.sign(unsigned.signingBytes())))
        return mergeProposal(signed)
    }

    fun mergeProposal(proposal: RotationProposal): RotationProposal {
        verifyProposal(proposal)
        val forContext = proposals.getOrPut(proposal.contextId) { LinkedHashMap() }
        val existingByOp = forContext.values.firstOrNull { it.opId == proposal.opId }
        if (existingByOp != null) {
            if (existingByOp == proposal) return existingByOp
            throw AtenaSecurityException("conflicting proposal for opId ${proposal.opId}")
        }
        val existingByAttempt = forContext[proposal.attemptId]
        if (existingByAttempt != null) {
            if (existingByAttempt == proposal) return existingByAttempt
            throw AtenaSecurityException("conflicting proposal for attempt ${proposal.attemptId}")
        }
        forContext[proposal.attemptId] = proposal
        return proposal
    }

    fun proposals(contextId: String): List<RotationProposal> =
        proposals[contextId]?.values?.toList().orEmpty()

    fun resolveWinner(contextId: String, targetGeneration: Long): RotationProposal? =
        proposals(contextId)
            ?.filter { it.targetGeneration == targetGeneration }
            ?.sortedWith(proposalOrder)
            ?.firstOrNull()

    fun commitWinner(
        contextId: String,
        targetGeneration: Long,
        keyId: String,
        now: Long = clock.now()
    ): RotationCommit {
        val winner = resolveWinner(contextId, targetGeneration)
            ?: throw AtenaSecurityException("no proposal for generation $targetGeneration")
        if (winner.issuerIdentityId != device.identityId || winner.issuerDeviceId != device.deviceId) {
            throw AtenaSecurityException("only the deterministic winner may commit")
        }
        val unsigned = RotationCommit(
            contextId = contextId,
            opId = "commit:${winner.opId}",
            attemptId = winner.attemptId,
            generation = targetGeneration,
            keyId = keyId,
            baseGeneration = winner.baseGeneration,
            issuerIdentityId = device.identityId,
            issuerDeviceId = device.deviceId,
            authorityEpoch = winner.authorityEpoch,
            activatedAt = now
        )
        val signed = unsigned.copy(signature = Encoding.b64(device.sign(unsigned.signingBytes())))
        mergeCommit(signed)
        return generationWinners[generationKey(contextId, targetGeneration)] ?: signed
    }

    fun mergeCommit(commit: RotationCommit): CommitDecision {
        verifyCommit(commit)
        val forContext = commits.getOrPut(commit.contextId) { LinkedHashMap() }
        val key = generationKey(commit.contextId, commit.generation)
        val currentWinner = generationWinners[key]

        val existing = forContext[commit.opId]
        if (existing != null) {
            if (existing == commit) {
                val isWinner = currentWinner == commit
                return CommitDecision(
                    accepted = isWinner,
                    loser = !isWinner,
                    winner = currentWinner ?: commit,
                    idempotent = true
                )
            }
            throw AtenaSecurityException("conflicting commit for opId ${commit.opId}")
        }

        if (currentWinner != null) {
            val incomingWins = compareCommits(commit, currentWinner) < 0
            forContext[commit.opId] = commit
            if (incomingWins) {
                generationWinners[key] = commit
                attemptWinners[commit.contextId to commit.attemptId] = commit
                return CommitDecision(accepted = true, loser = false, winner = commit)
            }
            return CommitDecision(accepted = false, loser = true, winner = currentWinner)
        }

        forContext[commit.opId] = commit
        generationWinners[key] = commit
        attemptWinners[commit.contextId to commit.attemptId] = commit
        return CommitDecision(accepted = true, loser = false, winner = commit)
    }

    fun winner(contextId: String, attemptId: String): RotationCommit? =
        attemptWinners[contextId to attemptId]

    /** True when [attemptId] lost the deterministic order and is historical/read-only. */
    fun isLoser(contextId: String, attemptId: String): Boolean {
        val winner = attemptWinners[contextId to attemptId] ?: return false
        val attempts = commits[contextId]?.values?.filter { it.generation == winner.generation } ?: return false
        return attempts.any { it != winner }
    }

    private fun generationKey(contextId: String, generation: Long): String = "$contextId:$generation"

    private fun verifyProposal(proposal: RotationProposal) {
        if (proposal.contextId.isBlank()) throw AtenaSecurityException("proposal context required")
        if (proposal.targetGeneration != proposal.baseGeneration + 1L) {
            throw AtenaSecurityException("proposal must advance one generation")
        }
        if (proposal.signature.isBlank()) throw AtenaSecurityException("proposal not signed")
        verifyIssuerSignature(
            proposal.issuerIdentityId,
            proposal.issuerDeviceId,
            proposal.signingBytes(),
            Encoding.unb64(proposal.signature),
            proposal.createdAt
        )
    }

    private fun verifyCommit(commit: RotationCommit) {
        if (commit.contextId.isBlank() || commit.keyId.isBlank()) throw AtenaSecurityException("invalid commit")
        if (commit.signature.isBlank()) throw AtenaSecurityException("commit not signed")
        verifyIssuerSignature(
            commit.issuerIdentityId,
            commit.issuerDeviceId,
            commit.signingBytes(),
            Encoding.unb64(commit.signature),
            commit.activatedAt
        )
    }

    private fun verifyIssuerSignature(
        identityId: String,
        deviceId: String,
        bytes: ByteArray,
        signature: ByteArray,
        now: Long
    ) {
        if (identityId == verifier.pinned.authorityId) {
            if (!verifier.pinned.publicKey().verify(bytes, signature)) {
                throw AtenaSecurityException("invalid authority signature")
            }
            return
        }
        val cert = verifier.certificate(identityId) ?: throw AtenaSecurityException("unknown issuer")
        if (deviceId.isNotBlank() && cert.deviceId != deviceId) throw AtenaSecurityException("issuer device mismatch")
        val verified = verifier.verifyCertificate(cert, now)
        if (verifier.isRevoked(verified.identityId, verified.deviceId)) throw AtenaSecurityException("issuer revoked")
        if (!Ed25519PublicKey.fromEncoded(verified.signPublicKey).verify(bytes, signature)) {
            throw AtenaSecurityException("invalid rotation signature")
        }
    }

    companion object {
        private val proposalOrder: Comparator<RotationProposal> = compareByDescending<RotationProposal> { it.authorityEpoch }
            .thenBy { it.issuerDeviceId }
            .thenBy { it.attemptId }

        private val commitOrder: Comparator<RotationCommit> = compareByDescending<RotationCommit> { it.authorityEpoch }
            .thenBy { it.issuerDeviceId }
            .thenBy { it.attemptId }

        /** Negative when [candidate] wins over [current]. */
        private fun compareCommits(candidate: RotationCommit, current: RotationCommit): Int =
            commitOrder.compare(candidate, current)
    }
}
