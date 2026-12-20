package com.tapwake.app

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Independent Fall to Sleep tile (F3). Label carries the capability badge:
 * "· Admin" when lockNow() is available, "· Fallback" when it is not.
 * (The tile icon is left to the system default: the compile SDK's android.jar
 * in this environment omits android.graphics.Icon, and the label/state carry
 * the capability anyway.)
 */
class FallToSleepTile : TileService() {
    override fun onStartListening() = updateTile()
    override fun onTileAdded() = updateTile()

    override fun onClick() {
        val enabled = !Prefs.isFallSleepEnabled(this)
        Prefs.setFallSleepEnabled(this, enabled)
        WakeService.sync(this)
        if (enabled) FallSleepLock.promptIfNeeded(this)
        updateTile()
    }

    private fun updateTile() {
        val qs = qsTile ?: return
        val enabled = Prefs.isFallSleepEnabled(this)
        val admin = FallSleepLock.isAdminActive(this)
        qs.label = if (enabled) "Fall to sleep · ${if (admin) "Admin" else "Fallback"}" else "Fall to sleep"
        qs.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        qs.updateTile()
    }
}