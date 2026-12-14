/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk

import com.openappslabs.atena.sdk.discovery.DiscoveredPeer
import com.openappslabs.atena.sdk.discovery.PeerSource
import com.openappslabs.atena.sdk.model.AppStreamPushRequest
import com.openappslabs.atena.sdk.model.AppStreamSummaryDto
import com.openappslabs.atena.sdk.queue.DeliveryJournal
import com.openappslabs.atena.sdk.queue.DeliveryState
import com.openappslabs.atena.sdk.queue.JournalPersistenceException
import com.openappslabs.atena.sdk.replication.AppReplication
import com.openappslabs.atena.sdk.replication.ConvergenceStatus
import com.openappslabs.atena.sdk.replication.StreamConvergence
import com.openappslabs.atena.sdk.store.AppStreams
import com.openappslabs.atena.sdk.store.FileStreamStore
import com.openappslabs.atena.sdk.store.PushOutcome
import com.openappslabs.atena.sdk.transport.AppTransport
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeliveryConsistencyTest {

    private fun journalDir(): java.nio.file.Path = createTempDirectory("atena-journal-failure")

    @Test
    fun `journal enqueue failure rolls back and never reports persistence`() {
        val tmp = journalDir()
        val blocker = tmp.resolve("blocker")
        Files.writeString(blocker, "not a directory")
        // Parent path is a regular file, so creating the journal fails even as root.
        val journal = DeliveryJournal(blocker.resolve("journal.json"))

        assertFailsWith<JournalPersistenceException> {
            journal.enqueue("com.test.app", "stream", 1_000L, "dev-a", now = 100L)
        }
        assertTrue(journal.allPending().isEmpty(), "failed enqueue must not leave a phantom pending record")
        assertTrue(journal.pending(now = 200L).isEmpty())
    }

    @Test
    fun `journal delivery confirmation failure keeps record pending`() {
        val tmp = journalDir()
        val path = tmp.resolve("journal.json")
        val journal = DeliveryJournal(path)
        val record = journal.enqueue("com.test.app", "stream", 1_000L, "dev-a", now = 100L)

        // Sabotage the atomic rename target with a non-empty directory.
        Files.delete(path)
        Files.createDirectory(path)
        Files.writeString(path.resolve("keep"), "x")

        assertFailsWith<JournalPersistenceException> {
            journal.markDelivered(record.id, "HUB", now = 200L)
        }
        val after = journal.get(record.id)
        assertEquals(DeliveryState.ACCEPTED, after?.state, "write failure must not fake DELIVERED")
        assertFalse("HUB" in after!!.confirmedBy)
        assertEquals(listOf(record.id), journal.allPending().map { it.id })

        // A failed waiting/failure transition also keeps the durable-visible state.
        assertFailsWith<JournalPersistenceException> {
            journal.markFailed(record.id, "boom", now = 300L)
        }
        assertEquals(0, journal.get(record.id)!!.attempts)
    }

    private fun store(name: String): FileStreamStore =
        FileStreamStore(Files.createTempDirectory("atena-$name"))

    @Test
    fun `stream convergence reports push and pull failures separately`() = runBlocking {
        val local = store("converge-local")
        local.push(
            "com.test.app",
            "atena_1",
            AppStreamPushRequest(
                contract = "com.test.app/data@1",
                updatedAt = 2_000L,
                originDeviceId = "local",
                data = buildJsonObject { put("v", 2) }
            )
        )
        val convergence = StreamConvergence(local)

        val pushFailure = convergence.convergeDetailed(
            remoteList = emptyList(),
            pull = { _, _ -> null },
            push = { false }
        )
        assertEquals(ConvergenceStatus.PARTIAL, pushFailure.status)
        assertTrue(pushFailure.pushFailed)
        assertFalse(pushFailure.pullFailed)
        assertEquals(1, pushFailure.pushFailures)
        assertEquals(0, pushFailure.pullFailures)
        assertFalse(pushFailure.complete)

        val remoteNewer = AppStreamSummaryDto(
            appId = "com.test.app",
            atenaId = "atena_1",
            contract = "com.test.app/data@1",
            updatedAt = 3_000L,
            originDeviceId = "remote",
            sizeBytes = 10L
        )
        val pullFailure = convergence.convergeDetailed(
            remoteList = listOf(remoteNewer),
            pull = { _, _ -> null },
            push = { false }
        )
        assertEquals(ConvergenceStatus.PARTIAL, pullFailure.status)
        assertTrue(pullFailure.pullFailed)
        assertEquals(1, pullFailure.pullFailures)
        assertFalse(pullFailure.complete)

        val success = convergence.convergeDetailed(
            remoteList = emptyList(),
            pull = { _, _ -> null },
            push = { true }
        )
        assertEquals(ConvergenceStatus.COMPLETE, success.status)
        assertTrue(success.complete)
        assertEquals(1, success.changed)

        val unavailable = convergence.convergeDetailed(
            remoteList = null,
            pull = { _, _ -> null },
            push = { false }
        )
        assertEquals(ConvergenceStatus.FAILED, unavailable.status)
        assertFalse(unavailable.remoteReachable)
        assertFalse(unavailable.complete)
    }

    @Test
    fun `partial replication round is not marked as fully reached`() = runBlocking {
        val local = store("partial-local")
        local.push(
            "com.test.app",
            "atena_1",
            AppStreamPushRequest(
                contract = "com.test.app/data@1",
                updatedAt = 2_000L,
                originDeviceId = "local",
                data = buildJsonObject { put("v", 1) }
            )
        )
        val failingPush = object : AppTransport {
            override val id: String = "lan"
            override val usesInternet: Boolean = false
            override fun available(peer: DiscoveredPeer): Boolean = true
            override suspend fun list(peer: DiscoveredPeer): List<AppStreamSummaryDto> = emptyList()
            override suspend fun pull(peer: DiscoveredPeer, appId: String, atenaId: String) = null
            override suspend fun push(peer: DiscoveredPeer, snapshot: com.openappslabs.atena.sdk.model.AppStreamDto): Boolean = false
        }
        val replication = AppReplication(
            peers = PeerSource { listOf(DiscoveredPeer("peer-1", "peer", "192.168.0.10", 18766)) },
            store = local,
            transports = listOf(failingPush)
        )
        assertEquals(0, replication.converge())
        assertFalse(
            replication.reachedInLastRound,
            "a partial pass with push failure must not confirm the outbox"
        )
    }
}
