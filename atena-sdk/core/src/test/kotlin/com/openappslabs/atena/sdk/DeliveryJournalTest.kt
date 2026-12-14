/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk

import com.openappslabs.atena.sdk.queue.DeliveryJournal
import com.openappslabs.atena.sdk.queue.DeliveryState
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DeliveryJournalTest {

    private fun newJournal(): DeliveryJournal {
        val dir = Files.createTempDirectory("atena-journal")
        return DeliveryJournal(dir.resolve("delivery.json"))
    }

    @Test
    fun acceptedWriteIsDurableAndIdempotent() {
        val dir = Files.createTempDirectory("atena-journal")
        val path = dir.resolve("delivery.json")
        val journal = DeliveryJournal(path)
        val first = journal.enqueue("com.openappslabs.jotter", "notes", 100L, "dev-a", now = 50L)
        val duplicate = journal.enqueue("com.openappslabs.jotter", "notes", 100L, "dev-a", now = 60L)
        assertEquals(first.id, duplicate.id)
        assertEquals(1, journal.allPending().size)
        assertEquals(DeliveryState.ACCEPTED, first.state)

        val reloaded = DeliveryJournal(path)
        assertEquals(1, reloaded.allPending().size)
        assertEquals(first.id, reloaded.allPending().single().id)
        assertEquals(DeliveryState.ACCEPTED, reloaded.get(first.id)?.state)
    }

    @Test
    fun ackIsDurableAndRequiresExplicitDestination() {
        val dir = Files.createTempDirectory("atena-journal-ack")
        val path = dir.resolve("delivery.json")
        val journal = DeliveryJournal(path)
        val record = journal.enqueue("com.openappslabs.jotter", "notes", 100L, "dev-a", now = 50L)
        val delivered = journal.markDelivered(record.id, "SERVICE", now = 200L)
        assertNotNull(delivered)
        assertEquals(DeliveryState.DELIVERED, delivered.state)
        assertEquals(setOf("SERVICE"), delivered.confirmedBy)
        assertEquals(0, journal.allPending().size)

        // A second target can be recorded on the same delivery.
        val twice = journal.markDelivered(record.id, "HUB", now = 210L)
        assertEquals(setOf("SERVICE", "HUB"), twice?.confirmedBy)
        assertEquals(2, journal.get(record.id)?.confirmedBy?.size)

        val restarted = DeliveryJournal(path)
        val persisted = restarted.get(record.id)
        assertNotNull(persisted)
        assertEquals(DeliveryState.DELIVERED, persisted.state)
        assertEquals(setOf("SERVICE", "HUB"), persisted.confirmedBy)
        assertEquals(0, restarted.allPending().size)
    }

    @Test
    fun waitingAppliesExponentialBackoffAndBecomesPendingAgain() {
        val journal = newJournal()
        val record = journal.enqueue("com.openappslabs.jotter", "notes", 100L, "dev-a", now = 1_000L)
        val waiting = journal.markWaiting(record.id, "mobile_data_disabled", now = 1_000L)
        assertNotNull(waiting)
        assertEquals(DeliveryState.WAITING, waiting.state)
        assertEquals(1, waiting.attempts)
        assertEquals("mobile_data_disabled", waiting.lastError)
        assertTrue(waiting.nextAttemptAt > 1_000L)
        assertEquals(0, journal.pending(now = 1_000L).size)
        assertEquals(1, journal.waiting().size)
        assertEquals(1, journal.pending(now = waiting.nextAttemptAt).size)

        // Re-enqueue after WAITING resets to ACCEPTED for a fresh attempt
        // while preserving attempt history.
        val retried = journal.enqueue("com.openappslabs.jotter", "notes", 100L, "dev-a", now = 2_000L)
        assertEquals(DeliveryState.ACCEPTED, retried.state)
        assertEquals(1, retried.attempts)
    }

    @Test
    fun failureKeepsAcceptedChangeUntilBackoffExpiresAndPersistsTombstone() {
        val dir = Files.createTempDirectory("atena-journal-fail")
        val path = dir.resolve("delivery.json")
        val journal = DeliveryJournal(path)
        val record = journal.enqueue("com.openappslabs.agenda", "events", 555L, "dev-a", deleted = true, now = 1_000L)
        assertTrue(record.deleted)
        val failed = journal.markFailed(record.id, "peer_unreachable", now = 1_000L)
        assertNotNull(failed)
        assertEquals(1, failed.attempts)
        assertEquals("peer_unreachable", failed.lastError)
        assertEquals(0, journal.pending(now = 1_000L).size)
        assertEquals(1, journal.allPending().size)
        assertEquals(1, journal.pending(now = failed.nextAttemptAt).size)

        val restarted = DeliveryJournal(path)
        val persisted = restarted.get(record.id)
        assertNotNull(persisted)
        assertTrue(persisted.deleted)
        assertEquals(1, persisted.attempts)
    }

    @Test
    fun confirmStreamAcknowledgesOnlyUpToVersionAndPruneKeepsRecentAcks() {
        val journal = newJournal()
        val older = journal.enqueue("com.openappslabs.jotter", "notes", 100L, "dev-a", now = 1_000L)
        val newer = journal.enqueue("com.openappslabs.jotter", "notes", 200L, "dev-a", now = 1_000L)
        val count = journal.confirmStream("com.openappslabs.jotter", "notes", upToUpdatedAt = 100L, destination = "HUB", now = 2_000L)
        assertEquals(1, count)
        assertEquals(DeliveryState.DELIVERED, journal.get(older.id)?.state)
        assertEquals(DeliveryState.ACCEPTED, journal.get(newer.id)?.state)

        // Prune removes old delivered records but leaves pending ones.
        val pruned = journal.pruneDelivered(keepSince = 3_000L)
        assertEquals(1, pruned)
        assertEquals(1, journal.allPending().size)
    }
}
