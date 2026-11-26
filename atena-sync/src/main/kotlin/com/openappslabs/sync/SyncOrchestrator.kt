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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory

/**
 * Applies local app sync to the relay replica, then converges with the best
 * remote link (LAN → hub Wi‑Fi → hub cellular), respecting transport toggles.
 */
class SyncOrchestrator(
    private val database: Database,
    private val syncService: SyncService,
    private val agendaSyncService: AgendaSyncService,
    private val agendaTimersSyncService: AgendaTimersSyncService,
    private val connections: ConnectionManager,
    private val peers: PeerRegistry,
    private val remote: RemoteSyncClient,
    private val deviceName: String,
    private val scope: CoroutineScope,
    private val activity: SyncActivity = SyncActivity(),
    private val networkKind: () -> NetworkKind = { NetworkDetector.current() },
    private val lanPresence: LanPresence? = null
) {
    fun activity(): SyncActivity = activity
    private val log = LoggerFactory.getLogger(SyncOrchestrator::class.java)
    private val mutex = Mutex()
    private var loopJob: Job? = null

    fun start() {
        refreshHubLink()
        loopJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { lanPresence?.refresh() }
                    .onFailure { log.debug("lan presence refresh failed: {}", it.message) }
                runCatching { converge() }
                    .onFailure { log.debug("periodic converge failed: {}", it.message) }
                peers.prune(olderThanMs = 180_000L).forEach { peerId ->
                    connections.remove(ConnectionManager.lanId(peerId))
                }
                delay(LAN_PERIOD_MS)
            }
        }
    }

    fun stop() {
        loopJob?.cancel()
        loopJob = null
    }

    fun refreshHubLink() {
        connections.remove(ConnectionManager.HUB_WIFI_ID)
        connections.remove(ConnectionManager.HUB_CELLULAR_ID)
        val url = database.hubUrl()
        val token = database.hubToken()
        if (url.isNullOrBlank() || token.isNullOrBlank()) return

        val network = networkKind()
        connections.upsert(
            LinkCandidate(
                id = ConnectionManager.HUB_WIFI_ID,
                kind = LinkKind.HUB_WIFI,
                available = network != NetworkKind.CELLULAR,
                label = url,
                batteryImpact = 15
            )
        )
        connections.upsert(
            LinkCandidate(
                id = ConnectionManager.HUB_CELLULAR_ID,
                kind = LinkKind.HUB_CELLULAR,
                available = network == NetworkKind.CELLULAR,
                label = url,
                batteryImpact = 40
            )
        )
    }

    suspend fun handleLocalSync(request: SyncRequest, fromPeer: Boolean = false): SyncResponse =
        mutex.withLock {
            if (fromPeer) {
                val response = syncService.sync(request)
                activity.recordApp(
                    SyncStreams.JOTTER,
                    request.deviceId,
                    request.deviceName.ifBlank { "peer" },
                    request.notes.size + request.deletions.size,
                    response.notes.size + response.deletions.size
                )
                return@withLock response
            }
            syncService.sync(request)
            runCatching { convergeLocked() }
                .onFailure { log.warn("converge after local sync: {}", it.message) }
            val response = syncService.sync(
                SyncRequest(
                    cursor = request.cursor,
                    deviceId = request.deviceId,
                    deviceName = request.deviceName
                )
            )
            activity.recordApp(
                SyncStreams.JOTTER,
                request.deviceId,
                request.deviceName,
                request.notes.size + request.deletions.size,
                response.notes.size + response.deletions.size
            )
            response
        }

    suspend fun handleAgendaSync(request: AgendaSyncRequest, fromPeer: Boolean = false): AgendaSyncResponse =
        mutex.withLock {
            if (fromPeer) {
                val response = agendaSyncService.sync(request)
                activity.recordApp(
                    SyncStreams.AGENDA,
                    request.deviceId,
                    request.deviceName.ifBlank { "peer" },
                    request.events.size + request.deletions.size,
                    response.events.size + response.deletions.size
                )
                return@withLock response
            }
            agendaSyncService.sync(request)
            runCatching { convergeLocked() }
                .onFailure { log.warn("converge after agenda sync: {}", it.message) }
            val response = agendaSyncService.sync(
                AgendaSyncRequest(
                    cursor = request.cursor,
                    deviceId = request.deviceId,
                    deviceName = request.deviceName
                )
            )
            activity.recordApp(
                SyncStreams.AGENDA,
                request.deviceId,
                request.deviceName,
                request.events.size + request.deletions.size,
                response.events.size + response.deletions.size
            )
            response
        }

    suspend fun handleAgendaTimersSync(
        request: AgendaTimerSyncRequest,
        fromPeer: Boolean = false
    ): AgendaTimerSyncResponse = mutex.withLock {
        if (fromPeer) {
            val response = agendaTimersSyncService.sync(request)
            activity.recordApp(
                SyncStreams.AGENDA_TIMERS,
                request.deviceId,
                request.deviceName.ifBlank { "peer" },
                request.timers.size + request.deletions.size,
                response.timers.size + response.deletions.size
            )
            return@withLock response
        }
        agendaTimersSyncService.sync(request)
        runCatching { convergeLocked() }
            .onFailure { log.warn("converge after agenda-timers sync: {}", it.message) }
        val response = agendaTimersSyncService.sync(
            AgendaTimerSyncRequest(
                cursor = request.cursor,
                deviceId = request.deviceId,
                deviceName = request.deviceName
            )
        )
        activity.recordApp(
            SyncStreams.AGENDA_TIMERS,
            request.deviceId,
            request.deviceName,
            request.timers.size + request.deletions.size,
            response.timers.size + response.deletions.size
        )
        response
    }

    suspend fun converge() = mutex.withLock { convergeLocked() }

    private suspend fun convergeLocked() {
        refreshHubLink()
        var attempts = 0
        for (link in connections.ranked(SyncOperation.JOTTER_TEXT)) {
            if (attempts++ >= MAX_ATTEMPTS_PER_TICK) break
            val ok = when (link.kind) {
                LinkKind.LAN -> syncAllStreamsWithLan(link)
                LinkKind.HUB_WIFI, LinkKind.HUB_CELLULAR -> syncAllStreamsWithHub(link)
                LinkKind.WIFI_DIRECT, LinkKind.BLUETOOTH -> false
            }
            if (ok) return
        }
    }

    private suspend fun syncAllStreamsWithLan(link: LinkCandidate): Boolean {
        val peerId = link.peerDeviceId
        if (peerId == null) {
            connections.recordFailure(link.id)
            return false
        }
        val peer = peers.get(peerId)
        if (peer == null) {
            connections.recordFailure(link.id)
            return false
        }
        // Probe first so a firewalled direction fails fast and hub can take over.
        val token = database.authToken()
        val reachable = lanPresence?.ping(peer.baseUrl(), token) ?: runCatching {
            remote.ping(peer.baseUrl(), token)
        }.getOrDefault(false)
        if (!reachable) {
            connections.recordFailure(link.id)
            log.debug("LAN probe failed for {} at {}", peer.deviceName, peer.baseUrl())
            return false
        }
        return try {
            syncJotterLan(link, peer)
            syncAgendaLan(link, peer)
            runCatching { syncAgendaTimersLan(link, peer) }
                .onFailure { log.debug("LAN agenda-timers skipped: {}", it.message) }
            lanPresence?.remember(peer.deviceId, peer.host, peer.port, peer.deviceName)
            activity.recordRemote(SyncStreams.JOTTER, "lan", peer.deviceName, ok = true)
            activity.recordRemote(SyncStreams.AGENDA, "lan", peer.deviceName, ok = true)
            activity.recordRemote(SyncStreams.AGENDA_TIMERS, "lan", peer.deviceName, ok = true)
            true
        } catch (error: Exception) {
            connections.recordFailure(link.id)
            activity.recordRemote(SyncStreams.JOTTER, "lan", peer.deviceName, ok = false)
            log.warn("LAN sync with {} failed: {}", peer.deviceName, error.message)
            false
        }
    }

    private suspend fun syncJotterLan(link: LinkCandidate, peer: DiscoveredPeer) {
        val peerId = peer.deviceId
        val pullCursor = database.peerPullCursor(peerId, SyncStreams.JOTTER)
        val pushCursor = database.peerPushCursor(peerId, SyncStreams.JOTTER)
        val pushUpTo = syncService.currentSeq()
        val changes = syncService.changesSince(pushCursor)
        val outgoing = SyncRequest(
            cursor = pullCursor,
            deviceId = database.deviceId(),
            deviceName = deviceName,
            notes = changes.notes,
            deletions = changes.deletions,
            categories = changes.categories
        )
        val (response, latencyMs) = remote.sync(
            baseUrl = peer.baseUrl(),
            token = database.authToken(),
            request = outgoing,
            timeoutMs = RemoteSyncClient.TIMEOUT_LAN_MS
        )
        database.setPeerCursors(peerId, pullCursor = response.cursor, pushCursor = pushUpTo, stream = SyncStreams.JOTTER)
        applyJotterPull(response)
        peers.touchLatency(peerId, latencyMs)
        connections.recordSuccess(link.id, latencyMs)
    }

    private suspend fun syncAgendaLan(link: LinkCandidate, peer: DiscoveredPeer) {
        val peerId = peer.deviceId
        val pullCursor = database.peerPullCursor(peerId, SyncStreams.AGENDA)
        val pushCursor = database.peerPushCursor(peerId, SyncStreams.AGENDA)
        val pushUpTo = agendaSyncService.currentSeq()
        val changes = agendaSyncService.changesSince(pushCursor)
        val outgoing = AgendaSyncRequest(
            cursor = pullCursor,
            deviceId = database.deviceId(),
            deviceName = deviceName,
            events = changes.events,
            deletions = changes.deletions
        )
        val (response, latencyMs) = remote.syncAgenda(
            baseUrl = peer.baseUrl(),
            token = database.authToken(),
            request = outgoing,
            timeoutMs = RemoteSyncClient.TIMEOUT_LAN_MS
        )
        database.setPeerCursors(peerId, pullCursor = response.cursor, pushCursor = pushUpTo, stream = SyncStreams.AGENDA)
        applyAgendaPull(response)
        connections.recordSuccess(link.id, latencyMs)
    }

    private suspend fun syncAgendaTimersLan(link: LinkCandidate, peer: DiscoveredPeer) {
        val peerId = peer.deviceId
        val pullCursor = database.peerPullCursor(peerId, SyncStreams.AGENDA_TIMERS)
        val pushCursor = database.peerPushCursor(peerId, SyncStreams.AGENDA_TIMERS)
        val pushUpTo = agendaTimersSyncService.currentSeq()
        val changes = agendaTimersSyncService.changesSince(pushCursor)
        val outgoing = AgendaTimerSyncRequest(
            cursor = pullCursor,
            deviceId = database.deviceId(),
            deviceName = deviceName,
            timers = changes.timers,
            deletions = changes.deletions
        )
        val (response, latencyMs) = remote.syncAgendaTimers(
            baseUrl = peer.baseUrl(),
            token = database.authToken(),
            request = outgoing,
            timeoutMs = RemoteSyncClient.TIMEOUT_LAN_MS
        )
        database.setPeerCursors(
            peerId,
            pullCursor = response.cursor,
            pushCursor = pushUpTo,
            stream = SyncStreams.AGENDA_TIMERS
        )
        applyAgendaTimersPull(response)
        connections.recordSuccess(link.id, latencyMs)
    }

    private suspend fun syncAllStreamsWithHub(link: LinkCandidate): Boolean {
        val url = database.hubUrl()
        val token = database.hubToken()
        if (url.isNullOrBlank() || token.isNullOrBlank()) {
            connections.recordFailure(link.id)
            return false
        }
        return try {
            syncJotterHub(link, url, token)
            syncAgendaHub(link, url, token)
            // Older hubs may not expose agenda-timers yet — don't fail the whole hop.
            runCatching { syncAgendaTimersHub(link, url, token) }
                .onFailure { log.debug("hub agenda-timers skipped: {}", it.message) }
            val via = link.kind.name.lowercase()
            activity.recordRemote(SyncStreams.JOTTER, via, url, ok = true)
            activity.recordRemote(SyncStreams.AGENDA, via, url, ok = true)
            activity.recordRemote(SyncStreams.AGENDA_TIMERS, via, url, ok = true)
            true
        } catch (error: Exception) {
            connections.recordFailure(link.id)
            activity.recordRemote(SyncStreams.JOTTER, link.kind.name.lowercase(), url, ok = false)
            log.warn("hub sync failed: {}", error.message)
            false
        }
    }

    private suspend fun syncJotterHub(link: LinkCandidate, url: String, token: String) {
        val pullCursor = database.hubPullCursor(SyncStreams.JOTTER)
        val pushCursor = database.hubPushCursor(SyncStreams.JOTTER)
        val pushUpTo = syncService.currentSeq()
        val changes = syncService.changesSince(pushCursor)
        val outgoing = SyncRequest(
            cursor = pullCursor,
            deviceId = database.deviceId(),
            deviceName = deviceName,
            notes = changes.notes,
            deletions = changes.deletions,
            categories = changes.categories
        )
        val (response, latencyMs) = remote.sync(url, token, outgoing, timeoutMs = RemoteSyncClient.TIMEOUT_HUB_MS)
        database.setHubPullCursor(SyncStreams.JOTTER, response.cursor)
        database.setHubPushCursor(SyncStreams.JOTTER, pushUpTo)
        applyJotterPull(response)
        connections.recordSuccess(link.id, latencyMs)
    }

    private suspend fun syncAgendaHub(link: LinkCandidate, url: String, token: String) {
        val pullCursor = database.hubPullCursor(SyncStreams.AGENDA)
        val pushCursor = database.hubPushCursor(SyncStreams.AGENDA)
        val pushUpTo = agendaSyncService.currentSeq()
        val changes = agendaSyncService.changesSince(pushCursor)
        val outgoing = AgendaSyncRequest(
            cursor = pullCursor,
            deviceId = database.deviceId(),
            deviceName = deviceName,
            events = changes.events,
            deletions = changes.deletions
        )
        val (response, latencyMs) = remote.syncAgenda(
            url, token, outgoing, timeoutMs = RemoteSyncClient.TIMEOUT_HUB_MS
        )
        database.setHubPullCursor(SyncStreams.AGENDA, response.cursor)
        database.setHubPushCursor(SyncStreams.AGENDA, pushUpTo)
        applyAgendaPull(response)
        connections.recordSuccess(link.id, latencyMs)
    }

    private suspend fun syncAgendaTimersHub(link: LinkCandidate, url: String, token: String) {
        val pullCursor = database.hubPullCursor(SyncStreams.AGENDA_TIMERS)
        val pushCursor = database.hubPushCursor(SyncStreams.AGENDA_TIMERS)
        val pushUpTo = agendaTimersSyncService.currentSeq()
        val changes = agendaTimersSyncService.changesSince(pushCursor)
        val outgoing = AgendaTimerSyncRequest(
            cursor = pullCursor,
            deviceId = database.deviceId(),
            deviceName = deviceName,
            timers = changes.timers,
            deletions = changes.deletions
        )
        val (response, latencyMs) = remote.syncAgendaTimers(
            url, token, outgoing, timeoutMs = RemoteSyncClient.TIMEOUT_HUB_MS
        )
        database.setHubPullCursor(SyncStreams.AGENDA_TIMERS, response.cursor)
        database.setHubPushCursor(SyncStreams.AGENDA_TIMERS, pushUpTo)
        applyAgendaTimersPull(response)
        connections.recordSuccess(link.id, latencyMs)
    }

    private fun applyJotterPull(response: SyncResponse) {
        if (response.notes.isEmpty() && response.deletions.isEmpty() && response.categories.isEmpty()) {
            return
        }
        syncService.sync(
            SyncRequest(
                cursor = syncService.currentSeq(),
                deviceId = database.deviceId(),
                deviceName = deviceName,
                notes = response.notes,
                deletions = response.deletions,
                categories = response.categories
            )
        )
    }

    private fun applyAgendaPull(response: AgendaSyncResponse) {
        if (response.events.isEmpty() && response.deletions.isEmpty()) return
        agendaSyncService.sync(
            AgendaSyncRequest(
                cursor = agendaSyncService.currentSeq(),
                deviceId = database.deviceId(),
                deviceName = deviceName,
                events = response.events,
                deletions = response.deletions
            )
        )
    }

    private fun applyAgendaTimersPull(response: AgendaTimerSyncResponse) {
        if (response.timers.isEmpty() && response.deletions.isEmpty()) return
        agendaTimersSyncService.sync(
            AgendaTimerSyncRequest(
                cursor = agendaTimersSyncService.currentSeq(),
                deviceId = database.deviceId(),
                deviceName = deviceName,
                timers = response.timers,
                deletions = response.deletions
            )
        )
    }

    companion object {
        const val LAN_PERIOD_MS = 10_000L
        const val MAX_ATTEMPTS_PER_TICK = 3
    }
}
