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

import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.slf4j.LoggerFactory
import kotlin.concurrent.thread

fun main() {
    val log = LoggerFactory.getLogger("AtenaSync")
    val config = Config.fromEnv()
    ensureDir(config.dataDir)

    val database = Database(config.databaseFile)
    database.init(config.tokenOverride, config.deviceIdOverride)

    if (!config.hubUrl.isNullOrBlank() && !config.hubToken.isNullOrBlank()) {
        database.setHub(config.hubUrl, config.hubToken)
    }

    val policy = TransportPolicy()
    policy.loadFromDatabase(database)
    if (!config.transportsCsv.isNullOrBlank()) {
        policy.loadFromCsv(config.transportsCsv)
        policy.persist(database)
    }

    val syncService = SyncService(database)
    val agendaSyncService = AgendaSyncService(database)
    val agendaTimersSyncService = AgendaTimersSyncService(database)
    val connections = ConnectionManager(policy)
    val peers = PeerRegistry()
    val events = EventBus()
    val instances = InstanceRegistry(database, events)
    val messaging = MessagingService(database, instances, events, connections, peers)
    val remote = RemoteSyncClient()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val pairing = PairingService(
        database = database,
        peers = peers,
        events = events,
        deviceName = config.deviceName,
        lanPort = config.lanPort,
        scope = scope
    )
    val remoteInstances = RemoteInstanceClient(database, instances, scope)
    peers.listener = object : PeerListener {
        override fun onPeerConnected(peer: DiscoveredPeer) {
            events.emitDevice(
                BusEventTypes.DEVICE_CONNECTED,
                DeviceDto(
                    deviceId = peer.deviceId,
                    deviceName = peer.deviceName,
                    host = peer.host,
                    port = peer.port,
                    lastSeenAt = peer.lastSeenAt,
                    local = false
                )
            )
            remoteInstances.refreshAsync(peer)
        }

        override fun onPeerDisconnected(peer: DiscoveredPeer) {
            instances.clearRemote(peer.deviceId)
            events.emitDevice(
                BusEventTypes.DEVICE_DISCONNECTED,
                DeviceDto(
                    deviceId = peer.deviceId,
                    deviceName = peer.deviceName,
                    host = peer.host,
                    port = peer.port,
                    lastSeenAt = peer.lastSeenAt,
                    local = false
                )
            )
        }
    }
    val lanPresence = LanPresence(
        database = database,
        peers = peers,
        connections = connections,
        deviceName = config.deviceName,
        lanPort = config.lanPort,
        localHost = { lanIpv4Host() }
    )
    val orchestrator = SyncOrchestrator(
        database = database,
        syncService = syncService,
        agendaSyncService = agendaSyncService,
        agendaTimersSyncService = agendaTimersSyncService,
        connections = connections,
        peers = peers,
        remote = remote,
        deviceName = config.deviceName,
        scope = scope,
        lanPresence = lanPresence
    )
    orchestrator.start()

    val mdns = if (config.disableMdns) {
        null
    } else {
        MdnsDiscovery(
            deviceId = database.deviceId(),
            deviceName = config.deviceName,
            lanPort = config.lanPort,
            peers = peers,
            connections = connections,
            onDiscovered = { peer ->
                lanPresence.remember(peer.deviceId, peer.host, peer.port, peer.deviceName)
            }
        ).also { it.start() }
    }

    val loopback = embeddedServer(Netty, port = config.loopbackPort, host = "127.0.0.1") {
        configureSyncApi(
            database = database,
            syncService = syncService,
            orchestrator = orchestrator,
            connections = connections,
            peers = peers,
            config = config,
            loopbackOnlySetup = true,
            instances = instances,
            messaging = messaging,
            events = events,
            pairing = pairing
        )
    }

    val lan = embeddedServer(Netty, port = config.lanPort, host = "0.0.0.0") {
        configureSyncApi(
            database = database,
            syncService = syncService,
            orchestrator = orchestrator,
            connections = connections,
            peers = peers,
            config = config,
            loopbackOnlySetup = false,
            instances = instances,
            messaging = messaging,
            events = events,
            pairing = pairing
        )
    }

    Runtime.getRuntime().addShutdownHook(thread(start = false) {
        log.info("shutting down")
        orchestrator.stop()
        mdns?.close()
        lanPresence.close()
        remote.close()
        scope.cancel()
        runCatching { loopback.stop(1_000, 2_000) }
        runCatching { lan.stop(1_000, 2_000) }
    })

    loopback.start(wait = false)
    lan.start(wait = false)

    log.info(
        """
        |
        |================================================================
        | ${BuildInfo.NAME} ${BuildInfo.VERSION}
        | loopback: http://127.0.0.1:${config.loopbackPort}
        | lan:      0.0.0.0:${config.lanPort}
        | data:     ${config.databaseFile}
        | device:   ${config.deviceName} (${database.deviceId()})
        | hub:      ${database.hubUrl() ?: "(none)"}
        | transports: ${policy.snapshot().filterValues { it }.keys.joinToString(",")}
        |
        | pairing token (share with peers; treat like a password):
        |   ${database.authToken()}
        |
        | status:   http://127.0.0.1:${config.loopbackPort}/
        | apps: point Sync URL at http://127.0.0.1:${config.loopbackPort}
        |       or GET /v1/setup on loopback for token + URL
        |================================================================
        """.trimMargin()
    )

    Thread.currentThread().join()
}

/** Prefer real Wi‑Fi/Ethernet IPv4; skip docker/libvirt bridges and loopback. */
internal fun lanIpv4Host(): String? =
    runCatching {
        val virtual = Regex(
            """^(docker\d*|br-.+|veth.+|virbr\d*|tun\d*|tap\d*|wg\d*|zt.+)$""",
            RegexOption.IGNORE_CASE
        )
        java.net.NetworkInterface.getNetworkInterfaces()?.toList()
            ?.asSequence()
            ?.filter { ni -> ni.isUp && !ni.isLoopback && !virtual.matches(ni.name) }
            ?.flatMap { it.inetAddresses.toList().asSequence() }
            ?.filterIsInstance<java.net.Inet4Address>()
            ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?.hostAddress
    }.getOrNull()
