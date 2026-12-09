package com.openappslabs.atena.sdk

import com.openappslabs.atena.sdk.model.AppStreamPushRequest
import com.openappslabs.atena.sdk.store.FileStreamStore
import com.openappslabs.atena.sdk.store.PushOutcome
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileStreamStoreTest {

    private fun store(): FileStreamStore =
        FileStreamStore(Files.createTempDirectory("atena-store"), deviceId = { "device-local" })

    private fun snapshot(value: Int) = buildJsonObject { put("value", value) }

    @Test
    fun `push increments the revision and changes the etag`() {
        val store = store()
        assertNull(store.etag("com.test.app", "atena_1"))

        val first = store.push(
            "com.test.app", "atena_1",
            AppStreamPushRequest(contract = "com.test.app/data@1", updatedAt = 1_000, data = snapshot(1))
        )
        assertIs<PushOutcome.Applied>(first)
        val etag1 = store.etag("com.test.app", "atena_1")
        assertNotNull(etag1)
        assertEquals(1L, store.read("com.test.app", "atena_1")!!.revision)

        val second = store.push(
            "com.test.app", "atena_1",
            AppStreamPushRequest(contract = "com.test.app/data@1", updatedAt = 2_000, data = snapshot(2))
        )
        assertIs<PushOutcome.Applied>(second)
        assertEquals(2L, store.read("com.test.app", "atena_1")!!.revision)
        assertTrue(etag1 != store.etag("com.test.app", "atena_1"))
    }

    @Test
    fun `an older clock is ignored`() {
        val store = store()
        store.push(
            "com.test.app", "atena_1",
            AppStreamPushRequest("com.test.app/data@1", updatedAt = 5_000, data = snapshot(2))
        )
        val outcome = store.push(
            "com.test.app", "atena_1",
            AppStreamPushRequest("com.test.app/data@1", updatedAt = 4_000, data = snapshot(1))
        )
        assertIs<PushOutcome.Ignored>(outcome)
        assertEquals(5_000L, store.read("com.test.app", "atena_1")!!.updatedAt)
    }

    @Test
    fun `a tombstone wins and a newer push resurrects`() {
        val store = store()
        store.push(
            "com.test.app", "atena_1",
            AppStreamPushRequest("com.test.app/data@1", updatedAt = 1_000, data = snapshot(1))
        )
        // A tombstone uses the wall clock when the caller does not pass a
        // newer version, so the resurrection must be newer than "now".
        val version = System.currentTimeMillis() + 5_000
        val tombstone = store.delete("com.test.app", "atena_1", version = version)
        assertNotNull(tombstone)
        assertTrue(tombstone.deleted)

        store.push(
            "com.test.app", "atena_1",
            AppStreamPushRequest("com.test.app/data@1", updatedAt = version + 5_000, data = snapshot(3))
        )
        assertEquals(false, store.read("com.test.app", "atena_1")!!.deleted)
    }

    @Test
    fun `applyRemote copies the winner without inventing a clock`() {
        val store = store()
        store.push(
            "com.test.app", "atena_1",
            AppStreamPushRequest("com.test.app/data@1", updatedAt = 1_000, data = snapshot(1))
        )
        val remote = store.read("com.test.app", "atena_1")!!.copy(
            revision = 9,
            updatedAt = 8_000,
            originDeviceId = "device-remote",
            data = snapshot(8)
        )
        assertTrue(store.applyRemote(remote))
        val local = store.read("com.test.app", "atena_1")!!
        assertEquals(8_000L, local.updatedAt)
        assertEquals("device-remote", local.originDeviceId)
    }

    @Test
    fun `contract mismatch is a conflict unless forced`() {
        val store = store()
        store.push(
            "com.test.app", "atena_1",
            AppStreamPushRequest("com.test.app/data@1", updatedAt = 1_000, data = snapshot(1))
        )
        val conflict = store.push(
            "com.test.app", "atena_1",
            AppStreamPushRequest("com.test.app/data@2", updatedAt = 2_000, data = snapshot(2))
        )
        assertIs<PushOutcome.Conflict>(conflict)
    }
}
