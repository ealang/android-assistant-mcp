package io.github.ealang.assistantmcp.mcp.generic

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/**
 * Binder carries only the plain text and a short cache reference. A new version on
 * every post means a late tap can fall back to text but never read a newer body.
 * Only Notifier writes, under its post/dismiss lock. Reads can race eviction.
 */
internal class NotificationHtml(cacheDir: File) {
    companion object {
        const val MAX_BYTES = 5 * 1024 * 1024
        private val reference = Regex("[A-Za-z0-9_-]{43}\\.[0-9a-f-]{36}")
    }

    private val dir = File(cacheDir, "notification-html")

    private fun prefix(key: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(key.toByteArray())) + "."

    fun save(key: String, html: String): String {
        require(html.isNotBlank() && html.length <= MAX_BYTES)
        val bytes = html.toByteArray()
        require(bytes.size <= MAX_BYTES)
        dir.mkdirs()
        val file = File(dir, prefix(key) + UUID.randomUUID())
        // No reader knows the reference until the write has completed.
        try {
            file.writeBytes(bytes)
        } catch (e: IOException) {
            file.delete()
            throw e
        }
        return file.name
    }

    fun read(id: String): String? {
        if (!reference.matches(id)) return null
        val file = File(dir, id)
        return try {
            if (file.length() in 1L..MAX_BYTES.toLong()) file.readText() else null
        } catch (_: IOException) {
            null
        }
    }

    // Drop replaced or dismissed bodies. Swiping a notification away doesn't call
    // dismiss; prune those on subsequent posts, allowing time for a tap in progress.
    fun prune(key: String, keep: String?, activeKeys: Set<String>) {
        val files = dir.listFiles() ?: return
        val current = prefix(key)
        val active = activeKeys.mapTo(mutableSetOf(), ::prefix)
        val cutoff = System.currentTimeMillis() - 60_000
        for (file in files) {
            if (file.name == keep) continue
            val owner = file.name.substringBefore('.') + "."
            if (owner == current || (owner !in active && file.lastModified() < cutoff)) {
                file.delete()
            }
        }
    }
}
