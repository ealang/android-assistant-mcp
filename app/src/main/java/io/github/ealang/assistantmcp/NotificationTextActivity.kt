package io.github.ealang.assistantmcp

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.ealang.assistantmcp.ui.AssistantMcpTheme

/**
 * What a tap on an agent notification opens: a dialog over whatever was on
 * screen, with the title and a scrollable plain text or HTML body.
 *
 * The shade cuts a long text short, so the full text does not come from the
 * notification: the tap carries the text and an optional HTML cache reference. The activity itself is
 * a transparent window with nothing in it but the dialog, and closing the
 * dialog finishes it.
 */
class NotificationTextActivity : ComponentActivity() {

    companion object {
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_HTML_ID = "html_id"

        /**
         * The key goes into the data URI because extras do not tell two
         * pending intents apart: without it every notification would open
         * with the text of the one posted last.
         */
        fun intent(context: Context, key: String, title: String, text: String, htmlId: String?): Intent =
            Intent(context, NotificationTextActivity::class.java)
                .setData(Uri.Builder().scheme("notification").appendPath(key).build())
                // A task of its own, replaced by each tap, so the dialog
                // never lands on top of the app's page or of an earlier one.
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_TEXT, text)
                .putExtra(EXTRA_HTML_ID, htmlId)
    }

    private data class Body(val title: String, val text: String, val htmlId: String?)

    private var shown by mutableStateOf(Body("", "", null))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        read(intent)
        setContent {
            AssistantMcpTheme {
                val (title, text, htmlId) = shown
                AlertDialog(
                    onDismissRequest = { finish() },
                    title = { Text(title) },
                    text = {
                        key(shown) {
                            if (htmlId == null) PlainText(text)
                            else NotificationHtmlView(htmlId) { PlainText(text) }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { finish() }) { Text("Close") }
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        read(intent)
    }

    private fun read(intent: Intent) {
        shown = Body(
            intent.getStringExtra(EXTRA_TITLE).orEmpty(),
            intent.getStringExtra(EXTRA_TEXT).orEmpty(),
            intent.getStringExtra(EXTRA_HTML_ID),
        )
    }
}

@Composable
private fun PlainText(text: String) {
    SelectionContainer {
        Text(
            text,
            modifier = Modifier
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState()),
        )
    }
}
