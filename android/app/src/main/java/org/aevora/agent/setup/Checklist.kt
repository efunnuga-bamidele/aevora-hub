package org.aevora.agent.setup

import org.aevora.agent.link.LinkState
import org.aevora.agent.link.NotificationAccess

/** A row's status light, with a word for it so colour is never the only signal. */
enum class Light(val word: String) { GREEN("OK"), AMBER("Check"), RED("Fix") }

/** What a row's one button does; the checklist screen turns each into an Android intent or a Termux command. */
sealed interface Fix {
    data class OpenStore(val url: String) : Fix
    data object NotificationAccess : Fix
    data object RestartReader : Fix
    data object Accessibility : Fix
    data object ScreenLock : Fix
    data object BatterySettings : Fix
    data object Picklist : Fix
    data object MainScreen : Fix
    data object RunCommandPermission : Fix
    data class Hub(val action: HubAction) : Fix
}

data class CheckRow(val id: String, val title: String, val light: Light, val reason: String, val fixLabel: String? = null, val fix: Fix? = null)

enum class AppStore { FDROID, PLAY }

/** Where an app matters: on the device that hosts the Hub, on the others, or on both. */
enum class Where { HUB_HOST, OTHER_DEVICES, BOTH }

data class AppSpec(val id: String, val title: String, val packageName: String, val store: AppStore, val optional: Boolean, val where: Where) {
    val storeUrl: String get() = when (store) {
        AppStore.FDROID -> "https://f-droid.org/packages/$packageName/"
        AppStore.PLAY -> "https://play.google.com/store/apps/details?id=$packageName"
    }
}

/** Every package here is also a `<package>` entry in the manifest's `<queries>` (no QUERY_ALL_PACKAGES). */
val SETUP_APPS = listOf(
    AppSpec("termux", "Termux", "com.termux", AppStore.FDROID, optional = false, Where.HUB_HOST),
    AppSpec("termux_boot", "Termux:Boot", "com.termux.boot", AppStore.FDROID, optional = false, Where.HUB_HOST),
    AppSpec("termux_api", "Termux:API", "com.termux.api", AppStore.FDROID, optional = true, Where.HUB_HOST),
    // applicationId in github.com/bropines/tailsocks app/build.gradle.kts; its F-Droid page uses the same id.
    AppSpec("tailsocks", "TailSocks", "io.github.bropines.tailscaled", AppStore.FDROID, optional = false, Where.HUB_HOST),
    AppSpec("tailscale", "Tailscale", "com.tailscale.ipn", AppStore.PLAY, optional = false, Where.OTHER_DEVICES),
    AppSpec("chatgpt", "ChatGPT", "com.openai.chatgpt", AppStore.PLAY, optional = true, Where.BOTH),
)

/** What the checklist screen read from the device; [hub] is null until the first answer (or when not the Hub host). */
data class SetupFacts(
    val hostsHub: Boolean,
    val installed: Set<String>,
    val notificationAccess: NotificationAccess,
    val accessibility: Boolean,
    val screenLockSecure: Boolean,
    val batteryUnrestricted: Boolean,
    val picklistSeen: Boolean,
    val pairedAs: String?,
    val link: LinkState,
    val agentOff: Boolean,
    val runCommandGranted: Boolean,
    val hub: HubHealth?,
)

data class ChecklistSection(val title: String, val rows: List<CheckRow>)

fun checklist(f: SetupFacts): List<ChecklistSection> {
    val sections = mutableListOf(
        ChecklistSection("Apps", appRows(f)),
        ChecklistSection("This app", thisAppRows(f)),
    )
    if (f.hostsHub) sections += ChecklistSection("Hub on this device", hubRows(f))
    return sections
}

fun appRows(f: SetupFacts): List<CheckRow> = SETUP_APPS
    .filter { it.where == Where.BOTH || (it.where == Where.HUB_HOST) == f.hostsHub }
    .map { app ->
        val source = if (app.store == AppStore.FDROID) "F-Droid" else "Play Store"
        when {
            app.packageName in f.installed -> CheckRow(app.id, app.title, Light.GREEN, "Installed")
            app.optional -> CheckRow(app.id, app.title, Light.AMBER, "Not installed (optional)", "Get it from $source", Fix.OpenStore(app.storeUrl))
            else -> CheckRow(app.id, app.title, Light.RED, "Not installed", "Get it from $source", Fix.OpenStore(app.storeUrl))
        }
    }

fun thisAppRows(f: SetupFacts): List<CheckRow> = listOf(
    when (f.notificationAccess) {
        NotificationAccess.ON -> CheckRow("notifications", "Notification access", Light.GREEN, "On")
        NotificationAccess.NOT_STARTED ->
            CheckRow("notifications", "Notification access", Light.AMBER, "On, but not started: the Hub cannot list your notifications", "Restart reader", Fix.RestartReader)
        NotificationAccess.OFF ->
            CheckRow("notifications", "Notification access", Light.RED, "Off: the Hub cannot list your notifications", "Turn on", Fix.NotificationAccess)
    },
    if (f.accessibility) CheckRow("accessibility", "Accessibility service", Light.GREEN, "On")
    else CheckRow("accessibility", "Accessibility service", Light.RED, "Off: the Hub cannot read the screen, open apps, tap or type", "Turn on", Fix.Accessibility),
    if (f.screenLockSecure) CheckRow("screen_lock", "Screen lock", Light.GREEN, "PIN, pattern or password set")
    else CheckRow("screen_lock", "Screen lock", Light.RED, "No PIN, pattern or password: approval cards need one", "Set a screen lock", Fix.ScreenLock),
    if (f.batteryUnrestricted) CheckRow("battery", "Battery optimisation", Light.GREEN, "Not optimised: Android leaves the link running")
    else CheckRow("battery", "Battery optimisation", Light.AMBER, "Optimised: Android may pause the link", "Battery settings", Fix.BatterySettings),
    if (f.picklistSeen) CheckRow("picklist", "Banking and payment apps", Light.GREEN, "Reviewed", "Review", Fix.Picklist)
    else CheckRow("picklist", "Banking and payment apps", Light.AMBER, "Not reviewed yet", "Review", Fix.Picklist),
    if (f.pairedAs != null) CheckRow("paired", "Paired", Light.GREEN, "Paired as ${f.pairedAs}")
    else CheckRow("paired", "Paired", Light.RED, "Not paired with a Hub", "Pair", Fix.MainScreen),
    linkRow(f),
)

fun linkRow(f: SetupFacts): CheckRow = when {
    f.pairedAs == null -> CheckRow("link", "Link to the Hub", Light.RED, "Pair first")
    f.agentOff -> CheckRow("link", "Link to the Hub", Light.AMBER, "The agent is off (kill switch)", "Turn on", Fix.MainScreen)
    f.link == LinkState.CONNECTED -> CheckRow("link", "Link to the Hub", Light.GREEN, "Connected")
    f.link == LinkState.STOPPED -> CheckRow("link", "Link to the Hub", Light.RED, "Not running", "Open main screen", Fix.MainScreen)
    else -> CheckRow("link", "Link to the Hub", Light.AMBER, "Connecting")
}

fun hubRows(f: SetupFacts): List<CheckRow> {
    val termux = "com.termux" in f.installed
    val permission = when {
        !termux -> CheckRow("run_command", "Termux commands", Light.RED, "Install Termux first")
        f.runCommandGranted -> CheckRow("run_command", "Termux commands", Light.GREEN, "Allowed: the buttons below can run the Hub's scripts")
        else -> CheckRow("run_command", "Termux commands", Light.RED, "Not allowed yet: follow the two steps below", "Allow", Fix.RunCommandPermission)
    }
    val canRun = termux && f.runCommandGranted
    val hub = when (val h = f.hub) {
        null -> CheckRow("hub", "Hub", Light.AMBER, "Checking...")
        is HubHealth.Down ->
            if (canRun) CheckRow("hub", "Hub", Light.RED, "Not answering on 127.0.0.1:8712 (${h.reason})", HubAction.START.label, Fix.Hub(HubAction.START))
            else CheckRow("hub", "Hub", Light.RED, "Not answering on 127.0.0.1:8712 (${h.reason})")
        is HubHealth.Up -> {
            val up = "up ${formatUptime(h.uptimeS)}, version ${h.version}, ${h.devicesOnline} of ${h.devicesTotal} devices online"
            // No "switch on" button: the Hub may be off because it moved to another host (aevora-hub export).
            if (h.off && canRun) {
                CheckRow("hub", "Hub", Light.AMBER, "Switched off ($up)", HubAction.STATUS.label, Fix.Hub(HubAction.STATUS))
            } else if (h.off) {
                CheckRow("hub", "Hub", Light.AMBER, "Switched off ($up)")
            } else {
                CheckRow("hub", "Hub", Light.GREEN, up.replaceFirstChar { it.uppercase() })
            }
        }
    }
    return listOf(permission, hub)
}
