# Android Assistant MCP

![icon](art/icons/launcher-50pct.png)

An MCP server that runs locally on an Android phone. Allows an AI assistant
to control media and apps, set timers, get the phone's location, drive a
Pebble watch, etc.

Install the [latest release](https://github.com/ealang/android-assistant-mcp/releases).

## Design

Rather than hardcoding support for any particular app, the MCP server
exposes generic Android automation interfaces (intents, content providers, media
sessions, etc.). Knowledge of how to drive specific apps is recorded in
[skill files](skills).

## Agent skill file library

**Android apps:**

| App | What works |
|---|---|
| ✅ [Pocket Casts](skills/android-apps/pocket-casts.md) | playback, queue editing, catalogue search, downloads, feed refresh; screen locked |
| ✅ [Podcast Addict](skills/android-apps/podcast-addict.md) | playback, chapters, downloads, feed refresh; no search, queue editing limited; screen locked |
| ✅ [Simple Radio](skills/android-apps/simple-radio.md) | playback, any station by name, favourites, recents; screen locked |
| ✅ [Libro.fm](skills/android-apps/librofm.md) | playback, any owned book, catalogue search, speed; screen locked |
| ✅ [AIMP](skills/android-apps/aimp.md) | playback, library, playlists; no speed, no queue editing; screen locked |
| ✅ [Smart AudioBook Player](skills/android-apps/smart-audiobook.md) | playback, any book in the library, jumps; no seek, no speed; screen locked |
| ✅ [Audible](skills/android-apps/audible.md) | playback, any book, chapters, speed; screen locked |
| ✅ [Google Maps](skills/android-apps/google-maps.md) | start navigation, screen must be unlocked to start; cannot end it |
| 🟡 [YouTube Music](skills/android-apps/youtube-music.md) | playback by URL only, like; no search; screen locked |
| 🟡 [Substack](skills/android-apps/substack.md) | playback of recent posts, queue editing, speed; no search, no older posts; screen locked |
| 🟡 [YouTube](skills/android-apps/youtube.md) | playback by URL; launch needs the phone unlocked, then transport screen locked |
| 🟡 [Samsung Clock](skills/android-apps/samsung-clock.md) | timers, alarms, silence a ringing timer; cannot dismiss, snooze or cancel alarms; screen locked |
| 🟡 [Sleep as Android](skills/android-apps/sleep-as-android.md) | create alarms; cannot read or change them |

**Pebble watchapps:**

| App | What works | Required Pebble app |
|---|---|---|
| ✅ [Agent Timer](skills/pebble-apps/agent-timer.md) | start a timer on the watch | [Pebble Appstore](https://apps.repebble.com/a8e93aeb045440408d0543c0) |

## Tools

Tool families can be individually enabled in the app.

- **Generic Android**
  - **Inspect** — shows what an installed app exposes.
  - **Intents** — dry-run and send intents to any app. See
    [app launch](skills/app-launch.md) and
    [timers and alarms](skills/alarms-and-timers.md).
  - **Content providers** — read app state and call provider methods.
  - **Media** — browse, search, play and control any app with a media
    session. See [media control](skills/media-control.md) and
    [media discovery](skills/media-discovery.md).
- **Files** — upload, download and manage files in a private temporary
  folder and in folders you add in the app. See [files](skills/files.md).
- **Phone** — location, find my phone, volume, flashlight and
  notifications.
- **Pebble watch** — launch a watchapp and exchange messages with it;
  needs the Pebble companion app on the phone. See
  [Pebble watch control](skills/pebble-watch-control.md).

## Setting up

[Reference integration](https://gist.github.com/ealang/d9ab94d76cd7f59f20587f94956a781c) using [Pebble Index](https://repebble.com/index) to send messages to an AI assistant.

Give the agent only the skill files for the apps you use. The recommended way
is a personal skill file, or a section of your own agent instructions,
that links the files for your apps and adds your preferences: which
podcast app is *the* podcast app, the usual navigation mode, what a bare
"set a timer" should mean, etc.

The app runs a plain HTTP server on the phone. The traffic is unencrypted,
so it is meant to be reached over a VPN rather than an open network. [Tailscale](https://play.google.com/store/apps/details?id=com.tailscale.ipn)
is recommended.

### PebbleKit 2 message cache (prototype)

Use authenticated HTTP at `/pebblekit2/cache/{watchapp-uuid}`, with the
Pebble feature enabled. Management needs no connected watch. Send a JSON
object with Content-Length (max 8 MiB) on PUT.

- PUT /config: `{"request_key":10500,"response_key":10501,"status_key":10502}`
  (three distinct unsigned AppMessage keys). GET reads it; DELETE disables
  interception without deleting data. Registration persists across restarts.
- PUT /messages: `{"map/0/1":[{"key":10503,"type":"string","value":"Hello"}]}`.
  Each logical name (1–160 UTF-8 bytes, no NUL) maps to one send-tool tuple
  array. Validate the whole batch before replacing entries, one file at a
  time. Payload keys must be unique and exclude the two response headers.
- GET /messages lists names, stored JSON byte counts and expiry timestamps
  in Unix milliseconds. DELETE clears the app's data, not its registration.
  Append a percent-encoded name to GET a single entry or DELETE it.

The watch sends the name as a string under request_key. The listener
intercepts that message instead of enqueuing it. A transport ACK means the
lookup was queued. A separate AppMessage echoes the name under response_key
and gives uint16 status 200 plus the stored tuples, or 404 without payload.
A malformed request or full worker queue is NACKed. Budget for the watch's
actual inbox including headers and handle a missing reply with a timeout.
Other messages, streams and app events continue normally.

Entries use private evictable storage and expire 24 hours after writing;
reads do not extend that. Reads check expiry; uploads sweep old entries.
Use a fresh name for each revision if late replies could be ambiguous.
