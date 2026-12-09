package com.openappslabs.atena.sdk

import com.openappslabs.atena.sdk.model.AppStreamPushRequest
import com.openappslabs.atena.sdk.replication.StreamConvergence
import com.openappslabs.atena.sdk.store.AppStreams
import com.openappslabs.atena.sdk.store.FileStreamStore
import com.openappslabs.atena.sdk.store.PushOutcome
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The rule the whole architecture depends on: combining methods converges,
 * and a second pass with the same data changes nothing.
 */
class AntiLoopTest {

    private fun store(name: String): FileStreamStore =
        FileStreamStore(Files.createTempDirectory("atena-$name"), deviceId = { name })

    private fun data(value: Int) = buildJsonObject { put("value", value) }

    private suspend fun converge(local: AppStreams, remote: AppStreams): Int =
        StreamConvergence(local).converge(
            remoteList = remote.list(limit = 500),
            pull = { appId, atenaId -> remote.read(appId, atenaId) },
            push = { snapshot ->
                when (remote.push(
                    snapshot.appId,
                    snapshot.atenaId,
                    AppStreamPushRequest(
                        contract = snapshot.contract,
                        updatedAt = snapshot.updatedAt,
                        originDeviceId = snapshot.originDeviceId,
                        data = snapshot.data
                    )
                )) {
                    is PushOutcome.Applied -> true
                    is PushOutcome.Ignored -> false
                    else -> false
                }
            }
        )

    @Test
    fun `two replicas converge and the second pass is a no-op`() = runBlocking {
        val a = store("a")
        val b = store("b")
        a.push(
            "com.test.app", "atena_1",
            AppStreamPushRequest("com.test.app/data@1", updatedAt = 1_000, originDeviceId = "a", data = data(1))
        )

        assertEquals(1, converge(a, b))
        assertEquals(0, converge(a, b))
        assertEquals(0, converge(b, a))
        assertEquals(1_000L, b.read("com.test.app", "atena_1")!!.updatedAt)
    }

    @Test
    fun `any combination of three replicas settles`() = runBlocking {
        val a = store("a")
        val b = store("b")
        val c = store("c")

        // The same kind of local edit on each replica, all at different clocks.
        a.push(
            "com.test.app", "atena_1",
            AppStreamPushRequest("com.test.app/data@1", updatedAt = 1_000, originDeviceId = "a", data = data(1))
        )
        b.push(
            "com.test.app", "atena_2",
            AppStreamPushRequest("com.test.app/data@1", updatedAt = 2_000, originDeviceId = "b", data = data(2))
        )
        c.push(
            "com.test.app", "atena_3",
            AppStreamPushRequest("com.test.app/data@1", updatedAt = 3_000, originDeviceId = "c", data = data(3))
        )

        converge(a, b)
        converge(b, c)
        converge(c, a)
        converge(a, b)
        converge(b, c)
        converge(c, a)

        // A second full round changes nothing: the loop is closed.
        val changed = converge(a, b) + converge(b, c) + converge(c, a)
        assertEquals(0, changed)

        val streams = listOf(a, b, c).map { it.list(limit = 500).size }
        assertEquals(listOf(3, 3, 3), streams)
    }

    @Test
    fun `a tie on the clock is broken by the device id`() = runBlocking {
        val a = store("a")
        val b = store("b")
        a.push(
            "com.test.app", "atena_1",
            AppStreamPushRequest("com.test.app/data@1", updatedAt = 1_000, originDeviceId = "aaa", data = data(1))
        )
        b.push(
            "com.test.app", "atena_1",
            AppStreamPushRequest("com.test.app/data@1", updatedAt = 1_000, originDeviceId = "zzz", data = data(2))
        )

        converge(a, b)
        // `zzz` is greater, so `b` wins on both sides.
        assertEquals("zzz", a.read("com.test.app", "atena_1")!!.originDeviceId)
    }
}
