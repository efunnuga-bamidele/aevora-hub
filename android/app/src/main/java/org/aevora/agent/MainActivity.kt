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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.aevora.agent.core.DeviceKind
import org.aevora.agent.link.HubPairing
import org.aevora.agent.link.OkHttpSockets
import org.aevora.agent.link.PairingClient
import org.aevora.agent.link.PairingException
import org.aevora.agent.service.AgentControl

/** Pairing and the on/off switch. Approval cards come in the next slice. */
class MainActivity : ComponentActivity() {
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
        val linkState by app.linkState.collectAsState()

        suspend fun refresh() {
            val (label, p, k) = withContext(Dispatchers.IO) {
                Triple(app.deviceKey.path.label, app.store.pairing, app.store.kill)
            }
            keyLabel = label
            paired = p
            kill = k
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
                        val payload = app.pairing.parsePayload(text)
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

        LaunchedEffect(Unit) { refresh() }

        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Aevora Agent", style = MaterialTheme.typography.headlineSmall)
            Text(keyLabel, style = MaterialTheme.typography.bodyMedium)
            val p = paired
            if (p == null) {
                Text("Not paired. Scan the pairing QR on the Hub, or paste its pairing code.")
                OutlinedTextField(
                    value = pasted, onValueChange = { pasted = it }, label = { Text("Pairing code (JSON)") },
                    modifier = Modifier.fillMaxWidth(), minLines = 3,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(enabled = !busy, onClick = {
                        scanner.launch(
                            ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                                .setPrompt("Scan the Hub's pairing QR").setBeepEnabled(false).setOrientationLocked(false),
                        )
                    }) { Text("Scan QR") }
                    OutlinedButton(enabled = !busy && pasted.isNotBlank(), onClick = { pair(pasted) }) { Text("Pair") }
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
            }
            message?.let { Text(it, color = MaterialTheme.colorScheme.secondary) }
        }
    }
}
