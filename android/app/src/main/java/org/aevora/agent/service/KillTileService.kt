package org.aevora.agent.service

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import org.aevora.agent.AgentApplication

/** Quick Settings tile "Aevora Agent": a tap while on is the kill switch. Turning on is in the app. */
class KillTileService : TileService() {
    private val store get() = (application as AgentApplication).store

    override fun onStartListening() = refresh()

    override fun onClick() {
        if (!store.kill && store.pairing != null) AgentControl.kill(this)
        refresh()
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val on = !store.kill && store.pairing != null
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = when {
            store.pairing == null -> "Not paired"
            on -> "On - tap to stop"
            else -> "Off - turn on in the app"
        }
        tile.updateTile()
    }
}
