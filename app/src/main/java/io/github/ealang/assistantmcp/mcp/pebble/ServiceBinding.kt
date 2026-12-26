package io.github.ealang.assistantmcp.mcp.pebble

import java.io.Closeable

/**
 * One serial caller. Retry only acquisition, never the request made with
 * the returned service. Each attempt has its own callbacks: a late bind
 * after a timeout cannot satisfy the next attempt.
 */
internal class ServiceBinding<T : Any>(private val create: () -> Attempt<T>) : Closeable {
    interface Attempt<T> : Closeable {
        /** Null after a disconnect. */
        val current: T?
        fun connect()
    }

    private var active: Attempt<T>? = null

    fun acquire(): T? {
        active?.current?.let { return it }
        close()
        repeat(2) {
            val attempt = create()
            try {
                attempt.connect()
                attempt.current?.let {
                    active = attempt
                    return it
                }
            } finally {
                if (active !== attempt) attempt.close()
            }
        }
        return null
    }

    override fun close() {
        val previous = active
        active = null
        previous?.close()
    }
}
