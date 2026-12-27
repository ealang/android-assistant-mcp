package io.github.ealang.assistantmcp.mcp.pebble

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * One FIFO per busy watchapp. Only its drain runs on the shared I/O pool,
 * so a burst for one UUID can occupy at most one worker while awaiting ACKs.
 * The listener ACKs admission, not completion. Never run a reply on Binder.
 */
internal class CacheReplies(private val workers: Executor = Dispatchers.IO.asExecutor()) {
    private val waiting = mutableMapOf<String, ArrayDeque<() -> Unit>>()

    /** An empty queue still has one reply scheduled or in flight. */
    @Synchronized
    fun offer(uuid: String, reply: () -> Unit): Boolean {
        val queue = waiting[uuid]
        if (queue != null) {
            if (queue.size >= MAX_WAITING) return false
            queue.addLast(reply)
            return true
        }
        if (waiting.size >= MAX_ACTIVE_APPS) return false
        waiting[uuid] = ArrayDeque()
        try {
            workers.execute { drain(uuid, reply) }
        } catch (_: RejectedExecutionException) {
            waiting.remove(uuid)
            return false
        }
        return true
    }

    private fun drain(uuid: String, first: () -> Unit) {
        var reply = first
        while (true) {
            try {
                reply()
            } catch (e: Exception) {
                Log.w("AssistantMcpPk2In", "Cache reply failed", e)
            }
            // Retire atomically with the empty check. A concurrent offer
            // either joins this drain or starts its successor, never both.
            reply = synchronized(this) {
                waiting.getValue(uuid).removeFirstOrNull() ?: run {
                    waiting.remove(uuid)
                    return
                }
            }
        }
    }

    private companion object {
        const val MAX_WAITING = 32
        const val MAX_ACTIVE_APPS = 32
    }
}
