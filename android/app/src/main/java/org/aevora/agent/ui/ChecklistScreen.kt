package org.aevora.agent.ui

import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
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

/** Reads every fact the checklist shows (also counted on the main screen's Setup card); call off the main thread. */
internal fun gatherSetupFacts(app: AgentApplication, hostsHub: Boolean): SetupFacts = SetupFacts(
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

private fun Light.tone(): StatusTone = when (this) {
    Light.GREEN -> StatusTone.OK
    Light.AMBER -> StatusTone.WARN
    Light.RED -> StatusTone.ERROR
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
            facts = withContext(Dispatchers.IO) { gatherSetupFacts(app, host) }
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

    AevoraScreen(
        title = "Setup checklist",
        subtitle = "Aevora Agent",
        bottomBar = {
            message?.let { Text(it, color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.bodyMedium) }
            Button(onClick = onClose, modifier = Modifier.fillMaxWidth().height(48.dp)) { Text("Close") }
        },
    ) {
        InfoCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("This device hosts the Hub", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Switch(checked = hostsHub == true, enabled = hostsHub != null, onCheckedChange = { on ->
                    hostsHub = on
                    facts = null
                    scope.launch { withContext(Dispatchers.IO) { app.store.hostsHub = on } }
                })
            }
        }
        val current = facts
        if (current == null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text("Checking...", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            for (section in checklist(current)) {
                SectionHeader(section.title)
                InfoCard {
                    section.rows.forEachIndexed { i, row ->
                        if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        RowView(row) { f -> fix(f) }
                    }
                }
            }
            if (current.hostsHub) HubControls(current, { runHub(it) }) { copy(context, it) }
        }
    }
}

/** One check: a coloured status icon, the title and reason, and a tonal button for its fix. */
@Composable
private fun RowView(row: CheckRow, onFix: (Fix) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        StatusIcon(row.light.tone(), row.light.word)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(row.title, style = MaterialTheme.typography.titleSmall)
            Text(row.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val fix = row.fix
        val label = row.fixLabel
        if (fix != null && label != null) FilledTonalButton(onClick = { onFix(fix) }) { Text(label) }
    }
}

@Composable
private fun CommandLine(text: String, onCopy: (String) -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
        Text(text, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(12.dp))
    }
    FilledTonalButton(onClick = { onCopy(text) }) { Text("Copy") }
}

/** The Termux buttons, the one-time steps that let them work, and the first-install command. */
@Composable
private fun HubControls(facts: SetupFacts, onRun: (HubAction) -> Unit, onCopy: (String) -> Unit) {
    val termux = "com.termux" in facts.installed
    SectionHeader("Hub on this device")
    if (termux && !facts.runCommandGranted) {
        InfoCard {
            Text("Let this app run the Hub's scripts in Termux (once):", style = MaterialTheme.typography.titleSmall)
            Text("1. In Termux, run this line:")
            CommandLine(TermuxCommands.ALLOW_EXTERNAL_APPS, onCopy)
            Text("2. Tap Allow on the Termux commands row above and accept \"Run commands in Termux environment\".")
        }
    }
    InfoCard {
        Text("Hub commands (run in Termux, only when you tap them)", style = MaterialTheme.typography.titleSmall)
        val enabled = termux && facts.runCommandGranted
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            for (action in HubAction.entries) {
                OutlinedButton(enabled = enabled, onClick = { onRun(action) }, modifier = Modifier.fillMaxWidth()) { Text(action.label) }
            }
        }
        Text(
            "Install / update and Hub status open a Termux window. If a button seems to do nothing, check step 1 above " +
                "(allow-external-apps=true).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (facts.hub is HubHealth.Down) {
        InfoCard {
            Text("First install only: if ~/aevora-hub is missing, run this in Termux before Install / update Hub:")
            CommandLine(TermuxCommands.CLONE, onCopy)
        }
    }
}
