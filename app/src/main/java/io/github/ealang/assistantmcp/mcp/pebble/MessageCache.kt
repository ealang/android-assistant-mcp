package io.github.ealang.assistantmcp.mcp.pebble

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** Registrations survive cache eviction. No card, image or application-specific fields. */
class MessageCache(
    private val registrations: File,
    private val entries: File,
    private val now: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val TTL = 24L * 60 * 60 * 1000
        private var instance: MessageCache? = null

        @Synchronized
        fun forApp(context: Context): MessageCache = instance ?: MessageCache(
            File(context.noBackupFilesDir, "pebble-registrations"),
            File(context.cacheDir, "pebble-messages"),
        ).also { instance = it }
    }

    data class Keys(val request: Long, val response: Long, val status: Long) {
        fun json(): JSONObject = JSONObject().put("request_key", request)
            .put("response_key", response).put("status_key", status)
    }

    private fun key(v: Any?): Long {
        require(v is Number && v.toDouble() == v.toLong().toDouble() && v.toLong() in 0..0xffffffffL)
        return v.toLong()
    }

    private fun keys(obj: JSONObject) = Keys(
        key(obj.opt("request_key")), key(obj.opt("response_key")), key(obj.opt("status_key")),
    ).also { require(setOf(it.request, it.response, it.status).size == 3) }

    private val configs = ConcurrentHashMap<String, Keys>()
    init {
        registrations.listFiles()?.forEach { file ->
            val uuid = Watch.resolve(file.name) ?: return@forEach
            runCatching { keys(JSONObject(file.readText())) }.getOrNull()?.let { configs[uuid] = it }
        }
    }

    private fun nameBytes(name: String): ByteArray {
        val bytes = name.toByteArray()
        require(bytes.size in 1..160 && '\u0000' !in name && String(bytes, Charsets.UTF_8) == name)
        return bytes
    }

    private fun entry(uuid: String, name: String): File {
        require(Watch.resolve(uuid) == uuid)
        val path = Base64.getUrlEncoder().withoutPadding().encodeToString(nameBytes(name))
        return File(File(entries, uuid), path)
    }

    private fun write(file: File, text: String) {
        val dir = file.parentFile!!
        dir.mkdirs()
        val temp = File.createTempFile(".put", null, dir)
        try {
            temp.writeText(text)
            if (!temp.renameTo(file)) throw IOException("Cache write failed")
        } finally {
            temp.delete()
        }
    }

    fun config(uuid: String): Keys? = configs[uuid]

    @Synchronized
    fun configure(uuid: String, obj: JSONObject?): Keys? {
        require(Watch.resolve(uuid) == uuid)
        val file = File(registrations, uuid)
        if (obj == null) {
            if (file.exists() && !file.delete()) throw IOException()
            configs.remove(uuid)
            return null
        }
        val value = keys(obj)
        write(file, value.json().toString())
        configs[uuid] = value
        return value
    }

    private fun validate(cfg: Keys, name: String, tuples: JSONArray): JSONArray {
        val seen = mutableSetOf(cfg.response, cfg.status)
        require(tuples.length() <= 253)
        for (i in 0 until tuples.length()) {
            val t = tuples.getJSONObject(i)
            require(seen.add(key(t.opt("key"))))
            if (t.optString("type") == "string") require('\u0000' !in t.getString("value"))
        }
        val wire = Watch.toWire(tuples) { Base64.getDecoder().decode(it) }
        require(wire is Watch.Wire.Ready)
        // Dictionary count + reply key (including NUL) + uint16 status.
        var size = 1 + 8 + name.toByteArray().size + 9
        for (i in 0 until wire.tuples.length()) {
            val t = wire.tuples.getJSONObject(i)
            size += 7 + t.getInt("length") + if (t.getString("type") == "string") 1 else 0
        }
        require(size <= 65535)
        return wire.tuples
    }

    @Synchronized
    fun put(uuid: String, batch: JSONObject) {
        val cfg = requireNotNull(config(uuid))
        val pending = batch.keys().asSequence().map { name ->
            val tuples = batch.getJSONArray(name)
            validate(cfg, name, tuples)
            entry(uuid, name) to tuples.toString()
        }.toList()
        val cutoff = now() - TTL
        entries.walkBottomUp().forEach {
            if (it.isFile && it.lastModified() <= cutoff) it.delete()
            if (it.isDirectory && it != entries && it.list()?.isEmpty() == true) it.delete()
        }
        for ((file, text) in pending) write(file, text)
    }

    private fun live(file: File): Boolean {
        if (!file.isFile) return false
        if (file.lastModified() + TTL > now()) return true
        file.delete()
        return false
    }

    @Synchronized
    fun get(uuid: String, name: String): JSONArray? {
        val file = entry(uuid, name)
        if (!live(file)) return null
        return try {
            JSONArray(file.readText())
        } catch (_: java.io.FileNotFoundException) {
            null // Android can evict a cache file between stat and open.
        }
    }

    @Synchronized
    fun list(uuid: String): JSONArray {
        require(Watch.resolve(uuid) == uuid)
        val array = JSONArray()
        File(entries, uuid).listFiles()?.forEach { file ->
            if (!file.name.startsWith(".") && live(file)) {
                val name = String(Base64.getUrlDecoder().decode(file.name), Charsets.UTF_8)
                array.put(JSONObject().put("key", name).put("size", file.length())
                    .put("expires_at_ms", file.lastModified() + TTL))
            }
        }
        return array
    }

    @Synchronized
    fun delete(uuid: String, name: String?) {
        require(Watch.resolve(uuid) == uuid)
        val file = if (name == null) File(entries, uuid) else entry(uuid, name)
        if (file.exists() && !file.deleteRecursively()) throw IOException()
    }

    /** On the binder thread, inspect just the registration. No payload I/O or outbound IPC. */
    fun match(uuid: String, tuples: JSONArray): String? {
        val cfg = configs[uuid] ?: return null
        for (i in 0 until tuples.length()) {
            val t = tuples.getJSONObject(i)
            if (t.getLong("key") == cfg.request) {
                require(t.optString("type") == "string")
                return t.getString("value").also { nameBytes(it) }
            }
        }
        return null
    }

    @Synchronized
    fun reply(uuid: String, name: String): JSONArray? {
        val cfg = configs[uuid] ?: return null
        val data = get(uuid, name)
        // Treat an entry incompatible with a new registration as a miss.
        val payload = data?.let {
            try { validate(cfg, name, it) } catch (_: IllegalArgumentException) { null }
        }
        return (payload ?: JSONArray())
            .put(JSONObject().put("key", cfg.response).put("type", "string")
                .put("length", name.toByteArray().size).put("value", name))
            .put(JSONObject().put("key", cfg.status).put("type", "uint").put("length", 2)
                .put("value", if (payload == null) 404 else 200))
    }
}
