package io.github.ealang.assistantmcp.mcp.pebble

import io.github.ealang.assistantmcp.mcp.pebble.WatchCode.*

/** Stable wire names. The code describes recovery, not whether the socket closes. */
enum class WatchCode {
    BAD_REQUEST, CONFIGURATION, UNAVAILABLE, REJECTED, DELIVERY_UNKNOWN, SUPERSEDED,
}

data class WatchFailure(val code: WatchCode, val why: String, val fatal: Boolean = false) {
    internal fun unsent() = copy(why = "$why The message was not sent.")

    companion object {
        val binding = WatchFailure(
            WatchCode.UNAVAILABLE,
            "could not connect to the Pebble app after two attempts.",
            fatal = true,
        )
    }
}

/** With no ACK, report the failure that most constrains replay of the payload. */
internal fun sendFailure(types: List<String?>): WatchFailure =
    types.map { sendFailure(it) }.maxBy {
        when (it.code) {
            DELIVERY_UNKNOWN -> 3
            REJECTED -> 2
            CONFIGURATION -> 1
            else -> 0
        }
    }

private fun sendFailure(type: String?): WatchFailure = when (type) {
    "FAILED_WATCH_NOT_CONNECTED" -> WatchFailure(UNAVAILABLE, "no watch is connected.")
    "FAILED_DIFFERENT_APP_OPEN" -> WatchFailure(
        UNAVAILABLE,
        "the app is not open on the watch, or it does not name this app as " +
            "its Android companion. The message was not delivered.",
    )
    "FAILED_WATCH_NACKED" -> WatchFailure(REJECTED, "NACK — the watch received the message and refused it.")
    "FAILED_NO_PERMISSIONS" -> WatchFailure(
        CONFIGURATION,
        "the Pebble app refused the send. The watchapp must name this app as its Android " +
            "companion, and the user must allow it in the Pebble app if asked.",
    )
    "FAILED_TIMEOUT" -> WatchFailure(
        DELIVERY_UNKNOWN, "no answer from the watch within 10s. The message may or may not have arrived.",
    )
    else -> WatchFailure(DELIVERY_UNKNOWN, "the Pebble app did not confirm delivery.")
}
