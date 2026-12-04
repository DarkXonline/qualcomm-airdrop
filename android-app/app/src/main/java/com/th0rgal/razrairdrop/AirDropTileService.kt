package com.th0rgal.razrairdrop

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class AirDropTileService : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onStartListening() {
        super.onStartListening()
        // Fast paint from the last known state, then verify live status
        AirDropController.attach(applicationContext)
        AirDropController.readCachedState(Long.MAX_VALUE)?.let { applyState(it) }
        scope.launch {
            val state = AirDropController.getStatus()
            applyState(state)
        }
    }

    override fun onClick() {
        super.onClick()
        val tile = qsTile ?: return
        val turningOn = tile.state != Tile.STATE_ACTIVE
        tile.state = if (turningOn) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = if (turningOn) "Starting…" else "Stopping…"
        tile.updateTile()

        scope.launch {
            val state = AirDropController.toggle(applicationContext)
            applyState(state)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun applyState(state: AirDropState) {
        AirDropBleWake.setDiscoverableActive(applicationContext, state.discoverable)
        val tile = qsTile ?: return
        tile.label = getString(R.string.tile_label)
        if (!state.moduleInstalled) {
            tile.state = Tile.STATE_UNAVAILABLE
            tile.subtitle = "Module missing"
        } else if (state.discoverable) {
            tile.state = Tile.STATE_ACTIVE
            tile.subtitle = when {
                state.peers.isNotEmpty() -> "${state.peers.size} nearby"
                state.mode == ReceiveMode.AUTO -> "Auto-accept"
                else -> "Discoverable"
            }
        } else {
            tile.state = Tile.STATE_INACTIVE
            tile.subtitle = "Off"
        }
        tile.updateTile()
    }
}
