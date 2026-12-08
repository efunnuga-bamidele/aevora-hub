package org.aevora.agent.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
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

    val listed = apps
    val doneBar: @Composable ColumnScope.() -> Unit = {
        Button(onClick = {
            scope.launch {
                withContext(Dispatchers.IO) {
                    app.store.picklist = ticked // apps not installed now stay ticked
                    app.store.picklistSeen = true
                }
                onDone()
            }
        }, modifier = Modifier.fillMaxWidth().height(48.dp)) { Text("Done") }
    }
    AevoraScreen(
        title = "Banking and payment apps",
        subtitle = "Aevora Agent",
        scroll = false,
        bottomBar = if (listed == null) null else doneBar, // Done only once the apps are listed
    ) {
        Text(
            "The agent never reads or acts while one of these apps is open, and hides their notifications. " +
                "Apps the agent already recognises are ticked and stay on. Tick any others, for example Revolut, " +
                "Monzo or your bank apps.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (listed == null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text("Loading apps...", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            InfoCard(modifier = Modifier.weight(1f), padding = 0.dp) {
                LazyColumn(Modifier.fillMaxSize()) {
                    itemsIndexed(listed, key = { _, item -> item.packageName }) { index, item ->
                        if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = item.heuristic || item.packageName in ticked,
                                enabled = !item.heuristic,
                                onCheckedChange = { on -> ticked = if (on) ticked + item.packageName else ticked - item.packageName },
                            )
                            Column(Modifier.weight(1f)) {
                                Text(item.label, style = MaterialTheme.typography.bodyLarge)
                                Text(item.packageName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}
