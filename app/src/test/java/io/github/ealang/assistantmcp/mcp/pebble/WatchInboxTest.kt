package io.github.ealang.assistantmcp.mcp.pebble

import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WatchInboxTest {
    private val a = "00000000-0000-4000-8000-00000000000a"
    private val b = "00000000-0000-4000-8000-00000000000b"

    private fun JSONObject?.types(): List<String> {
        val events = requireNotNull(this).getJSONArray("events")
        return List(events.length()) { events.getJSONObject(it).getString("type") }
    }

    @Test
    fun `streams follow only their own app across close and reopen`() {
        WatchInbox.stream(a, 0).use { first ->
            WatchInbox.stream(b, 0).use { second ->
                WatchInbox.put(a, WatchInbox.Kind.OPENED)
                WatchInbox.put(b, WatchInbox.Kind.MESSAGE)
                WatchInbox.put(a, WatchInbox.Kind.CLOSED)
                assertEquals(listOf("message"), second.take(0).types())
                assertEquals(listOf("app_opened", "app_closed"), first.take(0).types())
                WatchInbox.put(a, WatchInbox.Kind.OPENED)
                assertEquals(listOf("app_opened"), first.take(0).types())
                assertEquals(1, first.send { 1 })
                assertEquals(2, second.send { 2 })
            }
        }
    }

    @Test
    fun `polling takes both halves only from the same app's stream`() {
        WatchInbox.stream(a, 0).use { stream ->
            assertEquals(emptyList(), WatchInbox.take(b, 1000, 0).types())
            assertEquals(1, stream.send { 1 })
            WatchInbox.put(a, WatchInbox.Kind.MESSAGE)
            assertEquals(listOf("message"), WatchInbox.take(a.uppercase(), 1000, 0).types())
            assertNull(stream.take(0))
            assertNull(stream.send { 1 })
        }
    }

    @Test
    fun `send takeover cannot evict the new owner on late close`() {
        WatchInbox.stream(a, 0).use { old ->
            WatchInbox.sender(a).use { sender ->
                assertNull(old.take(0))
                assertNull(old.send { 1 })
                old.close()
                assertEquals(emptyList(), WatchInbox.take(a, 1000, 0).types())
                assertEquals(2, sender.send { 2 })
                WatchInbox.stream(a, 0).use { replacement ->
                    assertNull(sender.send { 3 })
                    sender.close()
                    assertEquals(4, replacement.send { 4 })
                }
            }
        }
    }

    @Test
    fun `a blocked send does not block another UUID or incoming messages`() {
        WatchInbox.sender(a).use { sender ->
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val worker = thread {
                sender.send {
                    started.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
            }
            try {
                assertTrue(started.await(2, TimeUnit.SECONDS))
                WatchInbox.sender(b).use { assertEquals(2, it.send { 2 }) }
                WatchInbox.put(a, WatchInbox.Kind.MESSAGE)
                assertEquals(listOf("message"), WatchInbox.take(a, 1000, 0).types())
                assertTrue(worker.isAlive)
            } finally {
                release.countDown()
                worker.join()
            }
            assertEquals(1, sender.send { 1 })
        }
    }

    @Test
    fun `backlog cutoff is applied only when subscribing`() {
        WatchInbox.put(a, WatchInbox.Kind.CLOSED)
        WatchInbox.put(b, WatchInbox.Kind.OPENED)
        WatchInbox.stream(a, 0).use { first ->
            WatchInbox.stream(b, 1000).use { second ->
                WatchInbox.put(a, WatchInbox.Kind.OPENED)
                assertEquals(listOf("app_opened"), first.take(0).types())
                assertEquals(listOf("app_opened"), second.take(0).types())
                assertEquals(emptyList(), second.take(0).types())
            }
        }
    }
}
