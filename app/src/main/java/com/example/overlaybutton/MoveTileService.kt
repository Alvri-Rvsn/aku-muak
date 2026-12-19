package com.example.overlaybutton

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Tile Quick Settings: nyalakan/matikan "mode atur tombol" tanpa membuka aplikasi. */
class MoveTileService : TileService() {
    private val prefs by lazy { getSharedPreferences("cfg", MODE_PRIVATE) }

    override fun onStartListening() = refresh()

    override fun onClick() {
        prefs.edit().putBoolean("move_mode", !prefs.getBoolean("move_mode", false)).apply()
        refresh()
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val on = prefs.getBoolean("move_mode", false)
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Atur tombol"
        tile.updateTile()
    }
}
