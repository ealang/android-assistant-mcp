package io.github.ealang.assistantmcp.mcp.pebble

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * What watchapps have sent this app, held until a caller reads it.
 *
 * One queue per watchapp, in arrival order: the messages it sent, and the
 * moments CoreApp reported it opened and closed. A read takes everything
 * queued for that app and leaves the queue empty, so each event is handed
 * out once.
 *
 * Memory only, on purpose. This is for talking with a watchapp while it is
 * in use, where an event from before the process last died is stale rather
 * than valuable. For the same reason events past a caller-chosen age are
 * thrown away at the read instead of returned.
 */
object WatchInbox {

    /** Per watchapp. Past it the oldest event makes room and is counted. */
    const val CAPACITY = 1024

    enum class Kind(val wire: String) {
        MESSAGE("message"),
        OPENED("app_opened"),
        CLOSED("app_closed"),
    }

    private class Event(
        val kind: Kind,
        /** Wall clock, for the caller. */
        val receivedAt: OffsetDateTime,
        /** Monotonic, for ageing: the wall clock can be set. */
        val elapsedMs: Long,
        val tuples: JSONArray?,
    )

    private class Queue {
        val events = ArrayDeque<Event>()
        /** Lost to [CAPACITY] since the last read. */
        var dropped = 0
        val arrived = lock.newCondition()
        val sending = ReentrantLock()
        var reader: Claim? = null
        var sender: Claim? = null
        var users = 0

        fun discardOlderThan(maxAgeMs: Long) {
            val oldest = SystemClock.elapsedRealtime() - maxAgeMs
            while (events.isNotEmpty() && (maxAgeMs == 0L || events.first().elapsedMs < oldest)) {
                events.removeFirst()
            }
        }
    }

    private val lock = ReentrantLock()
    private val queues = HashMap<String, Queue>()

    /** [tuples] only for a message. */
    fun put(uuid: String, kind: Kind, tuples: JSONArray? = null) {
        val event = Event(kind, OffsetDateTime.now(), SystemClock.elapsedRealtime(), tuples)
        lock.withLock {
            val queue = queues.getOrPut(uuid.lowercase()) { Queue() }
            if (queue.events.size >= CAPACITY) {
                queue.events.removeFirst()
                queue.dropped++
            }
            queue.events.addLast(event)
            queue.arrived.signalAll()
        }
    }

    fun take(uuid: String, maxAgeMs: Long, waitMs: Long): JSONObject? =
        Claim(uuid.lowercase(), read = true, write = false).use { it.take(waitMs, maxAgeMs) }

    // A local cache response shares the send lock, but never replaces a stream.
    fun <T : Any> reply(uuid: String, block: () -> T): T =
        Claim(uuid.lowercase(), read = false, write = false).use { it.reply(block) }

    fun sender(uuid: String) = Claim(uuid.lowercase(), read = false, write = true)

    fun stream(uuid: String, maxAgeMs: Long) =
        Claim(uuid.lowercase(), read = true, write = true, backlogMs = maxAgeMs)

    /**
     * One reader and one sender per UUID. A stream claims both atomically;
     * replacing either ends both. Separate send and receive calls can coexist.
     * Keep the queue (and its send lock) until even displaced callers finish.
     */
    class Claim internal constructor(
        private val key: String,
        read: Boolean,
        write: Boolean,
        backlogMs: Long? = null,
    ) : Closeable {
        private var closed = false
        private val queue: Queue

        init {
            lock.withLock {
                queue = queues.getOrPut(key) { Queue() }
                queue.users++
                if (read) queue.reader?.detach()
                if (write) queue.sender?.detach()
                if (read) queue.reader = this
                if (write) queue.sender = this
                // A stream's cutoff applies once, before launch, not on its first read.
                if (backlogMs != null) queue.discardOlderThan(backlogMs)
            }
        }

        /** Under lock. A displaced caller closing later cannot evict its successor. */
        private fun detach() {
            if (queue.reader === this) {
                queue.reader = null
                queue.arrived.signalAll()
            }
            if (queue.sender === this) queue.sender = null
        }

        override fun close() = lock.withLock {
            if (!closed) {
                closed = true
                detach()
                queue.users--
                if (queue.users == 0 && queue.events.isEmpty() && queue.dropped == 0) {
                    queues.remove(key)
                }
            }
        }

        /** Only this UUID waits for a message already in flight. Never hold the inbox lock over IPC. */
        fun <T : Any> send(block: () -> T): T? = queue.sending.withLock {
            if (lock.withLock { queue.sender === this }) block() else null
        }

        internal fun <T : Any> reply(block: () -> T): T = queue.sending.withLock(block)

        /** Null if replaced, without consuming the replacement reader's events. */
        fun take(waitMs: Long, maxAgeMs: Long? = null): JSONObject? {
            lock.withLock {
                var remaining = TimeUnit.MILLISECONDS.toNanos(waitMs)
                while (queue.reader === this) {
                    if (maxAgeMs != null) queue.discardOlderThan(maxAgeMs)
                    if (queue.events.isNotEmpty() || queue.dropped > 0 || remaining <= 0) {
                        val batch = render(queue.events, queue.dropped)
                        queue.events.clear()
                        queue.dropped = 0
                        return batch
                    }
                    remaining = queue.arrived.awaitNanos(remaining)
                }
                return null
            }
        }
    }

    private fun render(events: Collection<Event>, dropped: Int): JSONObject {
        val out = JSONArray()
        for (event in events) {
            val item = JSONObject()
                .put("type", event.kind.wire)
                .put("received_at", STAMP.format(event.receivedAt.truncatedTo(ChronoUnit.MILLIS)))
            if (event.kind == Kind.MESSAGE) item.put("tuples", event.tuples ?: JSONArray())
            out.put(item)
        }
        return JSONObject().put("events", out).put("dropped", dropped)
    }

    /** Local time with its offset, always to the millisecond. */
    private val STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSxxx")
}
