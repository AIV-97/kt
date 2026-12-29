package com.fraschze97.fras31eq

import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi

/**
 * Quick Settings Tile di Control Center Android
 * Memungkinkan ON/OFF Fras-31EQ DSP langsung tanpa membuka aplikasi.
 */
@RequiresApi(Build.VERSION_CODES.N)
class FrasQsTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, FrasDspService::class.java).apply {
            action = FrasDspService.ACTION_TOGGLE_DSP
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        updateTileState(!FrasDspService.isDspActiveGlobal)
    }

    private fun updateTileState(forcedState: Boolean? = null) {
        val tile = qsTile ?: return
        val active = forcedState ?: FrasDspService.isDspActiveGlobal
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Fras-31EQ"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (active) "DSP Aktif" else "Bypassed"
        }
        tile.updateTile()
    }
}
