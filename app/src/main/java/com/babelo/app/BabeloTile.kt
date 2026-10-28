package com.babelo.app

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick-settings tile: zero touch latency, no icon on screen. Pull down the shade -> tap "Babelo". */
class BabeloTile : TileService() {
    override fun onStartListening() = refresh()
    private fun refresh() {
        qsTile?.apply {
            state = if (TranslateService.running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = "Babelo"; updateTile()
        }
    }
    override fun onClick() {
        if (!TranslateService.running && TranslateService.projectionData == null) {
            val i = Intent(this, MainActivity::class.java).putExtra("consent", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            if (Build.VERSION.SDK_INT >= 34)
                startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            else @Suppress("DEPRECATION") startActivityAndCollapse(i)
        } else Toggle.fire(this)
        refresh()
    }
}
