package org.aevora.agent.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.aevora.agent.AgentApplication

private data class LauncherApp(val packageName: String, val label: String, val heuristic: Boolean)

/**
 * Banking and payment apps: lists the launcher apps (visible through the manifest's MAIN/LAUNCHER
 * `<queries>`), pre-ticks those the taxonomy heuristic matches (always treated as sensitive) and
 * lets the owner tick more. Saved locally; Done marks the screen as seen.
 */
@Composable
fun PicklistScreen(app: AgentApplication, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    var apps by remember { mutableStateOf<List<LauncherApp>?>(null) }
    var ticked by remember { mutableStateOf(emptySet<String>()) }

    LaunchedEffect(Unit) {
        val (listed, stored) = withContext(Dispatchers.IO) {
            val pm = app.packageManager
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val found = pm.queryIntentActivities(launcher, 0)
                .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
                .filter { it.first != app.packageName }
                .distinctBy { it.first }
                .map { (pkg, label) -> LauncherApp(pkg, label, app.guardian.matchesHeuristic(pkg, label)) }
                .sortedWith(compareByDescending<LauncherApp> { it.heuristic }.thenBy { it.label.lowercase() })
            found to app.store.picklist
        }
        ticked = stored
        apps = listed
    }

    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Banking and payment apps", style = MaterialTheme.typography.headlineSmall)
        Text(
            "The agent never reads or acts while one of these apps is open, and hides their notifications. " +
                "Apps the agent already recognises are ticked and stay on. Tick any others, for example Revolut, " +
                "Monzo or your bank apps.",
            style = MaterialTheme.typography.bodyMedium,
        )
        val listed = apps
        if (listed == null) {
            Text("Loading apps...")
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                items(listed, key = { it.packageName }) { item ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = item.heuristic || item.packageName in ticked,
                            enabled = !item.heuristic,
                            onCheckedChange = { on -> ticked = if (on) ticked + item.packageName else ticked - item.packageName },
                        )
                        Column {
                            Text(item.label)
                            Text(item.packageName, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            Button(onClick = {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        app.store.picklist = ticked // apps not installed now stay ticked
                        app.store.picklistSeen = true
                    }
                    onDone()
                }
            }) { Text("Done") }
        }
    }
}
