package org.aevora.agent.ui

import android.content.ClipboardManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import org.aevora.agent.AgentApplication
import org.aevora.agent.link.BringBackView
import org.aevora.agent.link.ChatGptHandoff
import org.aevora.agent.link.ChatGptHandoff.SendOutcome
import org.aevora.agent.ui.theme.AevoraTheme

/**
 * Bring back, opened from the hand-off notification. Android lets only the app in front read the
 * clipboard, so this screen reads it once, when it first gets focus, and never at any other time.
 * It shows the first lines; the reply goes to the Hub only when the owner taps Send to Claude, and
 * Cancel drops it. Nothing on the clipboard is cleared.
 */
class BringBackActivity : ComponentActivity() {
    private val app get() = application as AgentApplication
    private var session: ChatGptHandoff.BringBack? = null
    private var view by mutableStateOf<BringBackView?>(null)
    private var read by mutableStateOf(false)
    private var waiting by mutableStateOf(true)
    private var busy by mutableStateOf(false)
    private var message by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setHideOverlayWindows(true) // nothing can sit over Send to Claude
        val id = intent.getStringExtra(EXTRA_HANDOFF_ID) ?: return finish()
        session = app.handoff.bringBack(id) { handoffId, text ->
            app.linkSlot?.current()?.sendHandoffReply(handoffId, text) ?: false
        }
        waiting = app.handoff.isWaiting(id)
        setContent { AevoraTheme { Surface(Modifier.fillMaxSize()) { Screen() } } }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        val s = session ?: return
        if (!hasFocus || !s.wantsClipboard) return // read once, on the first focus only
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        s.load(clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString())
        view = s.view
        read = true
    }

    private fun send() {
        val s = session ?: return
        busy = true
        message = null
        Thread {
            val outcome = s.send() // waits for the link, which an action in flight may hold
            runOnUiThread {
                busy = false
                when (outcome) {
                    SendOutcome.SENT -> finish()
                    SendOutcome.NOT_CONNECTED -> message = "Not connected to the Hub. Try again in a moment."
                    SendOutcome.NOT_WAITING -> message = "This hand-off is no longer waiting."
                    SendOutcome.NOTHING_TO_SEND -> message = "The clipboard is empty."
                    SendOutcome.ALREADY_SENT -> finish()
                }
            }
        }.start()
    }

    private fun cancel() {
        session?.cancel()
        finish()
    }

    @androidx.compose.runtime.Composable
    private fun Screen() {
        val shown = view
        AevoraScreen(
            title = "Bring ChatGPT's reply back",
            subtitle = "Aevora Agent",
            bottomBar = {
                message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = { cancel() }, modifier = Modifier.weight(1f).height(48.dp)) { Text("Cancel") }
                    Button(
                        onClick = { send() },
                        enabled = waiting && shown != null && !busy,
                        modifier = Modifier.weight(1f).height(48.dp),
                    ) { Text("Send to Claude") }
                }
            },
        ) {
            when {
                !waiting -> Text("This hand-off is no longer waiting.", style = MaterialTheme.typography.bodyLarge)
                !read -> Text("Reading the clipboard…", style = MaterialTheme.typography.bodyLarge)
                shown == null -> Text(
                    "The clipboard is empty. In ChatGPT, copy the reply, then tap Bring back again.",
                    style = MaterialTheme.typography.bodyLarge,
                )
                else -> {
                    Text("This is on your clipboard. Send it to Claude?", style = MaterialTheme.typography.titleMedium)
                    InfoCard(container = MaterialTheme.colorScheme.surfaceVariant) {
                        Text(shown.preview.joinToString("\n"), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                    }
                    val more = if (shown.moreLines > 0) "${shown.moreLines} more lines, " else ""
                    Text(
                        "$more${shown.chars} characters in all.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (shown.cut) {
                        Text(
                            "Longer than ${ChatGptHandoff.MAX_REPLY_CHARS} characters: only the first part is sent, with a note.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }

    companion object {
        const val EXTRA_HANDOFF_ID = "org.aevora.agent.HANDOFF_ID"
    }
}
