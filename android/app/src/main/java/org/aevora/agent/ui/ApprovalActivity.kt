package org.aevora.agent.ui

import android.app.KeyguardManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.aevora.agent.AgentApplication
import org.aevora.agent.guardian.ApprovalCard
import org.aevora.agent.guardian.ArgLine
import org.aevora.agent.link.Clock

/**
 * The approval card. It may show over the lock screen, but Approve first asks Android to dismiss
 * the keyguard (PIN, pattern, password or biometric) and approves only once that succeeded; the
 * agent checks again that the device is unlocked before it mints the grant. Deny always works.
 */
class ApprovalActivity : ComponentActivity() {
    private val app get() = application as AgentApplication
    private var message by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val card by app.approvalNotifier.card.collectAsState()
                    val shown = card
                    if (shown == null) {
                        LaunchedEffect(Unit) { finish() }
                    } else {
                        CardScreen(shown)
                    }
                }
            }
        }
    }

    private fun approve(card: ApprovalCard) {
        message = null
        val km = getSystemService(KeyguardManager::class.java)
        if (!km.isKeyguardLocked && !km.isDeviceLocked) return answer { app.approvals.approve(card.requestId) }
        km.requestDismissKeyguard(
            this,
            object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = answer { app.approvals.approve(card.requestId) }
                override fun onDismissCancelled() {
                    message = "Unlock the device to approve."
                }
                override fun onDismissError() {
                    message = "Unlock the device to approve."
                }
            },
        )
    }

    private fun deny(card: ApprovalCard) = answer { app.approvals.deny(card.requestId) }

    /** Answers off the main thread (the action may run straight after an approval). */
    private fun answer(block: () -> Boolean) {
        Thread {
            if (!block()) runOnUiThread { message = "Not approved: unlock the device and try again, or the card has expired." }
        }.start()
    }

    @Composable
    private fun CardScreen(card: ApprovalCard) {
        var now by remember { mutableLongStateOf(Clock.SYSTEM.now()) }
        LaunchedEffect(card.requestId) {
            while (true) {
                now = Clock.SYSTEM.now()
                delay(1_000)
            }
        }
        Column(
            Modifier.fillMaxSize().padding(24.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Approve this action?", style = MaterialTheme.typography.headlineSmall)
            Text(card.action, style = MaterialTheme.typography.titleLarge)
            card.target?.let { Text("To / on: $it", style = MaterialTheme.typography.titleMedium) }
            Text("${card.category}, tier ${card.tier}", style = MaterialTheme.typography.bodyMedium)
            card.args.forEach { ArgRow(it) }
            Text(
                "If you do not answer, this is denied in ${(card.deadline - now).coerceAtLeast(0)} s.",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = { approve(card) }) { Text("Approve") }
                OutlinedButton(onClick = { deny(card) }) { Text("Deny") }
            }
            message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }

    @Composable
    private fun ArgRow(line: ArgLine) {
        var all by remember(line) { mutableStateOf(false) }
        Column {
            Text(line.name, style = MaterialTheme.typography.labelMedium)
            Text(if (all) line.full else line.shown, style = MaterialTheme.typography.bodyLarge)
            if (line.truncated && !all) TextButton(onClick = { all = true }) { Text("Show all") }
        }
    }
}
