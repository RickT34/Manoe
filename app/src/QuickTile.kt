package io.manoe.agent

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tile: lets users jump into Manoe from any app in one tap. */
class QuickTile : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, Dashboard::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
        }
        if (Build.VERSION.SDK_INT >= 34) {
            val pi = PendingIntent.getActivity(
                this,
                10,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
        syncTile()
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val agent = applicationContext as? Agent ?: return
        tile.label = "Manoe"
        when {
            agent.harnessRunning -> {
                tile.state = Tile.STATE_ACTIVE
                tile.subtitle = if (agent.harnessWaitingUser) "AI 已暂停" else "AI 执行中"
            }
            agent.running -> {
                tile.state = Tile.STATE_ACTIVE
                tile.subtitle = "MCP :${agent.boundPort}"
            }
            agent.bridge != null -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = "已就绪"
            }
            else -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = "点击打开"
            }
        }
        tile.updateTile()
    }
}
