package io.github.ealang.assistantmcp.mcp.pebble

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.net.Uri
import android.os.RemoteException
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import io.github.ealang.assistantmcp.mcp.pebble.WatchCode.*
import io.rebble.pebblekit2.common.SendDataCallback
import io.rebble.pebblekit2.common.UniversalRequestResponse
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The requests this app makes of PebbleKit 2, CoreApp's newer companion
 * API: start a watchapp, stop one, send one AppMessages, and read which
 * watches are connected and what each is running.
 *
 * PebbleKit 2 is a bound service that answers each request, where the
 * classic broadcasts answer nothing. Starting shows the difference most:
 * CoreApp handles classic STARTs one at a time and waits for the watch to
 * report the app running, and for a UUID the watch does not have that
 * report never comes, so one bad START parks every later one until CoreApp
 * is restarted (as of CoreApp 1.x, November 2026). The PebbleKit 2 start
 * gives each request its own ten-second limit, so the same bad UUID costs
 * ten seconds and a clear answer.
 *
 * Starting, stopping and reading state work for any watchapp. Sending does
 * not: CoreApp only accepts a send from a package the watchapp names as its
 * Android companion, so a watchapp that names none is still reached over
 * the classic broadcasts in [Watch]. The inbound half, what a watchapp
 * sends to its companion, arrives at [PebbleKit2ListenerService].
 *
 * The binder contract is spoken directly rather than through the published
 * client library, which as of 1.3.x is built against Kotlin 2.4 and
 * compileSdk 37 — a toolchain change this app has no other reason to make.
 * The contract is two AIDL interfaces under src/main/aidl and the Bundle
 * keys below, from PebbleKitAndroid2 (Apache 2.0).
 */
object PebbleKit2 {

    private const val TAG = "AssistantMcpPebbleKit2"

    /** The intent action CoreApp's PebbleKit 2 service is exported under. */
    private const val SERVICE_ACTION = "io.rebble.pebblekit2.SEND_DATA_TO_WATCH"

    internal const val KEY_ACTION = "ACTION"
    internal const val KEY_WATCHAPP_UUID = "WATCHAPP_UUID"
    internal const val KEY_DATA_DICTIONARY = "DATA_DICTIONARY"
    /** Also the key a listener's ACK or NACK goes back under. */
    internal const val KEY_TRANSMISSION_RESULTS = "TRANSMISSION_RESULTS"
    internal const val KEY_RESULT_TYPE = "TYPE"
    private const val ACTION_START_APP = "START_APP"
    private const val ACTION_STOP_APP = "STOP_APP"
    private const val ACTION_SEND_DATA = "SEND_DATA_TO_WATCH"

    /** CoreApp's PebbleKit 2 state provider: read-only, exported. */
    private val WATCHES_URI: Uri =
        Uri.parse("content://${Watch.COREAPP_PACKAGE}.pebblekit/connectedWatches")
    private val ACTIVE_APP_URI: Uri =
        Uri.parse("content://${Watch.COREAPP_PACKAGE}.pebblekit/activeApp")

    /**
     * How long [launchAndSend] waits, after the watch has reported the app
     * running, for CoreApp to report it opened.
     */
    private const val SESSION_TIMEOUT_MS = 10_000L

    /** The [launchAndSend] calls waiting, right now, for CoreApp to report an app opened. */
    private val openWaiters = CopyOnWriteArrayList<OpenWaiter>()

    private class OpenWaiter(val uuid: String) {
        val opened = CountDownLatch(1)
    }

    /** CoreApp reported [uuid] opened. Releases the calls waiting on it, and is otherwise forgotten. */
    internal fun reportOpened(uuid: String) {
        openWaiters.forEach { if (it.uuid == uuid) it.opened.countDown() }
    }

    /** Binding is local and quick; this only guards against a hung CoreApp. */
    private const val BIND_TIMEOUT_MS = 5_000L

    /** CoreApp gives each request ten seconds against the watch; a little over that. */
    private const val REQUEST_TIMEOUT_MS = 15_000L

    sealed interface Launch {
        /** The watch reported the app running. */
        data object Running : Launch
        /** Not running. [why] is one sentence written for the calling model to repeat. */
        data class Failed(val why: String, val code: WatchCode = UNAVAILABLE) : Launch
    }

    /** What CoreApp answered to a send. */
    sealed interface Send {
        /** The watch acknowledged delivery. Delivery, not understanding. */
        data object Acknowledged : Send
        data class Failed(val problem: WatchFailure) : Send
    }

    sealed interface Stop {
        /** CoreApp passed the stop to the watch. The watch does not confirm it. */
        data object Accepted : Stop
        data class Failed(val why: String) : Stop
    }

    /**
     * Asks CoreApp to start [uuid] on every connected watch and waits for its
     * answer. Returns once the watch reports the app running, or when CoreApp
     * says why not — most often that the watch never reported it, which is what
     * an app the watch does not have looks like.
     */
    fun start(context: Context, uuid: String): Launch = Link(context).use { start(it, uuid) }

    private fun start(link: Link, uuid: String): Launch {
        val service = link.bind { return Launch.Failed(it.why, it.code) }
        val reply = link.request(service, action(ACTION_START_APP, uuid))
            ?: return Launch.Failed("the Pebble app did not answer the launch request.")
        return when (val answer = interpret("START", uuid, reply)) {
            Answer.Success -> Launch.Running
            Answer.Malformed -> Launch.Failed("the Pebble app did not understand the launch request.")
            Answer.NoWatch -> Launch.Failed("no watch is connected.")
            is Answer.Failure -> when (answer.types.first()) {
                "FAILED_TIMEOUT" -> Launch.Failed("the watch did not report the app running within 10s.")
                "FAILED_NO_PERMISSIONS" -> Launch.Failed("the Pebble app refused permission to launch.", CONFIGURATION)
                else -> Launch.Failed("the Pebble app did not start the app.")
            }
        }
    }

    fun stop(context: Context, uuid: String): Stop = Link(context).use { link ->
        val service = link.bind { return@use Stop.Failed(it.why) }
        val reply = link.request(service, action(ACTION_STOP_APP, uuid))
            ?: return@use Stop.Failed("the Pebble app did not answer the stop request.")
        when (interpret("STOP", uuid, reply)) {
            Answer.Success -> Stop.Accepted
            Answer.Malformed -> Stop.Failed("the Pebble app did not understand the stop request.")
            Answer.NoWatch -> Stop.Failed("no watch is connected.")
            is Answer.Failure -> Stop.Failed("the Pebble app did not stop the app.")
        }
    }

    /** Only binding can be retried. After request(), silence is ambiguous. */
    private fun send(link: Link, uuid: String, tuples: JSONArray, deadline: Long? = null): Send {
        val service = link.bind { return Send.Failed(it.unsent()) }
        val left = deadline?.let { it - SystemClock.elapsedRealtime() } ?: REQUEST_TIMEOUT_MS
        if (left <= 0) return Send.Failed(WatchFailure(UNAVAILABLE, "the time allowed ran out before it was sent."))
        val data = action(ACTION_SEND_DATA, uuid).apply {
            putBundle(KEY_DATA_DICTIONARY, toDictionary(tuples))
        }
        val reply = link.request(service, data, left.coerceAtMost(REQUEST_TIMEOUT_MS))
            ?: return Send.Failed(
                WatchFailure(DELIVERY_UNKNOWN, "the Pebble app did not answer. The message may or may not have arrived."),
            )
        val problem = when (val answer = interpret("SEND", uuid, reply)) {
            Answer.Success -> return Send.Acknowledged
            Answer.Malformed -> WatchFailure(DELIVERY_UNKNOWN, "the Pebble app returned an unreadable answer.")
            Answer.NoWatch -> WatchFailure(UNAVAILABLE, "no watch is connected.")
            is Answer.Failure -> sendFailure(answer.types)
        }
        return Send.Failed(problem)
    }

    internal fun reply(context: Context, uuid: String, wire: JSONArray): Send =
        WatchInbox.reply(uuid) { Link(context).use { send(it, uuid, wire) } }

    sealed interface Delivery {
        /** The watch acknowledged every message, in order. */
        data object Acknowledged : Delivery
        /** The watch never reported the app running; nothing was sent. */
        data class NotLaunched(val problem: WatchFailure) : Delivery
        /**
         * The watch acknowledged the first [acknowledged] messages. The next
         * one ended as [cause], and nothing after it was sent.
         */
        data class Stopped(val acknowledged: Int, val cause: WatchFailure) : Delivery
    }

    /**
     * Deliver [messages] to a watchapp in order, over one binding: each is
     * sent once, after the watch acknowledged the one before, and the first
     * that is not acknowledged ends the call. Nothing is ever offered twice.
     *
     * [timeoutMs] bounds the sending as a whole, counted from the first
     * send; a message whose turn comes after it is not sent.
     *
     * One sender at a time per watchapp, and the latest has it: a
     * call arriving stops the one before it at its next message, and ends
     * a [Session]. A message already with the watch is waited for first, so
     * the two never overlap.
     *
     * With [launch], the app is started first unless the watch already has
     * it running. The start returns when the watch reports the app running,
     * and CoreApp opens its session for the app a beat after that; a send in
     * the gap is answered "not open". CoreApp tells a companion when the
     * session is up (the APP_OPENED [PebbleKit2ListenerService] receives),
     * so a call that had to start the app waits for that before sending.
     * The wait belongs to the call: nothing is remembered about which apps
     * are open. If the report does not come, as for a watchapp that does not
     * name this app, sending goes ahead and CoreApp's answer is the result.
     */
    fun deliver(
        context: Context,
        uuid: String,
        messages: List<JSONArray>,
        launch: Boolean,
        timeoutMs: Long,
    ): Delivery = WatchInbox.sender(uuid).use { claim ->
        Link(context).use session@{ link ->
            link.bind { return@session Delivery.Stopped(0, it.unsent()) }
            if (launch) {
                when (val launched = open(link, context, uuid)) {
                    Launch.Running -> Unit
                    is Launch.Failed -> return@session Delivery.NotLaunched(WatchFailure(launched.code, launched.why))
                }
            }
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            messages.forEachIndexed { i, tuples ->
                val result = claim.send { send(link, uuid, tuples, deadline) }
                    ?: Send.Failed(WatchFailure(SUPERSEDED, "a newer send took over."))
                if (result is Send.Failed) return@session Delivery.Stopped(i, result.problem)
            }
            Delivery.Acknowledged
        }
    }

    /**
     * Starts [uuid] unless the watch already has it running, and waits for
     * CoreApp to report its session open, as [deliver] describes.
     */
    private fun open(link: Link, context: Context, uuid: String): Launch {
        if (running(context, uuid)) return Launch.Running
        val waiter = OpenWaiter(uuid)
        openWaiters += waiter
        try {
            val launched = start(link, uuid)
            if (launched is Launch.Failed) return launched
            if (!waiter.opened.await(SESSION_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "No APP_OPENED for $uuid within $SESSION_TIMEOUT_MS ms; going on anyway")
            }
            return Launch.Running
        } finally {
            openWaiters -= waiter
        }
    }

    /** A passive stream need not bind to CoreApp until it actually sends. */
    class Session internal constructor(
        private val context: Context,
        private val uuid: String,
        private val claim: WatchInbox.Claim,
    ) : Closeable {
        private val link = Link(context)

        fun open(): Launch {
            link.bind { return Launch.Failed(it.why, it.code) }
            return open(link, context, uuid)
        }

        fun send(tuples: JSONArray): Send = claim.send {
            send(link, uuid, tuples)
        } ?: Send.Failed(WatchFailure(SUPERSEDED, "a newer send took over."))

        override fun close() {
            claim.close()
            link.close()
        }
    }

    /** Whether any connected watch reports [uuid] as its running app. */
    private fun running(context: Context, uuid: String): Boolean {
        val watches = state(context)?.optJSONArray("watches") ?: return false
        return (0 until watches.length()).any {
            watches.getJSONObject(it).optJSONObject("running")
                ?.optString("app")?.lowercase() == uuid
        }
    }

    /**
     * The connected watches and what each is running, as CoreApp's state
     * provider reports them. Null when the provider cannot be read at all.
     *
     * The watch's serial number is how the provider keys the second query
     * and goes no further than that: it identifies the user's hardware and
     * tells a caller nothing it can act on.
     */
    fun state(context: Context): JSONObject? {
        try {
            val watches = JSONArray()
            val serials = mutableListOf<String>()
            val cursor = context.contentResolver.query(WATCHES_URI, null, null, null, null)
                ?: return null
            cursor.use { c ->
                while (c.moveToNext()) {
                    serials += c.getString(c.getColumnIndexOrThrow("ID"))
                    val firmware = listOf("MAJOR", "MINOR", "PATCH")
                        .map { c.getInt(c.getColumnIndexOrThrow("FIRMWARE_VERSION_$it")) }
                        .joinToString(".")
                    val tag = c.getString(c.getColumnIndexOrThrow("FIRMWARE_VERSION_TAG")).orEmpty()
                    watches.put(
                        JSONObject()
                            .put("name", c.getString(c.getColumnIndexOrThrow("NAME")))
                            .put("platform", c.getString(c.getColumnIndexOrThrow("PLATFORM")))
                            .put("firmware", if (tag.isEmpty()) firmware else "$firmware-$tag"),
                    )
                }
            }
            serials.forEachIndexed { i, serial ->
                watches.getJSONObject(i).put("running", activeApp(context, serial) ?: JSONObject.NULL)
            }
            return JSONObject().put("watches", watches)
        } catch (e: Exception) {
            Log.w(TAG, "Could not read the PebbleKit 2 state provider", e)
            return null
        }
    }

    private fun activeApp(context: Context, serial: String): JSONObject? {
        val cursor = context.contentResolver
            .query(Uri.withAppendedPath(ACTIVE_APP_URI, serial), null, null, null, null)
            ?: return null
        cursor.use { c ->
            if (!c.moveToFirst()) return null
            return JSONObject()
                .put("app", c.getString(c.getColumnIndexOrThrow("ID")))
                .put("name", c.getString(c.getColumnIndexOrThrow("NAME")) ?: JSONObject.NULL)
                .put(
                    "type",
                    when (c.getInt(c.getColumnIndexOrThrow("TYPE"))) {
                        0 -> "watchface"
                        1 -> "watchapp"
                        else -> "unknown"
                    },
                )
        }
    }

    private fun action(action: String, uuid: String) = Bundle().apply {
        putString(KEY_ACTION, action)
        putString(KEY_WATCHAPP_UUID, uuid)
    }

    /**
     * The caller's tuples as a PebbleKit 2 dictionary: per key, a type name
     * and a value, integers always carried as a long whatever their width.
     * Keys are unsigned on the wire and written that way.
     */
    private fun toDictionary(tuples: JSONArray): Bundle = Bundle().apply {
        for (i in 0 until tuples.length()) {
            val t = tuples.getJSONObject(i)
            val key = (t.getLong("key") and 0xffffffffL).toString()
            when (val type = t.getString("type")) {
                "string" -> {
                    putString("${key}_TYPE", "String")
                    putString("${key}_VALUE", t.getString("value"))
                }
                "bytes" -> {
                    putString("${key}_TYPE", "ByteArray")
                    putByteArray("${key}_VALUE", Base64.decode(t.getString("value"), Base64.NO_WRAP))
                }
                else -> {
                    val bits = t.getInt("length") * 8
                    putString("${key}_TYPE", if (type == "uint") "UInt$bits" else "Int$bits")
                    putLong("${key}_VALUE", t.getLong("value"))
                }
            }
        }
    }

    /**
     * A dictionary CoreApp delivered, as the same tuples a send takes, in key
     * order. An integer carries the width CoreApp gave it, which is not
     * always the width the watchapp wrote: CoreApp decodes every integer
     * from the watch to 64 bits and hands it on as 32, so a 1-byte value
     * arrives here as 4. Sign and value survive. An entry of a type this
     * does not know is left out and logged, as the client library does.
     */
    internal fun toTuples(dictionary: Bundle): JSONArray {
        val keys = dictionary.keySet()
            .filter { it.endsWith("_TYPE") }
            .mapNotNull { it.removeSuffix("_TYPE").toLongOrNull() }
            .sorted()
        val out = JSONArray()
        for (key in keys) {
            val type = dictionary.getString("${key}_TYPE")
            val valueKey = "${key}_VALUE"
            val tuple = JSONObject().put("key", key)
            when (type) {
                "String" -> tuple.put("type", "string").put("value", dictionary.getString(valueKey).orEmpty())
                "ByteArray" -> tuple.put("type", "bytes").put(
                    "value",
                    Base64.encodeToString(dictionary.getByteArray(valueKey) ?: ByteArray(0), Base64.NO_WRAP),
                )
                "Int8", "Int16", "Int32", "UInt8", "UInt16", "UInt32" -> tuple
                    .put("type", if (type.startsWith("U")) "uint" else "int")
                    .put("length", type.substringAfter("Int").toInt() / 8)
                    .put("value", dictionary.getLong(valueKey))
                else -> {
                    Log.w(TAG, "Inbound tuple $key has unknown type $type; left out")
                    continue
                }
            }
            out.put(tuple)
        }
        return out
    }

    /**
     * One binding to CoreApp's PebbleKit 2 service, held for the length of
     * one call and used for every request the call makes.
     *
     * Blocks the calling thread, which must not be the main thread: the
     * binding callbacks arrive there.
     */
    private class Link(context: Context) : Closeable {
        private val binding = ServiceBinding { Connection(context) }

        inline fun bind(failed: (WatchFailure) -> Nothing): UniversalRequestResponse {
            val service = try {
                binding.acquire()
            } catch (e: SecurityException) {
                Log.w(TAG, "PebbleKit 2 service binding denied", e)
                failed(WatchFailure(CONFIGURATION, "permission to connect to the Pebble app was denied."))
            }
            return service ?: failed(WatchFailure.binding)
        }

        fun request(
            bound: UniversalRequestResponse,
            data: Bundle,
            timeoutMs: Long = REQUEST_TIMEOUT_MS,
        ): Bundle? {
            return try {
                val reply = Reply()
                bound.request(data, reply)
                reply.await(timeoutMs).also {
                    if (it == null) Log.w(TAG, "No PebbleKit 2 answer within $timeoutMs ms")
                }
            } catch (e: RemoteException) {
                Log.w(TAG, "PebbleKit 2 request failed", e)
                binding.close()
                null
            }
        }

        override fun close() = binding.close()
    }

    private sealed interface Answer {
        data object Success : Answer
        /** No results bundle at all. */
        data object Malformed : Answer
        data object NoWatch : Answer
        /** One result per watch. Missing or unknown kinds are not proof of non-delivery. */
        data class Failure(val types: List<String?>) : Answer
    }

    /**
     * CoreApp answers with one result per watch it tried. Any watch reporting
     * success is enough. Otherwise preserve every failure: an unavailable
     * watch does not make an unanswered send on another watch safe to repeat.
     */
    private fun interpret(what: String, uuid: String, reply: Bundle): Answer {
        val results = reply.getBundle(KEY_TRANSMISSION_RESULTS) ?: return Answer.Malformed
        val types = results.keySet().map { results.getBundle(it)?.getString(KEY_RESULT_TYPE) }
        if (types.isEmpty() || types.all { it == "FAILED_WATCH_NOT_CONNECTED" }) return Answer.NoWatch
        if ("SUCCESS" in types) {
            Log.i(TAG, "$what $uuid: success")
            return Answer.Success
        }
        Log.w(TAG, "$what $uuid: $types")
        return Answer.Failure(types)
    }

    private class Connection(private val context: Context) :
        ServiceConnection, ServiceBinding.Attempt<UniversalRequestResponse> {
        private val settled = CountDownLatch(1)

        @Volatile
        override var current: UniversalRequestResponse? = null
            private set

        override fun connect() {
            val intent = Intent(SERVICE_ACTION).setPackage(Watch.COREAPP_PACKAGE)
            if (!context.bindService(intent, this, Context.BIND_AUTO_CREATE)) {
                Log.w(TAG, "CoreApp has no PebbleKit 2 service to bind")
            } else if (!settled.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "PebbleKit 2 service did not bind within $BIND_TIMEOUT_MS ms")
            }
        }

        override fun close() {
            // Required even when bindService returned false.
            try {
                context.unbindService(this)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "PebbleKit 2 connection was already gone", e)
            }
        }

        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            current = binder?.let(UniversalRequestResponse.Stub::asInterface)
            settled.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            current = null
            settled.countDown()
        }

        override fun onNullBinding(name: ComponentName?) = onServiceDisconnected(name)
        override fun onBindingDied(name: ComponentName?) = onServiceDisconnected(name)
    }

    private class Reply : SendDataCallback.Stub() {
        private val answered = CountDownLatch(1)
        private val bundle = AtomicReference<Bundle?>()

        fun await(timeoutMs: Long): Bundle? {
            answered.await(timeoutMs, TimeUnit.MILLISECONDS)
            return bundle.get()
        }

        override fun onResult(result: Bundle?) {
            bundle.set(result)
            answered.countDown()
        }
    }
}
