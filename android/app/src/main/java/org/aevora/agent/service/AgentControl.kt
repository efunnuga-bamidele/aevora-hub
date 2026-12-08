package org.aevora.agent.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.quicksettings.TileService
import org.aevora.agent.AgentApplication
import org.aevora.agent.link.KillSwitch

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
     * approved action in flight stops before it acts), void approval cards and grants, stop the
     * link in the background (it may wait for an action in flight; see [KillSwitch]), then stop
     * the service. Returns at once, so the tile and the notification's Stop never stall.
     */
    fun kill(context: Context) {
        val app = app(context)
        app.killSwitch.kill(app.linkSlot)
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
