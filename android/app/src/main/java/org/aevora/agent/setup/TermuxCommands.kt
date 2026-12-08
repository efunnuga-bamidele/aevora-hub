package org.aevora.agent.setup

/** The Hub commands the setup checklist's buttons may run in Termux, and nothing else. */
enum class HubAction(val label: String) {
    INSTALL_UPDATE("Install / update Hub"),
    START("Start Hub"),
    STOP("Stop Hub"),
    STATUS("Hub status"),
}

/** One command for Termux: an absolute executable, its arguments, the working folder, and whether it runs without a terminal. */
data class TermuxCommand(val path: String, val arguments: List<String>, val workdir: String, val background: Boolean)

/**
 * The fixed allow-list. Every path is a constant inside Termux's home; [forAction] takes nothing but a
 * [HubAction], so no text from the Hub, Claude or anywhere else can become part of a command.
 * Paths: Termux's home and prefix are TermuxConstants.TERMUX_HOME_DIR_PATH and TERMUX_PREFIX_DIR_PATH; the
 * venv is where hub/termux/install-hub-termux.sh makes it.
 */
object TermuxCommands {
    const val HOME = "/data/data/com.termux/files/home"
    const val BASH = "/data/data/com.termux/files/usr/bin/bash"
    const val SCRIPTS = "$HOME/aevora-hub/hub/termux"
    const val HUB_CLI = "$HOME/.local/share/aevora-hub-host/venv/bin/aevora-hub"

    /** First install only, typed (or pasted) by the owner in Termux; never sent by the app. */
    const val CLONE = "pkg install -y git && git clone https://github.com/efunnuga-bamidele/aevora-hub.git ~/aevora-hub"

    /** Lets other apps run commands in Termux (its allow-external-apps property); typed by the owner in Termux. */
    const val ALLOW_EXTERNAL_APPS =
        "mkdir -p ~/.termux && echo 'allow-external-apps=true' >> ~/.termux/termux.properties && termux-reload-settings"

    fun forAction(action: HubAction): TermuxCommand = when (action) {
        // In a Termux terminal: the first run takes 20 to 60 minutes and the owner watches it.
        HubAction.INSTALL_UPDATE -> TermuxCommand(BASH, listOf("$SCRIPTS/install-hub-termux.sh"), HOME, background = false)
        HubAction.START -> TermuxCommand(BASH, listOf("$SCRIPTS/aevora-hub-boot.sh", "start"), HOME, background = true)
        HubAction.STOP -> TermuxCommand(BASH, listOf("$SCRIPTS/aevora-hub-boot.sh", "stop"), HOME, background = true)
        // In a terminal, so the owner reads the answer (on or off, and why).
        HubAction.STATUS -> TermuxCommand(HUB_CLI, listOf("status"), HOME, background = false)
    }
}
