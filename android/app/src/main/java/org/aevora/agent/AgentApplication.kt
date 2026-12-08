package org.aevora.agent

import android.app.Application
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import org.aevora.agent.device.AndroidDeviceLock
import org.aevora.agent.device.DataStoreKv
import org.aevora.agent.device.DeviceKey
import org.aevora.agent.device.DeviceKeys
import org.aevora.agent.device.SafShareFolder
import org.aevora.agent.device.KeystoreGrantKey
import org.aevora.agent.device.agentPrefs
import org.aevora.agent.guardian.FileAuditLog
import org.aevora.agent.guardian.Grants
import org.aevora.agent.guardian.Guardian
import org.aevora.agent.link.AgentStore
import org.aevora.agent.link.Approvals
import org.aevora.agent.link.ChatGptHandoff
import org.aevora.agent.link.Clock
import org.aevora.agent.link.ExecutorScheduler
import org.aevora.agent.link.FilesTool
import org.aevora.agent.link.KillSwitch
import org.aevora.agent.link.LinkSlot
import org.aevora.agent.link.LinkState
import org.aevora.agent.link.NotificationsTool
import org.aevora.agent.link.Pairing
import org.aevora.agent.link.ScreenTools
import org.aevora.agent.link.SchemaRules
import org.aevora.agent.service.AgentService
import org.aevora.agent.service.AndroidAppLauncher
import org.aevora.agent.service.AndroidChatGptApp
import org.aevora.agent.service.AndroidNotificationSource
import org.aevora.agent.service.AndroidScreenPort
import org.aevora.agent.ui.ApprovalNotifier
import org.aevora.agent.ui.HandoffNotifier

/** Process-wide singletons. The Keystore and DataStore are touched lazily, off the main thread. */
class AgentApplication : Application() {
    val kv by lazy { DataStoreKv(agentPrefs) }
    val store by lazy { AgentStore(kv) }
    val deviceKey: DeviceKey by lazy { DeviceKeys.load(kv) }
    val guardian by lazy { Guardian(asset("taxonomy.json")) { store.picklist } }
    val pairing by lazy { Pairing(SchemaRules(asset("schema.json")), Clock.SYSTEM) }
    val appVersion: String by lazy { packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown" }

    /** Approval cards and grants live as long as the process; the kill switch voids them. */
    val approvals: Approvals by lazy {
        Approvals(guardian, Grants(KeystoreGrantKey(), Clock.SYSTEM::now), ExecutorScheduler(), Clock.SYSTEM, AndroidDeviceLock(this)) { store.kill }
            .also { it.onChange = { approvalNotifier.changed() } }
    }
    val approvalNotifier: ApprovalNotifier by lazy { ApprovalNotifier(this) { approvals.current() } }
    val notifications by lazy { NotificationsTool(guardian, AndroidNotificationSource(this)) }
    val screen by lazy { ScreenTools(guardian, AndroidScreenPort(this), AndroidAppLauncher(this), packageName) }
    val shareFolder by lazy { SafShareFolder(this, store) }
    val files by lazy { FilesTool(shareFolder) }
    val audit by lazy { FileAuditLog(File(filesDir, "audit.log")) }

    /** One background thread that stops links and answers voided cards, in order, off the main thread. */
    private val linkCloser: Executor by lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "agent-link-close").apply { isDaemon = true } }
    }
    val killSwitch by lazy { KillSwitch(store, approvals, linkCloser) { handoff.endGrant() } }

    /** The ChatGPT hand-off: placed prompts waiting for Bring back, and the Full control grant. */
    val handoff: ChatGptHandoff by lazy {
        ChatGptHandoff(
            store, Clock.SYSTEM, AndroidChatGptApp(this),
            HandoffNotifier(this, { handoff.activeGrant()?.expiresAt }) { AgentService.refresh(this) },
        )
    }

    /** The running service's link, so the kill switch can stop it (AgentControl.kill). */
    @Volatile
    var linkSlot: LinkSlot? = null

    /** The running link's state, for the screen and the tile. */
    val linkState = MutableStateFlow(LinkState.STOPPED)

    private fun asset(name: String) = assets.open(name).use { it.readBytes().toString(Charsets.UTF_8) }
}
