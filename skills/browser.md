---
name: android-browser
description: Open a web page or display dynamically generated HTML in the phone's browser without hosting a web server.
---

# Browser

Use `send_intent` to open a page in the browser.
The examples use Chrome (`com.android.chrome`).

## Opening a URL

```
send_intent
{
  "action": "android.intent.action.VIEW",
  "data": "<url>",
  "package": "com.android.chrome",
  "mode": "activity",
  "via_unlock_gate": true
}
```

## Displaying generated HTML

To display a report, interactive chart or other generated
content without hosting a web server, upload an HTML file
to `tmp` (see [files](files.md)) and open the returned
`content://` URI:

```
send_intent
{
  "action": "android.intent.action.VIEW",
  "data": "<uri>",
  "mime_type": "text/html",
  "package": "com.android.chrome",
  "mode": "activity",
  "via_unlock_gate": true
}
```

Prefer self-contained HTML. The browser receives read access
to the individual file, not its containing folder. Inline CSS,
JavaScript and embedded images work without a web server.

Files in `tmp` expire.

## Launching

Both calls bring the browser to the foreground. On a locked
phone, `via_unlock_gate` prompts the user to unlock before
opening the page. See [app launch](app-launch.md).
