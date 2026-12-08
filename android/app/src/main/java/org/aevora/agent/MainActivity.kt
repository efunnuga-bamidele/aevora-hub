package org.aevora.agent

import android.Manifest
import android.os.Build
import android.os.Bundle
import java.text.DateFormat
import java.util.Date
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.aevora.agent.core.DeviceKind
import org.aevora.agent.link.HubPairing
import org.aevora.agent.link.LastError
import org.aevora.agent.link.LinkState
import org.aevora.agent.link.NotificationAccess
import org.aevora.agent.link.OkHttpSockets
import org.aevora.agent.link.PairingClient
import org.aevora.agent.link.PairingException
import org.aevora.agent.link.PairingInput
import org.aevora.agent.service.AgentAccessibilityService
import org.aevora.agent.service.AgentControl
import org.aevora.agent.service.NotificationService
import org.aevora.agent.setup.Light
import org.aevora.agent.setup.checklist
import org.aevora.agent.ui.AevoraScreen
import org.aevora.agent.ui.ChecklistScreen
import org.aevora.agent.ui.InfoCard
import org.aevora.agent.ui.LabelValue
import org.aevora.agent.ui.PicklistScreen
import org.aevora.agent.ui.SectionHeader
import org.aevora.agent.ui.SettingsLinks
import org.aevora.agent.ui.StatusDot
import org.aevora.agent.ui.StatusIcon
import org.aevora.agent.ui.StatusTone
import org.aevora.agent.ui.gatherSetupFacts
import org.aevora.agent.ui.theme.AevoraTheme

/**
 * Pairing, the on/off switch, notification and accessibility access, the Aevora Share folder, the banking-apps
 * picklist (shown after pairing until the owner has been through it once, and from the button below), and the
 * setup checklist (shown once after the first launch, and from its button).
 */
class MainActivity : ComponentActivity() {
    /** Bumped on every resume, so the screen re-reads settings the owner may have changed. */
    private var resumes by mutableIntStateOf(0)

    /** True between onResume and onPause: the setup checklist re-checks only while it is in front. */
    private var inFront by mutableStateOf(false)

    override fun onResume() {
        super.onResume()
        resumes++
        inFront = true
    }

    override fun onPause() {
        inFront = false
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AevoraTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    AgentScreen(application as AgentApplication)
                }
            }
        }
    }

    private fun deviceKind(): DeviceKind =
        if (resources.configuration.smallestScreenWidthDp >= 600) DeviceKind.TABLET else DeviceKind.PHONE

    @Composable
    private fun AgentScreen(app: AgentApplication) {
        val scope = rememberCoroutineScope()
        var keyLabel by remember { mutableStateOf("Loading key...") }
        var paired by remember { mutableStateOf<HubPairing?>(null) }
        var kill by remember { mutableStateOf(false) }
        var pasted by remember { mutableStateOf("") }
        var message by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }
        var picklistSeen by remember { mutableStateOf(true) }
        var editPicklist by remember { mutableStateOf(false) }
        var showChecklist by remember { mutableStateOf(false) }
        var notificationAccess by remember { mutableStateOf(NotificationAccess.ON) }
        var accessibility by remember { mutableStateOf(true) }
        var shareLabel by remember { mutableStateOf<String?>(null) }
        var lastError by remember { mutableStateOf<LastError?>(null) }
        val linkState by app.linkState.collectAsState()

        suspend fun refresh() {
            val (label, p, k) = withContext(Dispatchers.IO) {
                Triple(app.deviceKey.path.label, app.store.pairing, app.store.kill)
            }
            keyLabel = label
            paired = p
            kill = k
            picklistSeen = withContext(Dispatchers.IO) { app.store.picklistSeen }
            notificationAccess = NotificationService.state(this@MainActivity)
            accessibility = AgentAccessibilityService.turnedOn(this@MainActivity)
            shareLabel = withContext(Dispatchers.IO) { app.shareFolder.label() }
            lastError = withContext(Dispatchers.IO) { app.store.lastError }
        }

        val chooseShare = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
            if (tree != null) {
                scope.launch {
                    withContext(Dispatchers.IO) { app.shareFolder.choose(tree) }
                    refresh()
                }
            }
        }

        val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
        fun askNotifications() {
            if (Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        fun pair(text: String) {
            busy = true
            message = null
            scope.launch {
                message = withContext(Dispatchers.IO) {
                    try {
                        val payload = app.pairing.checkInput(text).payload ?: return@withContext PairingInput.NOT_A_PAIRING_CODE
                        PairingClient(app.pairing, OkHttpSockets(), app.store)
                            .pair(payload, app.deviceKey.signer, Build.MODEL, deviceKind())
                        if (AgentControl.start(this@MainActivity)) "Paired." else "Paired. The agent is off: turn it on below."
                    } catch (e: PairingException) {
                        "Pairing failed: ${e.message}"
                    }
                }
                askNotifications()
                refresh()
                busy = false
            }
        }

        val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
            result.contents?.let {
                pasted = it
                pair(it)
            }
        }

        LaunchedEffect(resumes) { refresh() }
        // The Setup card's "n of m checks OK", from the same facts and rows as the checklist.
        var setupCounts by remember { mutableStateOf<Pair<Int, Int>?>(null) }
        LaunchedEffect(resumes) {
            setupCounts = withContext(Dispatchers.IO) {
                val rows = checklist(gatherSetupFacts(app, app.store.hostsHub)).flatMap { it.rows }
                rows.count { it.light == Light.GREEN } to rows.size
            }
        }
        LaunchedEffect(Unit) {
            if (!withContext(Dispatchers.IO) { app.store.checklistSeen }) showChecklist = true
        }

        // Pair is enabled only for text that parses as a pairing code; checked off the main thread.
        val input by produceState(PairingInput(null, null), pasted) {
            value = withContext(Dispatchers.IO) { app.pairing.checkInput(pasted) }
        }

        if (editPicklist || (paired != null && !picklistSeen)) {
            PicklistScreen(app) {
                editPicklist = false
                scope.launch { refresh() }
            }
            return
        }

        if (showChecklist) {
            fun close() {
                showChecklist = false
                scope.launch {
                    withContext(Dispatchers.IO) { app.store.checklistSeen = true }
                    refresh()
                }
            }
            ChecklistScreen(
                app, resumes, inFront,
                onPicklist = { editPicklist = true },
                onMainScreen = { close() },
                onClose = { close() },
            )
            return
        }

        val p = paired
        AevoraScreen(title = "Aevora Agent", subtitle = Build.MODEL) {
            message?.let {
                InfoCard(container = MaterialTheme.colorScheme.secondaryContainer) {
                    Text(it, color = MaterialTheme.colorScheme.onSecondaryContainer)
                }
            }

            lastError?.let { e ->
                // An action the device could not answer (it was answered "error", or the Hub timed out).
                InfoCard(container = MaterialTheme.colorScheme.errorContainer) {
                    Text("Last error", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onErrorContainer)
                    val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(e.at * 1000))
                    Text("$time · ${e.tool} · ${e.exception}", color = MaterialTheme.colorScheme.onErrorContainer)
                    OutlinedButton(onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) { app.store.lastError = null }
                            refresh()
                        }
                    }) { Text("Clear") }
                }
            }

            SectionHeader("Link to the Hub")
            InfoCard {
                if (p == null) {
                    StatusLine(StatusTone.ERROR, "Not paired", Build.MODEL)
                    Text("Not paired. Scan the pairing QR on the Hub, or paste its pairing code.", style = MaterialTheme.typography.bodyMedium)
                    val problem = input.message
                    OutlinedTextField(
                        value = pasted, onValueChange = { pasted = it }, label = { Text("Pairing code (JSON)") },
                        modifier = Modifier.fillMaxWidth(), minLines = 3, isError = problem != null,
                        supportingText = if (problem != null) { { Text(problem) } } else null,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(modifier = Modifier.weight(1f), enabled = !busy, onClick = {
                            scanner.launch(
                                ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                                    .setPrompt("Scan the Hub's pairing QR").setBeepEnabled(false).setOrientationLocked(false),
                            )
                        }) { Text("Scan QR") }
                        OutlinedButton(modifier = Modifier.weight(1f), enabled = !busy && input.canPair, onClick = { pair(pasted) }) { Text("Pair") }
                    }
                } else {
                    val (tone, word) = when {
                        kill -> StatusTone.ERROR to "Off (kill switch)"
                        linkState == LinkState.CONNECTED -> StatusTone.OK to "Connected"
                        linkState == LinkState.STOPPED -> StatusTone.ERROR to "Not connected"
                        linkState == LinkState.CONNECTING -> StatusTone.WARN to "Connecting…"
                        else -> StatusTone.WARN to "Reconnecting…"
                    }
                    StatusLine(tone, word, Build.MODEL)
                    LabelValue("Hub", p.hubUrl)
                }
            }

            SectionHeader("This device")
            InfoCard {
                if (p != null) LabelValue("Paired as", p.deviceId)
                LabelValue("Device key", keyLabel)
                if (p != null) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    val share = shareLabel
                    if (share == null) {
                        Text(
                            "No Aevora Share folder yet, so the Hub cannot list, copy, put or delete files.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    } else {
                        LabelValue("Aevora Share folder", share)
                        Text(
                            "The Hub reaches files in this folder only.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    FilledTonalButton(onClick = { chooseShare.launch(null) }) {
                        Text(if (share == null) "Choose Aevora Share folder" else "Change Aevora Share folder")
                    }
                }
            }

            SectionHeader("Setup")
            InfoCard {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    val counts = setupCounts
                    if (counts != null) {
                        val allOk = counts.first == counts.second
                        StatusIcon(if (allOk) StatusTone.OK else StatusTone.WARN, if (allOk) "All OK" else "Needs attention")
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            counts?.let { "${it.first} of ${it.second} checks OK" } ?: "Checking…",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            "Access, screen lock, battery and the Hub",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    FilledTonalButton(onClick = { showChecklist = true }) { Text("Open") }
                }
                if (p != null) {
                    if (notificationAccess == NotificationAccess.NOT_STARTED) {
                        AttentionRow("Notification access is on, but the reader has not started, so the Hub cannot list your notifications.") {
                            FilledTonalButton(onClick = {
                                NotificationService.restart(this@MainActivity)
                                scope.launch {
                                    delay(1_500)
                                    refresh()
                                }
                            }) { Text("Restart reader") }
                        }
                    }
                    if (notificationAccess == NotificationAccess.OFF) {
                        AttentionRow(
                            "Notification access is off, so the Hub cannot list your notifications.",
                            RESTRICTED_HINT,
                        ) {
                            FilledTonalButton(onClick = { SettingsLinks.notificationAccess(this@MainActivity) }) { Text("Turn on notification access") }
                        }
                    }
                    if (!accessibility) {
                        AttentionRow(
                            "Accessibility is off, so the Hub cannot read the screen, open apps, tap or type.",
                            RESTRICTED_HINT,
                        ) {
                            FilledTonalButton(onClick = { SettingsLinks.accessibility(this@MainActivity) }) { Text("Turn on accessibility") }
                        }
                    }
                }
            }

            SectionHeader("Actions")
            InfoCard {
                if (p != null) {
                    FilledTonalButton(onClick = { editPicklist = true }, modifier = Modifier.fillMaxWidth()) { Text("Banking and payment apps") }
                }
                OutlinedButton(onClick = { showChecklist = true }, modifier = Modifier.fillMaxWidth()) { Text("Setup checklist") }
                if (p != null) {
                    OutlinedButton(onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) { AgentControl.unpair(this@MainActivity) }
                            refresh()
                        }
                    }, modifier = Modifier.fillMaxWidth()) { Text("Unpair") }
                }
            }

            if (p != null) {
                SectionHeader("Kill switch")
                InfoCard {
                    Text(
                        if (kill) "The agent is off. Turn it on to let the Hub reach this device again."
                        else "Stop turns the agent off at once: cards and grants are cancelled and the link closes.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (kill) {
                        Button(onClick = {
                            askNotifications()
                            scope.launch {
                                withContext(Dispatchers.IO) { AgentControl.turnOn(this@MainActivity) }
                                refresh()
                            }
                        }, modifier = Modifier.fillMaxWidth()) { Text("Turn on") }
                    } else {
                        Button(
                            onClick = {
                                scope.launch {
                                    withContext(Dispatchers.IO) { AgentControl.kill(this@MainActivity) }
                                    refresh()
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError,
                            ),
                        ) { Text("Stop") }
                    }
                }
            }
        }
    }

    /** A status dot, a status word and the device it is about. */
    @Composable
    private fun StatusLine(tone: StatusTone, word: String, device: String) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StatusDot(tone, 12.dp)
            Column {
                Text(word, style = MaterialTheme.typography.titleMedium)
                Text(device, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    /** Something that stops the Hub working, with its fix button. */
    @Composable
    private fun AttentionRow(text: String, hint: String? = null, fix: @Composable () -> Unit) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StatusIcon(StatusTone.WARN, "Needs attention", size = 24.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text, style = MaterialTheme.typography.bodyMedium)
                hint?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                fix()
            }
        }
    }

    private companion object {
        const val RESTRICTED_HINT =
            "If Android says the setting is restricted: App info > menu (three dots) > Allow restricted settings, then try again."
    }
}
