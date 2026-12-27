package io.github.ealang.assistantmcp.mcp.generic

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NotificationHtmlTest {
    private val root = Files.createTempDirectory("notification-test").toFile()
    private val cache = NotificationHtml(root)

    @AfterTest
    fun cleanup() {
        root.deleteRecursively()
    }

    @Test
    fun richBodySurvivesProcessRestartAndMissingFilesFallBack() {
        val html = """<h2>Sunset 🌅</h2><img src="data:image/png;base64,AA==">"""
        val id = cache.save("../../report", html)
        assertEquals(html, NotificationHtml(root).read(id))
        assertNull(cache.read("../other"))
        root.deleteRecursively()
        assertNull(cache.read(id))
    }

    @Test
    fun updatesAndPlainTextReplacementNeverMixBodies() {
        val first = cache.save("report", "one")
        val other = cache.save("reports", "two")
        val updated = cache.save("report", "three")
        cache.prune("report", updated, setOf("report", "reports"))
        assertNull(cache.read(first))
        assertEquals("three", cache.read(updated))
        cache.prune("report", null, setOf("report", "reports"))
        assertNull(cache.read(updated))
        assertEquals("two", cache.read(other))
    }

    @Test
    fun invalidUpdatePreservesPreviousBodyAndLimitIsInUtf8Bytes() {
        val max = "é".repeat(NotificationHtml.MAX_BYTES / 2)
        val id = cache.save("test", max)
        assertFailsWith<IllegalArgumentException> { cache.save("test", max + "a") }
        assertFailsWith<IllegalArgumentException> { cache.save("test", "  \n") }
        assertTrue(cache.read(id) == max)
    }

    @Test
    fun pruneKeepsActiveAndRecentlyTappedBodiesOnly() {
        val active = cache.save("active", "keep")
        val stale = cache.save("swiped", "discard")
        root.walk().filter(File::isFile).forEach { assertTrue(it.setLastModified(1L)) }
        val justTapped = cache.save("tapped", "keep too")
        cache.prune("other", null, setOf("active"))
        assertNull(cache.read(stale))
        assertEquals("keep", cache.read(active))
        assertEquals("keep too", cache.read(justTapped))
    }
}
