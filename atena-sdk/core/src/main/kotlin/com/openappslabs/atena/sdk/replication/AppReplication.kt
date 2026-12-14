/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.replication

import com.openappslabs.atena.sdk.discovery.DiscoveredPeer
import com.openappslabs.atena.sdk.discovery.PeerSource
import com.openappslabs.atena.sdk.network.NetworkBlockedException
import com.openappslabs.atena.sdk.network.NetworkGate
import com.openappslabs.atena.sdk.selection.TransportCandidate
import com.openappslabs.atena.sdk.selection.TransportFacts
import com.openappslabs.atena.sdk.selection.TransportMethod
import com.openappslabs.atena.sdk.selection.TransportPlan
import com.openappslabs.atena.sdk.selection.TransportSelector
import com.openappslabs.atena.sdk.selection.TransportWeights
import com.openappslabs.atena.sdk.store.AppStreams
import com.openappslabs.atena.sdk.transport.AppTransport
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory

/** One stream moved with one peer, for the app's history. */
data class AppReplicationEvent(
    val peer: DiscoveredPeer,
    val transportId: String,
    val appId: String,
    val atenaId: String,
    val pushed: Boolean
)

/**
 * Replicates the universal app streams between this replica and its peers.
 *
 * Each peer is reached through one lane, and the lane is chosen by the same
 * [TransportSelector] the daemon uses: score, hysteresis, dwell, cooldown and
 * failure backoff. The convergence itself is [StreamConvergence], the same
 * code the service and the hub methods run. There is no server of record
 * here — two replicas that have never seen each other converge by exchanging
 * snapshots.
 *
 * The app usually has a single physical transport; the selector still pays
 * off because the same transport may reach the peer over the shared router or
 * over a private AP (`10.42.0.x`), and those are different lanes in the table.
 */
class AppReplication(
    private val peers: PeerSource,
    private val store: AppStreams,
    private val transports: List<AppTransport>,
    private val activity: ((AppReplicationEvent) -> Unit)? = null,
    private val weights: () -> TransportWeights = { TransportWeights() },
    private val selector: TransportSelector = TransportSelector(weights),
    private val networkGate: NetworkGate? = null
) {
    private val log = LoggerFactory.getLogger(AppReplication::class.java)
    private val mutex = Mutex()
    private val convergence = StreamConvergence(store)
    private val lastPlans = ConcurrentHashMap<String, TransportPlan>()

    /** Most recent decision, for the app's sync screen. */
    @Volatile
    var lastPlan: TransportPlan? = null
        private set

    /** True when at least one peer answered during the last converge pass. */
    @Volatile
    var reachedInLastRound: Boolean = false
        private set

    /** Decision per peer, so the UI can explain why a peer is not moving. */
    fun planFor(deviceId: String): TransportPlan? = lastPlans[deviceId]

    fun plans(): Map<String, TransportPlan> = lastPlans.toMap()

    /** One full exchange with every reachable peer; returns streams changed. */
    suspend fun converge(): Int = mutex.withLock {
        var changed = 0
        var reached = false
        var blockedReason: String? = null
        var blockedDetail: String = ""
        var hadBlockedPeer = false
        var hadLocalPeer = false
        var interrupted = false
        var partialFailure = false
        for (peer in peers.peers()) {
            // Policy is evaluated per peer and again before any internet
            // transfer. A local LAN/AP lane never spends mobile data, so it
            // stays allowed even when the phone's default route is cellular.
            val decision = networkGate?.check()
            val allowed = decision?.allowed ?: true
            val available = transports.filter { transport ->
                transport.available(peer) && (allowed || !transport.usesInternet)
            }
            if (!allowed) {
                blockedReason = decision?.reason ?: "network_blocked"
                blockedDetail = decision?.detail.orEmpty()
                if (available.isEmpty()) {
                    hadBlockedPeer = true
                    continue
                }
                hadLocalPeer = true
            }
            val candidates = available.map { transport ->
                val method = methodFor(transport, peer)
                TransportCandidate(
                    method = method,
                    facts = factsFor(method, peer)
                )
            }
            val plan = selector.plan(peer.deviceId, candidates)
            lastPlan = plan
            lastPlans[peer.deviceId] = plan
            val chosenMethod = plan.selected?.let(TransportMethod::fromId) ?: continue
            val transport = available.firstOrNull { methodFor(it, peer) == chosenMethod } ?: continue

            // `null` means the lane could not reach the peer; that is a lane
            // failure, not an empty replica. Reporting it as success would keep
            // the highest-scoring lane selected forever and the fallback
            // (LAN → AP → remote) would never happen.
            val remoteList = runCatching { transport.list(peer) }.getOrNull()
            if (remoteList == null) {
                selector.reportFailure(peer.deviceId, chosenMethod)
                log.debug("app replication: {} unreachable on {}", peer.deviceName, chosenMethod.id)
                continue
            }
            reached = true

            changed += runCatching {
                val result = convergence.convergeDetailed(
                    remoteList = remoteList,
                    pull = { appId, atenaId ->
                        if (transport.usesInternet && networkGate?.allowed() == false) {
                            interrupted = true
                            null
                        } else {
                            transport.pull(peer, appId, atenaId)
                        }
                    },
                    push = { snapshot ->
                        if (transport.usesInternet && networkGate?.allowed() == false) {
                            interrupted = true
                            false
                        } else {
                            transport.push(peer, snapshot)
                        }
                    },
                    onActivity = { moved ->
                        activity?.invoke(
                            AppReplicationEvent(
                                peer = peer,
                                transportId = transport.id,
                                appId = moved.appId,
                                atenaId = moved.atenaId,
                                pushed = moved.pushed
                            )
                        )
                    }
                )
                if (!result.complete) partialFailure = true
                if (result.complete) {
                    selector.reportSuccess(peer.deviceId, chosenMethod)
                } else {
                    selector.reportFailure(peer.deviceId, chosenMethod)
                }
                result.changed
            }.onFailure {
                partialFailure = true
                selector.reportFailure(peer.deviceId, chosenMethod)
                log.debug("app replication with {} failed: {}", peer.deviceName, it.message)
            }.getOrDefault(0)
        }
        // A transfer interrupted by a network-policy change (e.g. Wi-Fi → mobile
        // mid-round) or a partial pass must not count as a reached destination:
        // the durable outbox stays pending until a later round really delivers it.
        reachedInLastRound = reached && !interrupted && !partialFailure
        if (changed > 0) log.debug("app replication converged {} streams", changed)
        if (hadBlockedPeer && !hadLocalPeer) {
            throw NetworkBlockedException(
                blockedReason ?: "network_blocked",
                blockedDetail.ifEmpty { blockedReason ?: "network blocked" }
            )
        }
        changed
    }

    /**
     * The lane a transport represents for this peer.
     *
     * The app's transport id is authoritative when it names a lane; otherwise
     * the peer address tells whether the hop is on a private AP subnet.
     */
    private fun methodFor(transport: AppTransport, peer: DiscoveredPeer): TransportMethod {
        TransportMethod.fromId(transport.id)?.let { return it }
        return when {
            transport.id.equals("remote", ignoreCase = true) -> TransportMethod.P2P_REMOTE
            transport.id.equals("hub", ignoreCase = true) -> TransportMethod.HUB
            peer.host.startsWith(AP_PREFIX) -> TransportMethod.P2P_AP_PC_HOST
            else -> TransportMethod.P2P_LAN
        }
    }

    /**
     * Facts the app can observe. Rate and latency stay unmeasured on purpose:
     * the speed bonus must not be invented. Eligibility is the transport's own
     * answer, already filtered above.
     */
    private fun factsFor(method: TransportMethod, peer: DiscoveredPeer): TransportFacts =
        TransportFacts(
            eligible = true,
            usesWifi = method == TransportMethod.P2P_LAN ||
                method == TransportMethod.P2P_AP_PC_HOST ||
                method == TransportMethod.P2P_AP_PHONE_HOST ||
                method == TransportMethod.CLIENT_LAN ||
                method == TransportMethod.CLIENT_AP_PC_HOST ||
                method == TransportMethod.CLIENT_AP_PHONE_HOST,
            usesCellular = false,
            losesWifi = false,
            label = peer.deviceName
        )

    private companion object {
        /** The same subnet the daemon's AP uses; see ApManager. */
        const val AP_PREFIX = "10.42.0."
    }
}
