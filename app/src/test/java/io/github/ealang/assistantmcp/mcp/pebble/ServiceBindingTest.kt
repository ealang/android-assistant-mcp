package io.github.ealang.assistantmcp.mcp.pebble

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServiceBindingTest {
    private class Attempt(override var current: String?) : ServiceBinding.Attempt<String> {
        var closes = 0
        override fun connect() = Unit
        override fun close() { closes++ }
    }

    @Test
    fun `the same acquisition retries once then reuses the successful service`() {
        val first = Attempt(null)
        val second = Attempt("ready")
        var attempts = 0
        ServiceBinding {
            if (++attempts == 1) first else second.also { assertEquals(1, first.closes) }
        }.use {
            assertEquals("ready", it.acquire())
            first.current = "late"
            assertEquals("ready", it.acquire())
            assertEquals(2, attempts)
            assertEquals(0, second.closes)
        }
        assertEquals(1, second.closes)
    }

    @Test
    fun `both failed attempts are released with no further retries`() {
        val attempts = mutableListOf<Attempt>()
        ServiceBinding { Attempt(null).also { attempts.add(it) } }.use {
            assertNull(it.acquire())
        }
        assertEquals(listOf(1, 1), attempts.map { it.closes })
    }

    @Test
    fun `a disconnected service is not reused`() {
        val attempts = mutableListOf<Attempt>()
        ServiceBinding { Attempt("service ${attempts.size}").also { attempts.add(it) } }.use {
            assertEquals("service 0", it.acquire())
            attempts.first().current = null
            assertEquals("service 1", it.acquire())
        }
        assertEquals(listOf(1, 1), attempts.map { it.closes })
    }

    @Test
    fun `interruption cleans up without retrying`() {
        var attempts = 0
        var closed = false
        val binding = ServiceBinding {
            attempts++
            object : ServiceBinding.Attempt<String> {
                override val current: String? = null
                override fun connect(): Unit = throw InterruptedException()
                override fun close() { closed = true }
            }
        }
        assertFailsWith<InterruptedException> { binding.acquire() }
        assertEquals(1, attempts)
        assertTrue(closed)
    }

    @Test
    fun `only known non-delivery is classified as unavailable`() {
        assertEquals(WatchCode.CONFIGURATION, sendFailure(listOf("FAILED_NO_PERMISSIONS")).code)
        assertEquals(WatchCode.REJECTED, sendFailure(listOf("FAILED_WATCH_NACKED")).code)
        assertEquals(WatchCode.UNAVAILABLE, sendFailure(listOf("FAILED_DIFFERENT_APP_OPEN")).code)
        for (type in listOf("FAILED_TIMEOUT", "unknown", null)) {
            assertEquals(WatchCode.DELIVERY_UNKNOWN, sendFailure(listOf("FAILED_WATCH_NOT_CONNECTED", type)).code)
        }
    }
}
