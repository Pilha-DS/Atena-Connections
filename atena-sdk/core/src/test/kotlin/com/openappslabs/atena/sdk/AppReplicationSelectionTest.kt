package com.openappslabs.atena.sdk

import com.openappslabs.atena.sdk.discovery.DiscoveredPeer
import com.openappslabs.atena.sdk.discovery.PeerSource
import com.openappslabs.atena.sdk.model.AppStreamDto
import com.openappslabs.atena.sdk.model.AppStreamSummaryDto
import com.openappslabs.atena.sdk.replication.AppReplication
import com.openappslabs.atena.sdk.store.FileStreamStore
import com.openappslabs.atena.sdk.transport.AppTransport
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The apps' embedded replication must use the same lane table as the daemon,
 * not "the first transport that says it is available".
 */
class AppReplicationSelectionTest {

    private class FakeTransport(override val id: String) : AppTransport {
        var calls = 0
            private set

        override fun available(peer: DiscoveredPeer): Boolean = true

        override suspend fun list(peer: DiscoveredPeer): List<AppStreamSummaryDto> {
            calls++
            return emptyList()
        }

        override suspend fun pull(peer: DiscoveredPeer, appId: String, atenaId: String): AppStreamDto? = null

        override suspend fun push(peer: DiscoveredPeer, snapshot: AppStreamDto): Boolean = false
    }

    private fun store() = FileStreamStore(
        Files.createTempDirectory("atena-app-replication"),
        deviceId = { "device-local" }
    )

    private fun peer(host: String = "192.168.0.9") =
        DiscoveredPeer(deviceId = "peer-1", deviceName = "Peer", host = host, port = 18767)

    @Test
    fun `the higher scored lane is the one used`() = runBlocking {
        val slow = FakeTransport("bluetooth")
        val fast = FakeTransport("p2p_lan")
        val replication = AppReplication(
            peers = PeerSource { listOf(peer()) },
            store = store(),
            transports = listOf(slow, fast)
        )

        replication.converge()

        assertEquals("p2p_lan", replication.lastPlan?.selected)
        assertEquals(1, fast.calls)
        assertEquals(0, slow.calls)
    }

    @Test
    fun `a peer on the AP subnet is ranked as the AP lane`() = runBlocking {
        val lan = FakeTransport("lan")
        val replication = AppReplication(
            peers = PeerSource { listOf(peer(host = "10.42.0.7")) },
            store = store(),
            transports = listOf(lan)
        )

        replication.converge()

        assertEquals("p2p_ap_pc_host", replication.lastPlan?.selected)
        assertEquals(1, lan.calls)
    }

    @Test
    fun `an unreachable lane fails over to the next one`() = runBlocking {
        // A lane that cannot reach the peer answers `null`; that must count as
        // a lane failure. If it were reported as success, the highest-scoring
        // lane would stay selected forever and the fallback would never run.
        val dead = object : AppTransport {
            override val id = "p2p_lan"
            var calls = 0
                private set

            override fun available(peer: DiscoveredPeer): Boolean = true

            override suspend fun list(peer: DiscoveredPeer): List<AppStreamSummaryDto>? {
                calls++
                return null
            }

            override suspend fun pull(peer: DiscoveredPeer, appId: String, atenaId: String): AppStreamDto? = null
            override suspend fun push(peer: DiscoveredPeer, snapshot: AppStreamDto): Boolean = false
        }
        val alive = FakeTransport("p2p_remote")
        val replication = AppReplication(
            peers = PeerSource { listOf(peer()) },
            store = store(),
            transports = listOf(dead, alive)
        )

        replication.converge()
        assertEquals("p2p_lan", replication.lastPlan?.selected)
        assertEquals(0, alive.calls)

        // The dead lane is now resting; the next round must use the other one.
        replication.converge()
        assertEquals("p2p_remote", replication.lastPlan?.selected)
        assertEquals(1, alive.calls)
    }

    @Test
    fun `a blocked peer leaves a reason instead of a silent skip`() = runBlocking {
        val unavailable = object : AppTransport {
            override val id = "p2p_lan"
            override fun available(peer: DiscoveredPeer): Boolean = false
            override suspend fun list(peer: DiscoveredPeer): List<AppStreamSummaryDto>? = null
            override suspend fun pull(peer: DiscoveredPeer, appId: String, atenaId: String): AppStreamDto? = null
            override suspend fun push(peer: DiscoveredPeer, snapshot: AppStreamDto): Boolean = false
        }
        val replication = AppReplication(
            peers = PeerSource { listOf(peer()) },
            store = store(),
            transports = listOf(unavailable)
        )

        replication.converge()

        assertEquals(null, replication.lastPlan?.selected)
        assertEquals(0, replication.lastPlan?.candidates?.size ?: 0)
    }
}
