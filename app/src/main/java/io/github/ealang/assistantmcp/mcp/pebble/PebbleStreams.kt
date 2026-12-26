package io.github.ealang.assistantmcp.mcp.pebble

import android.content.Context
import io.github.ealang.assistantmcp.mcp.Preflight
import org.json.JSONArray
import org.json.JSONObject

/**
 * Streams to watchapps over PebbleKit 2: the send and receive tools' own
 * machinery, held open for one caller instead of set up per call.
 *
 * A stream is both the reader of [WatchInbox] and the sender, and the
 * latest caller for that UUID has each. A later receive call, send call
 * or stream for the same app ends this one.
 */
class PebbleStreams(private val context: Context) : WatchStreams {

    override fun open(app: String, maxAgeMs: Long, launch: Boolean): WatchStreams.Opening {
        val uuid = Watch.resolve(app)
            ?: return WatchStreams.Opening.Refused("\"$app\" is not a UUID.")
        val problem = if (launch) Preflight.watch(context) else Preflight.pebbleApp(context)
        if (problem != null) return WatchStreams.Opening.Refused(problem)

        val claim = WatchInbox.stream(uuid, maxAgeMs)
        val session = PebbleKit2.Session(context, uuid, claim)
        if (launch) {
            val result = try {
                session.open()
            } catch (e: Exception) {
                session.close()
                throw e
            }
            if (result is PebbleKit2.Launch.Failed) {
                session.close()
                return WatchStreams.Opening.Refused(result.why)
            }
        }
        return WatchStreams.Opening.Ready(Stream(claim, session))
    }

    private class Stream(
        private val claim: WatchInbox.Claim,
        private val session: PebbleKit2.Session,
    ) : WatchStream {

        override fun send(tuples: JSONArray): String? {
            val wire = when (val checked = Watch.toWire(tuples)) {
                is Watch.Wire.Ready -> checked.tuples
                is Watch.Wire.Unsendable ->
                    return "not sent: ${checked.why}. Every tuple needs key, type and value."
            }
            return when (val result = session.send(wire)) {
                PebbleKit2.Send.Acknowledged -> null
                is PebbleKit2.Send.Failed -> result.why
                PebbleKit2.Send.NotOpen ->
                    "the app is not open on the watch, or it does not name this app as " +
                        "its Android companion. The message was not delivered."
            }
        }

        override fun next(): JSONObject? {
            while (true) {
                val batch = claim.take(WAIT_MS) ?: return null
                if (batch.getJSONArray("events").length() > 0 || batch.getInt("dropped") > 0) return batch
            }
        }

        override fun close() = session.close()
    }

    private companion object {
        /** How long one wait on the inbox lasts before the next begins. */
        const val WAIT_MS = 600_000L
    }
}
