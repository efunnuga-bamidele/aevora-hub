package org.aevora.agent

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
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
import org.aevora.agent.link.NotificationAccess
import org.aevora.agent.link.OkHttpSockets
import org.aevora.agent.link.PairingClient
import org.aevora.agent.link.PairingException
import org.aevora.agent.link.PairingInput
import org.aevora.agent.service.AgentAccessibilityService
import org.aevora.agent.service.AgentControl
import org.aevora.agent.service.NotificationService
import org.aevora.agent.ui.ChecklistScreen
import org.aevora.agent.ui.PicklistScreen
import org.aevora.agent.ui.SettingsLinks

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
            MaterialTheme {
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

        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Aevora Agent", style = MaterialTheme.typography.headlineSmall)
            Text(keyLabel, style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = { showChecklist = true }) { Text("Setup checklist") }
            val p = paired
            if (p == null) {
                Text("Not paired. Scan the pairing QR on the Hub, or paste its pairing code.")
                val problem = input.message
                OutlinedTextField(
                    value = pasted, onValueChange = { pasted = it }, label = { Text("Pairing code (JSON)") },
                    modifier = Modifier.fillMaxWidth(), minLines = 3, isError = problem != null,
                    supportingText = if (problem != null) { { Text(problem) } } else null,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(enabled = !busy, onClick = {
                        scanner.launch(
                            ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                                .setPrompt("Scan the Hub's pairing QR").setBeepEnabled(false).setOrientationLocked(false),
                        )
                    }) { Text("Scan QR") }
                    OutlinedButton(enabled = !busy && input.canPair, onClick = { pair(pasted) }) { Text("Pair") }
                }
            } else {
                Text("Paired as ${p.deviceId}")
                Text(p.hubUrl, style = MaterialTheme.typography.bodySmall)
                Text(if (kill) "Off (kill switch)" else "Link: ${linkState.name.lowercase()}")
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (kill) {
                        Button(onClick = {
                            askNotifications()
                            scope.launch {
                                withContext(Dispatchers.IO) { AgentControl.turnOn(this@MainActivity) }
                                refresh()
                            }
                        }) { Text("Turn on") }
                    } else {
                        Button(onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) { AgentControl.kill(this@MainActivity) }
                                refresh()
                            }
                        }) { Text("Stop") }
                    }
                    OutlinedButton(onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) { AgentControl.unpair(this@MainActivity) }
                            refresh()
                        }
                    }) { Text("Unpair") }
                }
                if (notificationAccess == NotificationAccess.NOT_STARTED) {
                    Text("Notification access is on, but the reader has not started, so the Hub cannot list your notifications.")
                    Button(onClick = {
                        NotificationService.restart(this@MainActivity)
                        scope.launch {
                            delay(1_500)
                            refresh()
                        }
                    }) { Text("Restart reader") }
                }
                if (notificationAccess == NotificationAccess.OFF) {
                    Text("Notification access is off, so the Hub cannot list your notifications.")
                    Button(onClick = { SettingsLinks.notificationAccess(this@MainActivity) }) { Text("Turn on notification access") }
                    Text(
                        "If Android says the setting is restricted: App info > menu (three dots) > Allow restricted settings, then try again.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (!accessibility) {
                    Text("Accessibility is off, so the Hub cannot read the screen, open apps, tap or type.")
                    Button(onClick = { SettingsLinks.accessibility(this@MainActivity) }) { Text("Turn on accessibility") }
                    Text(
                        "If Android says the setting is restricted: App info > menu (three dots) > Allow restricted settings, then try again.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                val share = shareLabel
                Text(
                    if (share == null) "No Aevora Share folder yet, so the Hub cannot list, copy, put or delete files."
                    else "Aevora Share folder: $share. The Hub reaches files in this folder only.",
                )
                OutlinedButton(onClick = { chooseShare.launch(null) }) {
                    Text(if (share == null) "Choose Aevora Share folder" else "Change Aevora Share folder")
                }
                OutlinedButton(onClick = { editPicklist = true }) { Text("Banking and payment apps") }
            }
            message?.let { Text(it, color = MaterialTheme.colorScheme.secondary) }
        }
    }
}
