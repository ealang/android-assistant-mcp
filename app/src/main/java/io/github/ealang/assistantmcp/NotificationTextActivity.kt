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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.ealang.assistantmcp.ui.AssistantMcpTheme

/**
 * What a tap on an agent notification opens: a dialog over whatever was on
 * screen, with the notification's title and its whole text, scrollable.
 *
 * The shade cuts a long text short, so the full text does not come from the
 * notification: it rides in the intent the tap fires. The activity itself is
 * a transparent window with nothing in it but the dialog, and closing the
 * dialog finishes it.
 */
class NotificationTextActivity : ComponentActivity() {

    companion object {
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_TEXT = "text"

        /**
         * The key goes into the data URI because extras do not tell two
         * pending intents apart: without it every notification would open
         * with the text of the one posted last.
         */
        fun intent(context: Context, key: String, title: String, text: String): Intent =
            Intent(context, NotificationTextActivity::class.java)
                .setData(Uri.Builder().scheme("notification").appendPath(key).build())
                // A task of its own, replaced by each tap, so the dialog
                // never lands on top of the app's page or of an earlier one.
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_TEXT, text)
    }

    private var shown by mutableStateOf("" to "")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        read(intent)
        setContent {
            AssistantMcpTheme {
                val (title, text) = shown
                AlertDialog(
                    onDismissRequest = { finish() },
                    title = { Text(title) },
                    text = {
                        SelectionContainer {
                            Text(
                                text,
                                modifier = Modifier
                                    .heightIn(max = 420.dp)
                                    .verticalScroll(rememberScrollState()),
                            )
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
        shown = intent.getStringExtra(EXTRA_TITLE).orEmpty() to
            intent.getStringExtra(EXTRA_TEXT).orEmpty()
    }
}
