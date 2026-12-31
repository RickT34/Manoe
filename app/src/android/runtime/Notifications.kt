package io.manoe.agent.runtime

import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import io.manoe.agent.Agent
import io.manoe.agent.CHANNEL
import io.manoe.agent.Dashboard
import io.manoe.agent.NOTICE
import io.manoe.agent.PauseToggle
import io.manoe.agent.ServerService
import io.manoe.agent.Stop

internal fun Agent.buildNotification(): Notification {
    val immutable = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    val halt = PendingIntent.getBroadcast(this, 1, Intent(this, Stop::class.java), immutable)
    val open = PendingIntent.getActivity(this, 2, Intent(this, Dashboard::class.java), immutable)
    val pauseToggle = PendingIntent.getBroadcast(this, 3, Intent(this, PauseToggle::class.java), immutable)
    val title = when {
        harnessRunning && harnessWaitingUser -> "Manoe AI 已暂停 · 等待操作"
        harnessRunning -> "Manoe AI 任务执行中"
        bridge == null -> "Manoe MCP · 等待无障碍服务"
        else -> "Manoe MCP 服务运行中"
    }
    val text = when {
        harnessRunning && harnessStatus.isNotEmpty() -> harnessStatus
        !running -> "本地 AI 任务后台保活中（未开放 MCP 端口）"
        config.bindAll -> "${primaryLanUrl()} · 127.0.0.1:$boundPort"
        else -> loopbackUrl()
    }
    val builder = Notification.Builder(this, CHANNEL)
        .setSmallIcon(resources.getIdentifier("mark", "drawable", packageName))
        .setContentTitle(title)
        .setContentText(text)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setContentIntent(open)
        .setOngoing(true)
    if (harnessRunning) {
        val toggleLabel = if (harnessWaitingUser) "继续" else "暂停"
        builder.addAction(Notification.Action.Builder(null, toggleLabel, pauseToggle).build())
    }
    builder.addAction(Notification.Action.Builder(null, "立即停止", halt).build())
    return builder.build()
}

internal fun Agent.syncForegroundService() {
    val keepAlive = running || harnessRunning
    if (keepAlive) {
        if (notifications()) {
            runCatching { startForegroundService(Intent(this, ServerService::class.java)) }
                .onFailure { nm.notify(NOTICE, buildNotification()) }
            nm.notify(NOTICE, buildNotification())
        }
    } else if (!stopping) {
        runCatching { stopService(Intent(this, ServerService::class.java)) }
        nm.cancel(NOTICE)
    }
}
