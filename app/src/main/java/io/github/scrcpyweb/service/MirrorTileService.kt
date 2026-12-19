package io.github.scrcpyweb.service

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class MirrorTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val running = MirrorService.state.value.running
        if (running) {
            MirrorService.stop(this)
        } else {
            MirrorService.start(this)
        }
        updateTile(!running)
    }

    private fun updateTile(running: Boolean = MirrorService.state.value.running) {
        val tile = qsTile ?: return
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (running) "ScrcpyWeb On" else "ScrcpyWeb"
        tile.updateTile()
    }
}
