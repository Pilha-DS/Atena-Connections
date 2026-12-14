/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.replication

import com.openappslabs.atena.sdk.model.AppStreamDto
import com.openappslabs.atena.sdk.model.AppStreamSummaryDto
import com.openappslabs.atena.sdk.store.AppStreams
import com.openappslabs.atena.sdk.streamWins

/** One stream that changed during a convergence pass. */
data class ConvergedStream(
    val appId: String,
    val atenaId: String,
    val pushed: Boolean
)

enum class ConvergenceStatus {
    /** Every operation in the pass succeeded. */
    COMPLETE,
    /** The remote answered, but at least one push or pull failed. */
    PARTIAL,
    /** The remote list was unavailable, so nothing could converge. */
    FAILED
}

/**
 * Outcome of one convergence pass. Callers must use [complete] (not simply
 * [changed] > 0) before treating a round as fully confirmed: a partial pass
 * must never acknowledge records whose push or pull failed.
 */
data class ConvergenceResult(
    val changed: Int = 0,
    val status: ConvergenceStatus = ConvergenceStatus.COMPLETE,
    val pushFailures: Int = 0,
    val pullFailures: Int = 0,
    val remoteReachable: Boolean = true
) {
    val complete: Boolean get() = status == ConvergenceStatus.COMPLETE
    val partial: Boolean get() = status == ConvergenceStatus.PARTIAL
    val pushFailed: Boolean get() = pushFailures > 0
    val pullFailed: Boolean get() = pullFailures > 0
}

/**
 * The convergence algorithm shared by peer replication and by the
 * service/hub methods: compare the remote list with the local replica, and per
 * stream keep whichever side holds the winning app clock.
 *
 * The rule is total and deterministic ([streamWins]), so running this twice
 * with the same inputs changes nothing the second time — the anti-loop
 * property the whole architecture relies on.
 */
class StreamConvergence(private val local: AppStreams) {

    suspend fun converge(
        remoteList: List<AppStreamSummaryDto>?,
        pull: suspend (appId: String, atenaId: String) -> AppStreamDto?,
        push: suspend (AppStreamDto) -> Boolean,
        onActivity: ((ConvergedStream) -> Unit)? = null,
        onFailure: ((String) -> Unit)? = null
    ): Int = convergeDetailed(remoteList, pull, push, onActivity, onFailure).changed

    suspend fun convergeDetailed(
        remoteList: List<AppStreamSummaryDto>?,
        pull: suspend (appId: String, atenaId: String) -> AppStreamDto?,
        push: suspend (AppStreamDto) -> Boolean,
        onActivity: ((ConvergedStream) -> Unit)? = null,
        onFailure: ((String) -> Unit)? = null
    ): ConvergenceResult {
        if (remoteList == null) {
            onFailure?.invoke("remote list unavailable")
            return ConvergenceResult(
                changed = 0,
                status = ConvergenceStatus.FAILED,
                pullFailures = 1,
                remoteReachable = false
            )
        }
        val remoteById = remoteList.associateBy { key(it.appId, it.atenaId) }
        val localById = local.list(limit = LIST_LIMIT).associateBy { key(it.appId, it.atenaId) }
        var changed = 0
        var pushFailures = 0
        var pullFailures = 0

        for ((id, localSummary) in localById) {
            val remote = remoteById[id]
            if (remote == null) {
                // A stream the peer has never heard of: push ours.
                val snapshot = local.read(localSummary.appId, localSummary.atenaId) ?: continue
                if (push(snapshot)) {
                    changed++
                    onActivity?.invoke(ConvergedStream(snapshot.appId, snapshot.atenaId, pushed = true))
                } else {
                    pushFailures++
                    onFailure?.invoke("push ${snapshot.appId}/${snapshot.atenaId} failed")
                }
                continue
            }
            if (isSameVersion(remote, localSummary)) continue

            val remoteSnapshot = pull(localSummary.appId, localSummary.atenaId)
            if (remoteSnapshot == null) {
                pullFailures++
                onFailure?.invoke("pull ${localSummary.appId}/${localSummary.atenaId} failed")
                continue
            }
            val localSnapshot = local.read(localSummary.appId, localSummary.atenaId) ?: continue
            if (streamWins(
                    remoteSnapshot.updatedAt, remoteSnapshot.originDeviceId,
                    localSnapshot.updatedAt, localSnapshot.originDeviceId
                )
            ) {
                if (local.applyRemote(remoteSnapshot)) {
                    changed++
                    onActivity?.invoke(ConvergedStream(remoteSnapshot.appId, remoteSnapshot.atenaId, pushed = false))
                }
            } else if (streamWins(
                    localSnapshot.updatedAt, localSnapshot.originDeviceId,
                    remoteSnapshot.updatedAt, remoteSnapshot.originDeviceId
                )
            ) {
                if (push(localSnapshot)) {
                    changed++
                    onActivity?.invoke(ConvergedStream(localSnapshot.appId, localSnapshot.atenaId, pushed = true))
                } else {
                    pushFailures++
                    onFailure?.invoke("push ${localSnapshot.appId}/${localSnapshot.atenaId} failed")
                }
            }
            // Equal clock and equal origin: the two replicas already agree.
        }

        // Streams only the peer has (first contact, or created on another device).
        for ((id, remote) in remoteById) {
            if (id in localById) continue
            val snapshot = pull(remote.appId, remote.atenaId)
            if (snapshot == null) {
                pullFailures++
                onFailure?.invoke("pull ${remote.appId}/${remote.atenaId} failed")
                continue
            }
            if (local.applyRemote(snapshot)) {
                changed++
                onActivity?.invoke(ConvergedStream(remote.appId, remote.atenaId, pushed = false))
            }
        }
        val status = if (pushFailures > 0 || pullFailures > 0) {
            ConvergenceStatus.PARTIAL
        } else {
            ConvergenceStatus.COMPLETE
        }
        return ConvergenceResult(
            changed = changed,
            status = status,
            pushFailures = pushFailures,
            pullFailures = pullFailures,
            remoteReachable = true
        )
    }

    /** Cheap "nothing to do" check: same clock, same state and same payload size. */
    private fun isSameVersion(remote: AppStreamSummaryDto, local: AppStreamSummaryDto): Boolean =
        remote.updatedAt == local.updatedAt &&
            remote.deleted == local.deleted &&
            remote.sizeBytes == local.sizeBytes &&
            remote.contract == local.contract &&
            remote.securityProfile == local.securityProfile &&
            remote.securityVersion == local.securityVersion &&
            // Equal clocks are only "same" when the same device wrote them;
            // otherwise the device-id tie-break still has work to do.
            remote.originDeviceId == local.originDeviceId

    private fun key(appId: String, atenaId: String): String = "$appId/$atenaId"

    companion object {
        /** A replica is a device, not a server: this is far above a person's streams. */
        const val LIST_LIMIT = 5_000
    }
}
