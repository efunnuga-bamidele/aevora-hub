package org.aevora.agent.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import org.aevora.agent.setup.HubAction
import org.aevora.agent.setup.TermuxCommands

/**
 * Sends Termux's RUN_COMMAND intent for one of the fixed Hub commands ([TermuxCommands.forAction]).
 * Its only caller is a button on the setup checklist screen: nothing the Hub or Claude can reach
 * references it (TermuxCommandsTest scans the sources for that), so a Hub command always starts
 * with the owner's tap on this device.
 *
 * Names from termux/termux-app (TermuxConstants.TERMUX_APP.RUN_COMMAND_SERVICE, PERMISSION_RUN_COMMAND,
 * and the RunCommandService entry in app/src/main/AndroidManifest.xml). RunCommandService calls
 * startForeground itself, so it is started with startForegroundService.
 */
internal object TermuxRunner {
    const val PERMISSION = "com.termux.permission.RUN_COMMAND"
    private const val PACKAGE = "com.termux"
    private const val SERVICE = "com.termux.app.RunCommandService"
    private const val ACTION = "com.termux.RUN_COMMAND"
    private const val EXTRA_PATH = "com.termux.RUN_COMMAND_PATH"
    private const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
    private const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    private const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"

    fun granted(context: Context): Boolean = context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    /** Null when Termux took the command, else a line for the screen. */
    fun run(context: Context, action: HubAction): String? {
        val cmd = TermuxCommands.forAction(action)
        val intent = Intent(ACTION).setClassName(PACKAGE, SERVICE)
            .putExtra(EXTRA_PATH, cmd.path)
            .putExtra(EXTRA_ARGUMENTS, cmd.arguments.toTypedArray())
            .putExtra(EXTRA_WORKDIR, cmd.workdir)
            .putExtra(EXTRA_BACKGROUND, cmd.background)
        return try {
            context.startForegroundService(intent) ?: return "Termux is not installed."
            null
        } catch (e: SecurityException) {
            "Termux refused: allow \"Run commands in Termux environment\" first."
        } catch (e: IllegalStateException) {
            "Android did not let Termux start: open Termux once, then try again."
        }
    }
}
