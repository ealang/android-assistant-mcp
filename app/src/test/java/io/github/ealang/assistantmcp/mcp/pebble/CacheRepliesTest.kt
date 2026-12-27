package io.github.ealang.assistantmcp.mcp.pebble

import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CacheRepliesTest {
    private val a = "00000000-0000-4000-8000-00000000000a"
    private val b = "00000000-0000-4000-8000-00000000000b"

    @Test
    fun `a stuck cache send does not delay another app or displace either stream`() {
        val replies = CacheReplies()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val firstDone = CountDownLatch(1)
        val otherDone = CountDownLatch(1)
        WatchInbox.stream(a, 0).use { one ->
            WatchInbox.stream(b, 0).use { two ->
                try {
                    assertTrue(replies.offer(a) {
                        WatchInbox.reply(a) {
                            started.countDown()
                            release.await(5, TimeUnit.SECONDS)
                        }
                        firstDone.countDown()
                    })
                    assertTrue(started.await(2, TimeUnit.SECONDS))
                    assertTrue(replies.offer(b) {
                        WatchInbox.reply(b) { otherDone.countDown() }
                    })
                    assertTrue(otherDone.await(2, TimeUnit.SECONDS))
                    assertEquals(1, firstDone.count)
                    assertEquals(2, two.send { 2 })
                } finally {
                    release.countDown()
                }
                assertTrue(firstDone.await(2, TimeUnit.SECONDS))
                assertEquals(1, one.send { 1 })
            }
        }
    }

    @Test
    fun `one drain per app keeps FIFO order and bounds the backlog separately`() {
        val jobs = ArrayDeque<Runnable>()
        val replies = CacheReplies { jobs.addLast(it) }
        val seen = mutableListOf<Int>()
        for (i in 0..32) assertTrue(replies.offer(a) { seen.add(i) })
        assertFalse(replies.offer(a) { seen.add(33) })
        assertTrue(replies.offer(b) { seen.add(-1) })
        assertTrue(seen.isEmpty())
        assertEquals(2, jobs.size)
        jobs.removeLast().run()
        assertEquals(listOf(-1), seen)
        jobs.removeFirst().run()
        assertEquals((-1..32).toList(), seen)
    }

    @Test
    fun `a failed reply does not strand queued or future lookups`() {
        val jobs = ArrayDeque<Runnable>()
        val replies = CacheReplies { jobs.addLast(it) }
        val seen = mutableListOf<Int>()
        assertTrue(replies.offer(a) { error("send failed") })
        assertTrue(replies.offer(a) { seen.add(1) })
        jobs.removeFirst().run()
        assertEquals(listOf(1), seen)
        assertTrue(replies.offer(a) { seen.add(2) })
        jobs.removeFirst().run()
        assertEquals(listOf(1, 2), seen)
    }

    @Test
    fun `busy app limit releases slots as drains retire`() {
        val jobs = ArrayDeque<Runnable>()
        val replies = CacheReplies { jobs.addLast(it) }
        repeat(32) { assertTrue(replies.offer("app-$it") {}) }
        assertFalse(replies.offer(b) {})
        assertTrue(replies.offer("app-1") {})
        jobs.removeFirst().run()
        assertTrue(replies.offer(b) {})
        assertEquals(32, jobs.size)
    }

    @Test
    fun `rejected worker leaves no orphan queue`() {
        var reject = true
        val jobs = ArrayDeque<Runnable>()
        val replies = CacheReplies {
            if (reject) throw RejectedExecutionException()
            jobs.addLast(it)
        }
        var sent = 0
        assertFalse(replies.offer(a) { sent++ })
        reject = false
        assertTrue(replies.offer(a) { sent++ })
        jobs.single().run()
        assertEquals(1, sent)
    }
}
