---
name: pebble-watch-control
description: How to drive any Pebble watchapp. Launch, stop, read what the watch has open, send AppMessages one at a time or as a stream, and read what a companion watchapp sends back.
---

# Driving a Pebble watchapp

## Launch, stop, state

```
pebblekit2_launch_app  {"app": "<watchapp uuid>"}
pebblekit2_stop_app    {"app": "<watchapp uuid>"}
pebblekit2_watch_state {}
```

These three work for any watchapp.

A launch waits, up to ten seconds, for the watch to report the app
running, and fails with what was observed otherwise. If the watch never
reports the app running, ensure the app is installed on the watch and
the UUID is right. A stop is passed to the watch and not confirmed.

`pebblekit2_watch_state` is the read-back for both: the connected
watches, each with its name, platform, firmware and `running`, the open
app's UUID, name and whether it is a watchface or a watchapp. No watch
connected is an empty list.

## Tuples

A send takes `tuples`, the AppMessage: an array of
`{key, type, value}`, `type` one of `int`, `uint`, `string`, `bytes`
(base64). Integers go 4 bytes wide; add `"length": 1` or `2` when a
watchapp reads a narrower value. An empty array is a valid message. A
tuple that does not fit the wire format is refused without being sent.

In both families an ACK means only that the message reached the
watchapp, not how the watchapp responded to it.

## PebbleKit 2 (`pebblekit2_*`)

### Compatibility

Sending and receiving work only for a watchapp that names Assistant
MCP as its Android companion. Use this family whenever it is available:
it needs no ping, says why a send failed, is able to send multiple messages in one
call, and reads what the watchapp sends back.

### Sending to a watchapp

```
pebblekit2_launch_and_send {"app": "<watchapp uuid>", "tuples": [...]}
pebblekit2_send_message    {"app": "<watchapp uuid>", "tuples": [...]}
```

Use `pebblekit2_launch_and_send` whenever the watchapp may not be open.
It opens the app if needed and waits until it can receive messages
before sending.

### Send errors

Both PebbleKit 2 send tools return the error text and `isError: true`.
The code is in `result.structuredContent.code` for an MCP call and
`code` on a WebSocket `failed` or `closed` frame.

| Code | Meaning |
|---|---|
| `BAD_REQUEST` | Invalid arguments, frame or tuples. |
| `CONFIGURATION` | Feature disabled, missing phone app or permission denied. |
| `UNAVAILABLE` | No usable service, watch or watchapp session, or the send budget expired before dispatch. The affected message was not delivered. |
| `REJECTED` | The watch received the message and refused it (NACK). |
| `DELIVERY_UNKNOWN` | The message may have arrived. A repeat could deliver it twice. |
| `SUPERSEDED` | Another caller took ownership for this UUID. |

Only the connection to the phone's Pebble service is retried: two
binding attempts at most, up to five seconds each. An AppMessage
is submitted at most once.

### Several messages in one call

Both tools take `messages` in place of `tuples`:

```
pebblekit2_launch_and_send
{
  "app": "<watchapp uuid>",
  "messages": [
    [{"key": 0, "type": "uint", "value": 1}],
    [{"key": 0, "type": "uint", "value": 2}]
  ],
  "timeout_seconds": 15
}
```

- This is much faster than one call per message.
- Messages are sent in order, each after the watch acknowledged the one
  before.
- `timeout_seconds`, default 15, is the time allowed for the whole
  array.
- If a batch stops, `result.structuredContent.acknowledged` counts the
  acknowledged prefix. The code applies to the next message only.
  Nothing after that message was sent. The text gives the same position,
  for example: "FAILED: the watch acknowledged 11 of 30 messages.
  Message 12 failed: the time allowed ran out before it was sent.
  Nothing after it was sent."
- One send runs at a time per watchapp. A newer send to the same app
  stops one still working through its array: that call returns the
  same error with "a newer send took over" as the reason, and its
  count of acknowledged messages is exact.

### Reading what a watchapp sends

```
pebblekit2_receive_messages
{"app": "<watchapp uuid>", "wait_seconds": 30}
```

returns

```
{"events": [
   {"type": "app_opened", "received_at": "2026-01-05T09:30:00.120-05:00"},
   {"type": "message", "received_at": "2026-01-05T09:30:04.870-05:00",
    "tuples": [{"key": 0, "type": "uint", "length": 1, "value": 3}]},
   {"type": "app_closed", "received_at": "2026-01-05T09:31:10.002-05:00"}],
 "dropped": 0}
```

- Events come in arrival order, for that watchapp only. `tuples` is in
  the form the send tools take. Integers arrive with `"length": 4`
  whatever width the watchapp wrote; the value and its sign are right.
- **Reading empties the queue.** Each event is returned once, to
  whichever call reads it first.
- `wait_seconds` holds the call open until the first event arrives.
  Anything over 600 is treated as 600; to keep listening, call again.
  Nothing is lost between calls. Keep the wait shorter than the
  caller's own request timeout: a caller that gives up first can lose
  the event that arrives next.
- One caller reads at a time per watchapp. A new receive call or stream
  for the same UUID ends a waiting read with "FAILED: a newer caller
  took over." No event is lost to that.
- `max_age_seconds`, default an hour, discards older events instead of
  returning them.
- The queue is memory only and holds 1024 events per watchapp. `dropped`
  counts those lost to that limit since the last read. Events from
  before the app on the phone last restarted are gone.
- The phone acknowledges receipt even if no caller reads the message.
  [Cache requests](#cached-replies) appear in neither receive calls nor
  WebSocket events.
- `app_opened` and `app_closed` bracket a session. `app_closed` is sent
  once, best-effort: a session can end without one.

### Streaming: send and receive on one WebSocket

For a script that drives a watchapp interactively. It is the send and
receive tools over one connection, without a request per message.

```
GET /pebblekit2/send_receive?app=<watchapp uuid>
Authorization: Bearer <token>
```

upgraded to a WebSocket, on the same host and port as `/mcp`. A wrong
token is refused with 401 before the upgrade. Every frame is text, one
JSON object.

```
< {"type": "ready"}
> {"id": 1, "tuples": [{"key": 0, "type": "uint", "length": 1, "value": 3}]}
< {"type": "ack", "id": 1}
< {"type": "events", "events": [...], "dropped": 0}
```

- Connecting opens the watchapp by default (`launch=true`), as
  `pebblekit2_launch_and_send` does.
- Append `&launch=false` to listen without opening the watchapp.
  `ready` means subscribed, not that the app is running. No opening
  event is synthesized. For an app that may already be open,
  `pebblekit2_watch_state` reports what is running.
- `ready` precedes any queued events. Use the socket itself for replies.
- A frame with `tuples` is one message, sent once. The answer echoes
  its `id`: `ack` when the watch acknowledged it, otherwise
  `{"type": "failed", "id": 1, "code": "REJECTED", "error": "..."}`.
  Frames are sent in the order they arrive. An exhausted service bind
  during a send produces `failed` with that id, then `closed`, both
  `UNAVAILABLE`. Other message failures leave the stream open.
- `events` frames carry what `pebblekit2_receive_messages` returns,
  from the same queue, pushed as events arrive.
- The watchapp closing does not close the stream. An `app_closed`
  event is best-effort. Sends while closed fail rather than queueing
  or reopening the app. `app_opened` reports the next opening.
- `max_age_seconds` in the query, default 0: events queued before
  connecting are discarded unless this allows them.
- On launch failure or takeover, the server sends a final `closed`
  frame before closing the socket, for example
  `{"type": "closed", "code": "SUPERSEDED", "error": "..."}`.
- A stream owns both reading and sending for its UUID. It replaces
  a waiting receive or a send at its next message. A new send,
  receive or stream for that UUID ends this stream. Different UUIDs
  can stay subscribed simultaneously.
- The server pings every 15 seconds and closes a connection that does
  not answer.

### Cached replies

A watchapp can request a named AppMessage from the phone without a
running script or an open WebSocket. A script registers the watchapp’s
keys and uploads the replies ahead of time.

Use the same host, port and `Authorization: Bearer <token>` as `/mcp`.
The Pebble feature must be on. No watch needs to be connected to manage
the cache. Both PUTs take a JSON object with `Content-Length` (max 8 MiB).

```
PUT /pebblekit2/cache/<watchapp uuid>/config
{"request_key":10500,"response_key":10501,"status_key":10502}

PUT /pebblekit2/cache/<watchapp uuid>/messages
{"greeting/1":[{"key":10503,"type":"string","value":"Hello"}]}
```

To request this reply, the watchapp sends the string `greeting/1` under
key `10500`. The phone ignores other tuples in that message. Cache
replies do not take over an active stream.

- **ACK** means the phone accepted the request, not that the entry
  exists or that a reply will arrive. Invalid requests or a busy phone
  can result in a NACK.
- **Reply:** A separate AppMessage echoes the name under `10501`.
  Key `10502` is a two-byte unsigned integer: `200` with the stored
  tuples, or `404` without them if the entry is missing, expired,
  evicted or incompatible with the current keys. These are watch
  payload values, not HTTP responses or send error codes. Only the
  name identifies the request, so reusing it can make late replies
  ambiguous.

Register three distinct unsigned 32-bit keys before uploading. Names
are 1–160 UTF-8 bytes without NUL. Each value is a send-tool tuple
array with unique keys excluding the response and status keys. Allow
space in the watchapp’s inbox for the echoed name and status. An invalid
batch changes nothing. Uploads replace only the named entries.

Relative to `/pebblekit2/cache/<watchapp uuid>`:

| Path | GET | DELETE |
|---|---|---|
| `/config` | Registered keys | Stop intercepting requests; keep entries |
| `/messages` | `messages` array of `key`, JSON byte `size` and Unix `expires_at_ms` | Clear entries; keep registration |
| `/messages/greeting%2F1` | Stored `tuples` for a percent-encoded name | Remove that entry |

Registration survives restarts. Android can evict entries at any time.
They expire 24 hours after writing; reading does not extend that time.

## PebbleKit 1 (`pebblekit_*`)

### Compatibility

The legacy API. It reaches any watchapp, and is the only way to send to
one that does not name Assistant MCP as its companion. Nothing can be
read back.

### Sending to a watchapp

One call does the whole job when the watchapp may not be running:

```
pebblekit_launch_and_send
{
  "app": "<watchapp uuid>",
  "ping": [],
  "tuples": [{"key": <key>, "type": "int", "value": <value>}]
}
```

`ping` is sent about once a second until the watch replies, which shows
the app is ready; the payload is then sent exactly once. Take the ping
from the app's file. It is usually `[]`, which is inert for any app
whose handler only reacts to keys it knows.

`pebblekit_send_message {"app", "tuples"}` sends to an app already
running. A message to an app that is not running vanishes without an
error.

If no inert ping is known for an app, use `pebblekit2_launch_app`, then
`pebblekit_send_message`, and accept it as best-effort.
