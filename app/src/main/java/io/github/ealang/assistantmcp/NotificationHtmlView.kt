package io.github.ealang.assistantmcp

import android.graphics.Color
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.ealang.assistantmcp.mcp.generic.NotificationHtml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A document, not a browser. Keep the title and Close button outside the HTML. */
@Composable
internal fun NotificationHtmlView(id: String, fallback: @Composable () -> Unit) {
    val context = LocalContext.current
    val color = LocalContentColor.current.toArgb() and 0xffffff
    var failed by remember { mutableStateOf(false) }
    val page by produceState<String?>(null, id, color) {
        value = withContext(Dispatchers.IO) {
            NotificationHtml(context.cacheDir).read(id)?.let { document(it, color) }
        }
        if (value == null) failed = true
    }
    if (failed) return fallback()
    val html = page ?: return

    AndroidView<View>(
        modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
        factory = { ctx ->
            try {
                WebView(ctx).apply {
                    setBackgroundColor(Color.TRANSPARENT)
                    settings.apply {
                        javaScriptEnabled = false
                        allowFileAccess = false
                        allowContentAccess = false
                        blockNetworkLoads = true
                        setGeolocationEnabled(false)
                    }
                    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                    setDownloadListener { _, _, _, _, _ -> }
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

                        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                            failed = true
                            return true
                        }
                    }
                    loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
                }
            } catch (_: RuntimeException) {
                // System WebView may be disabled or unavailable.
                failed = true
                View(ctx)
            }
        },
        onRelease = { (it as? WebView)?.destroy() },
    )
}

// Policy comes before all caller content. In particular, blocking network loads
// alone would still allow forms, frames, and access to non-network resources.
private fun document(body: String, color: Int) = """
    <!doctype html><meta charset="utf-8">
    <meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data:; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
    <meta name="viewport" content="width=device-width,initial-scale=1">
    <style>
      body { margin:0; color:#${"%06x".format(color)}; font:16px/1.45 sans-serif; overflow-wrap:anywhere }
      img,svg { max-width:100%; height:auto }
      pre { white-space:pre-wrap }
      :first-child { margin-top:0 }
    </style>
""".trimIndent() + body
