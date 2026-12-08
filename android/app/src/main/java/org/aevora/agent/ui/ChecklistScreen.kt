package org.aevora.agent.ui

import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.aevora.agent.AgentApplication
import org.aevora.agent.service.AgentAccessibilityService
import org.aevora.agent.service.NotificationService
import org.aevora.agent.setup.CheckRow
import org.aevora.agent.setup.Fix
import org.aevora.agent.setup.HubAction
import org.aevora.agent.setup.HubHealth
import org.aevora.agent.setup.Light
import org.aevora.agent.setup.SETUP_APPS
import org.aevora.agent.setup.SetupFacts
import org.aevora.agent.setup.TermuxCommands
import org.aevora.agent.setup.checklist

private const val RECHECK_MS = 10_000L

/** Loopback only (the network security config allows cleartext to 127.0.0.1 and nothing else). */
private val healthClient: OkHttpClient by lazy {
    OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).readTimeout(2, TimeUnit.SECONDS).build()
}

private fun fetchHealth(): HubHealth = try {
    healthClient.newCall(Request.Builder().url(HubHealth.URL).build()).execute().use { response ->
        HubHealth.parse(response.code, response.body?.string())
    }
} catch (e: IOException) {
    HubHealth.Down(HubHealth.NOT_ANSWERING)
}

private fun installed(context: Context, packageName: String): Boolean = try {
    context.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
    true
} catch (e: PackageManager.NameNotFoundException) {
    false
}

/** Reads every fact the checklist shows; call off the main thread. */
private fun gather(app: AgentApplication, hostsHub: Boolean): SetupFacts = SetupFacts(
    hostsHub = hostsHub,
    installed = SETUP_APPS.map { it.packageName }.filter { installed(app, it) }.toSet(),
    notificationAccess = NotificationService.state(app),
    accessibility = AgentAccessibilityService.turnedOn(app),
    screenLockSecure = app.getSystemService(KeyguardManager::class.java).isDeviceSecure,
    batteryUnrestricted = app.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(app.packageName),
    picklistSeen = app.store.picklistSeen,
    pairedAs = app.store.pairing?.deviceId,
    link = app.linkState.value,
    agentOff = app.store.kill,
    runCommandGranted = TermuxRunner.granted(app),
    hub = if (hostsHub) fetchHealth() else null,
)

private fun Light.color(): Color = when (this) {
    Light.GREEN -> Color(0xFF2E7D32)
    Light.AMBER -> Color(0xFFF9A825)
    Light.RED -> Color(0xFFC62828)
}

private fun copy(context: Context, text: String) {
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Termux command", text))
}

/**
 * Setup checklist: a light, a one-line reason and one fix button per row. Re-checks on every resume
 * ([resumes]) and every 10 s while the screen is in front ([visible]). The Hub buttons send fixed
 * Termux commands, and only from a tap here.
 */
@Composable
fun ChecklistScreen(
    app: AgentApplication,
    resumes: Int,
    visible: Boolean,
    onPicklist: () -> Unit,
    onMainScreen: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var hostsHub by remember { mutableStateOf<Boolean?>(null) }
    var facts by remember { mutableStateOf<SetupFacts?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var recheck by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) { hostsHub = withContext(Dispatchers.IO) { app.store.hostsHub } }
    LaunchedEffect(resumes, visible, hostsHub, recheck) {
        val host = hostsHub ?: return@LaunchedEffect
        while (visible) {
            facts = withContext(Dispatchers.IO) { gather(app, host) }
            delay(RECHECK_MS)
        }
    }

    val askRunCommand = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { recheck++ }

    fun runHub(action: HubAction) {
        message = TermuxRunner.run(context, action) ?: "Sent to Termux: ${action.label}."
        scope.launch {
            delay(3_000)
            recheck++
        }
    }

    fun fix(f: Fix) {
        when (f) {
            is Fix.OpenStore -> if (!SettingsLinks.storePage(context, f.url)) message = "No app opens ${f.url}"
            Fix.NotificationAccess -> SettingsLinks.notificationAccess(context)
            Fix.RestartReader -> {
                NotificationService.restart(context)
                scope.launch {
                    delay(1_500)
                    recheck++
                }
            }
            Fix.Accessibility -> SettingsLinks.accessibility(context)
            Fix.ScreenLock -> SettingsLinks.screenLock(context)
            Fix.BatterySettings -> SettingsLinks.batteryOptimisation(context)
            Fix.Picklist -> onPicklist()
            Fix.MainScreen -> onMainScreen()
            Fix.RunCommandPermission -> askRunCommand.launch(TermuxRunner.PERMISSION)
            is Fix.Hub -> runHub(f.action)
        }
    }

    Column(
        Modifier.fillMaxSize().padding(24.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Setup checklist", style = MaterialTheme.typography.headlineSmall)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Switch(checked = hostsHub == true, enabled = hostsHub != null, onCheckedChange = { on ->
                hostsHub = on
                facts = null
                scope.launch { withContext(Dispatchers.IO) { app.store.hostsHub = on } }
            })
            Text("This device hosts the Hub")
        }
        val current = facts
        if (current == null) {
            Text("Checking...")
        } else {
            for (section in checklist(current)) {
                Text(section.title, style = MaterialTheme.typography.titleMedium)
                section.rows.forEach { RowView(it) { f -> fix(f) } }
            }
            if (current.hostsHub) HubControls(current, { runHub(it) }) { copy(context, it) }
        }
        message?.let { Text(it, color = MaterialTheme.colorScheme.secondary) }
        Button(onClick = onClose) { Text("Close") }
    }
}

@Composable
private fun RowView(row: CheckRow, onFix: (Fix) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(14.dp).background(row.light.color(), CircleShape))
        Column(Modifier.weight(1f)) {
            Text("${row.title}: ${row.light.word}")
            Text(row.reason, style = MaterialTheme.typography.bodySmall)
        }
        val fix = row.fix
        val label = row.fixLabel
        if (fix != null && label != null) OutlinedButton(onClick = { onFix(fix) }) { Text(label) }
    }
}

@Composable
private fun CommandLine(text: String, onCopy: (String) -> Unit) {
    Text(text, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = { onCopy(text) }) { Text("Copy") }
}

/** The Termux buttons, the one-time steps that let them work, and the first-install command. */
@Composable
private fun HubControls(facts: SetupFacts, onRun: (HubAction) -> Unit, onCopy: (String) -> Unit) {
    val termux = "com.termux" in facts.installed
    if (termux && !facts.runCommandGranted) {
        Text("Let this app run the Hub's scripts in Termux (once):", style = MaterialTheme.typography.titleSmall)
        Text("1. In Termux, run this line:")
        CommandLine(TermuxCommands.ALLOW_EXTERNAL_APPS, onCopy)
        Text("2. Tap Allow on the Termux commands row above and accept \"Run commands in Termux environment\".")
    }
    Text("Hub commands (run in Termux, only when you tap them)", style = MaterialTheme.typography.titleSmall)
    val enabled = termux && facts.runCommandGranted
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        for (action in HubAction.entries) {
            OutlinedButton(enabled = enabled, onClick = { onRun(action) }) { Text(action.label) }
        }
    }
    Text(
        "Install / update and Hub status open a Termux window. If a button seems to do nothing, check step 1 above " +
            "(allow-external-apps=true).",
        style = MaterialTheme.typography.bodySmall,
    )
    if (facts.hub is HubHealth.Down) {
        Text("First install only: if ~/aevora-hub is missing, run this in Termux before Install / update Hub:")
        CommandLine(TermuxCommands.CLONE, onCopy)
    }
}
