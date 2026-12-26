package com.chaolu.clipper

import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.chaolu.clipper.data.PrefsStore

/**
 * 下拉控制中心快捷磁贴：一键开启/隐藏侧边摘抄微点。
 */
class ChaoLuTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
    }

    override fun onClick() {
        super.onClick()
        val store = PrefsStore(this)
        store.edgeDotEnabled = !store.edgeDotEnabled
        sendBroadcast(
            Intent(SelectionAccessibilityService.ACTION_REFRESH_DOT).setPackage(packageName)
        )
        updateTileState()
    }

    private fun updateTileState() {
        val tile = qsTile ?: return
        val store = PrefsStore(this)
        val active = store.edgeDotEnabled && SelectionAccessibilityService.isServiceConnected
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "摘抄微点"
        tile.updateTile()
    }
}
