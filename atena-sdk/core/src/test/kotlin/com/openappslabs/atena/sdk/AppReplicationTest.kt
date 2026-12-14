/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk

import com.openappslabs.atena.sdk.client.AppStreamClient
import com.openappslabs.atena.sdk.discovery.DiscoveredPeer
import com.openappslabs.atena.sdk.discovery.PeerSource
import com.openappslabs.atena.sdk.model.AppStreamDto
import com.openappslabs.atena.sdk.model.AppStreamPushRequest
import com.openappslabs.atena.sdk.model.AppStreamSummaryDto
import com.openappslabs.atena.sdk.network.NetworkGate
import com.openappslabs.atena.sdk.peer.PeerServer
import com.openappslabs.atena.sdk.replication.AppReplication
import com.openappslabs.atena.sdk.selection.NetworkFacts
import com.openappslabs.atena.sdk.selection.NetworkFactsProvider
import com.openappslabs.atena.sdk.store.AppStreams
import com.openappslabs.atena.sdk.store.FileBlobStore
import com.openappslabs.atena.sdk.store.FileStreamStore
import com.openappslabs.atena.sdk.store.PushOutcome
import com.openappslabs.atena.sdk.transport.AppTransport
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppReplicationTest {

    private val appId = "com.openappslabs.jotter"
    private val atenaId = "notes"
    private val contract = "application/json@1"

    private fun store(prefix: String): FileStreamStore =
        FileStreamStore(Files.createTempDirectory(prefix))

    private fun localStoreWithSnapshot(label: String): FileStreamStore {
        val store = store("replication-local")
        val pushed = store.push(
            appId,
            atenaId,
            AppStreamPushRequest(
                contract = contract,
                updatedAt = 100L,
                originDeviceId = "dev-a",
                data = buildJsonObject { put("text", label) }
            )
        )
        assertTrue(pushed is PushOutcome.Applied)
        return store
    }

    private class MemoryTransport(
        override val id: String,
        private val remote: AppStreams,
        override val usesInternet: Boolean = false,
        private val onList: (() -> Unit)? = null,
        private val acceptsPeer: (DiscoveredPeer) -> Boolean = { true }
    ) : AppTransport {
        override fun available(peer: DiscoveredPeer): Boolean = acceptsPeer(peer)

        override suspend fun list(peer: DiscoveredPeer): List<AppStreamSummaryDto> {
            onList?.invoke()
            return remote.list(500)
        }

        override suspend fun pull(peer: DiscoveredPeer, appId: String, atenaId: String): AppStreamDto? =
            remote.read(appId, atenaId)

        override suspend fun push(peer: DiscoveredPeer, snapshot: AppStreamDto): Boolean {
            return remote.applyRemote(snapshot)
        }
    }

    private fun peer(host: String, port: Int) =
        DiscoveredPeer(deviceId = "peer:$host:$port", deviceName = host, host = host, port = port)

    @Test
    fun simultaneousPeersConvergeInOneRoundAndSecondRoundIsNoop() = runBlocking {
        val local = localStoreWithSnapshot("shared")
        val remoteA = store("replication-a")
        val remoteB = store("replication-b")
        val transportA = MemoryTransport("lan", remoteA) { it.host == "192.168.0.10" }
        val transportB = MemoryTransport("ap", remoteB) { it.host == "10.42.0.2" }
        val peers = listOf(peer("192.168.0.10", 18766), peer("10.42.0.2", 18766))

        val replication = AppReplication(
            peers = PeerSource { peers },
            store = local,
            transports = listOf(transportA, transportB)
        )
        val first = replication.converge()
        // One stream replicated to each of the two peers in the same round.
        assertEquals(2, first)
        assertTrue(replication.reachedInLastRound)
        assertNotNull(remoteA.read(appId, atenaId))
        assertNotNull(remoteB.read(appId, atenaId))

        val second = replication.converge()
        assertEquals(0, second, "converged replicas must be a no-op")
        assertTrue(replication.reachedInLastRound)
    }

    @Test
    fun wifiDropDuringTransferSuspendsRemotePull() = runBlocking {
        val local = localStoreWithSnapshot("local-old")
        // Remote holds a newer winner, so convergence would pull it.
        val remote = store("replication-remote")
        remote.push(
            appId,
            atenaId,
            AppStreamPushRequest(
                contract = contract,
                updatedAt = 200L,
                originDeviceId = "dev-b",
                data = buildJsonObject { put("text", "remote-new") }
            )
        )

        // Facts change while the list request is in flight (Wi-Fi dropped to
        // cellular without permission).
        var facts = NetworkFacts(interfaceName = "wlan0", wifi = true)
        val gate = NetworkGate(facts = NetworkFactsProvider { facts })
        val transport = MemoryTransport(
            id = "remote",
            remote = remote,
            usesInternet = true,
            onList = { facts = NetworkFacts(interfaceName = "rmnet0", cellular = true, metered = true) }
        )
        val replication = AppReplication(
            peers = PeerSource { listOf(peer("203.0.113.10", 443)) },
            store = local,
            transports = listOf(transport),
            networkGate = gate
        )
        val changed = replication.converge()
        assertEquals(0, changed)
        assertFalse(
            replication.reachedInLastRound,
            "an interrupted round must not count as a reached destination"
        )
        assertFalse(gate.allowed())
        assertTrue(
            local.read(appId, atenaId)?.data.toString().contains("local-old"),
            "blocked pull must not apply"
        )
    }

    @Test
    fun localLanAndApP2pLanesAreAllowedWhileCellularIsBlocked() = runBlocking {
        val local = localStoreWithSnapshot("shared")
        val remoteLan = store("replication-lan-cellular")
        val remoteAp = store("replication-ap-cellular")
        val lan = MemoryTransport("p2p_lan", remoteLan) { it.host == "192.168.0.10" }
        val ap = MemoryTransport("lan", remoteAp) { it.host == "10.42.0.7" }
        val cellular = NetworkFacts(interfaceName = "rmnet0", cellular = true, metered = true)
        val gate = NetworkGate(facts = NetworkFactsProvider { cellular })
        val peers = listOf(peer("192.168.0.10", 18766), peer("10.42.0.7", 18766))

        val replication = AppReplication(
            peers = PeerSource { peers },
            store = local,
            transports = listOf(lan, ap),
            networkGate = gate
        )

        val changed = replication.converge()
        assertEquals(2, changed)
        assertTrue(replication.reachedInLastRound)
        assertFalse(gate.allowed(), "internet route stays blocked by the cellular policy")
        assertNotNull(remoteLan.read(appId, atenaId))
        assertNotNull(remoteAp.read(appId, atenaId))
        Unit
    }

    @Test
    fun unauthorizedPeerRequestsAreRejected() = runBlocking {
        val dir = Files.createTempDirectory("peer-auth")
        val server = PeerServer(
            port = 0,
            store = FileStreamStore(dir.resolve("store")),
            blobs = FileBlobStore(dir.resolve("blobs")),
            tokenValidator = { it == "good-token" },
            deviceId = "dev-peer",
            deviceName = "peer",
            host = "127.0.0.1"
        )
        server.start()
        val client = AppStreamClient()
        try {
            val base = "http://127.0.0.1:${server.actualPort}"
            val peer = peer("127.0.0.1", server.actualPort)
            val local = localStoreWithSnapshot("secret")
            val snapshot = local.read(appId, atenaId)!!
            assertNull(client.list(base, "wrong-token"))
            assertFalse(client.push(base, "wrong-token", snapshot))
            assertNull(client.pull(base, "wrong-token", appId, atenaId))

            // With the right token the same contract works.
            assertNotNull(client.list(base, "good-token"))
            assertTrue(client.push(base, "good-token", snapshot))
        } finally {
            client.close()
            server.close()
        }
    }
}
