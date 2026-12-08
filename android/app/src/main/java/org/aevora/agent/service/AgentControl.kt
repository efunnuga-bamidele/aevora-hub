package org.aevora.agent.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.quicksettings.TileService
import org.aevora.agent.AgentApplication

/** The one place that starts the agent, flips the kill switch, and unpairs. */
object AgentControl {
    private fun app(context: Context) = context.applicationContext as AgentApplication

    /** Starts the foreground service if paired and the kill switch is off; false otherwise. */
    fun start(context: Context): Boolean {
        val store = app(context).store
        if (store.kill || store.pairing == null) return false
        context.startForegroundService(Intent(context, AgentService::class.java))
        return true
    }

    /** The user turns the agent back on from the app. */
    fun turnOn(context: Context): Boolean {
        app(context).store.kill = false
        refreshTile(context)
        return start(context)
    }

    /**
     * Kill switch: persist kill=true first (from then on no card is shown or approved, and an
     * approved action in flight stops before it acts), stop the link before returning (no request
     * is read after this), void approval cards and grants, then stop the service.
     */
    fun kill(context: Context) {
        val app = app(context)
        app.store.kill = true
        app.linkSlot?.close()
        app.approvals.voidAll()
        context.stopService(Intent(context, AgentService::class.java))
        refreshTile(context)
    }

    fun unpair(context: Context) {
        context.stopService(Intent(context, AgentService::class.java))
        app(context).store.clearPairing()
        refreshTile(context)
    }

    private fun refreshTile(context: Context) =
        TileService.requestListeningState(context, ComponentName(context, KillTileService::class.java))
}
