package io.manoe.agent.runtime

import android.content.Intent
import io.manoe.agent.Agent
import io.manoe.agent.NOTICE
import io.manoe.agent.ServerService
import io.manoe.agent.core.MANOE_VERSION
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.mcp.McpHttpServer

internal class ServerController(private val app: Agent) {
    val running get() = httpServer?.isRunning == true
    val boundPort get() = httpServer?.boundPort ?: app.config.port

    @Volatile private var httpServer: McpHttpServer? = null
        set(value) { field = value; app.refreshTile() }
    internal fun start(fromAuto: Boolean = false) {
        if (running || app.stopping) return
        if (!app.notifications()) {
            app.message = "请先开启前台通知权限。"
            app.changed?.invoke()
            return
        }
        val srv = McpHttpServer(
            bindHost = app.config.bindHost,
            port = app.config.port,
            keys = app.keyManager,
            engine = app.toolRuntime,
            healthSupplier = {
                jObj(
                    "ok" to true,
                    "server" to "manoe-standalone",
                    "version" to MANOE_VERSION,
                    "accessibility_ready" to (app.bridge != null),
                    "policy" to app.policy.wire
                )
            },
            onCallLog = app::recordCall
        )
        try {
            srv.start()
        } catch (e: Exception) {
            app.message = "启动失败（端口 ${app.config.port} 可能被占用）：${e.message}"
            app.changed?.invoke()
            return
        }
        httpServer = srv
        app.bridge?.newSession()
        app.toolRuntime.device.clearSnapshots()
        if (!fromAuto) app.setDesiredActive(true)
        runCatching { app.startForegroundService(Intent(app, ServerService::class.java)) }
            .onFailure { app.nm.notify(NOTICE, app.buildNotification()) }
        app.message = if (app.config.bindAll) {
            "MCP 服务已启动：监听 0.0.0.0:${srv.boundPort}（本机与局域网均可直连）。"
        } else {
            "MCP 服务已启动：仅监听本机 127.0.0.1:${srv.boundPort}。"
        }
        app.changed?.invoke()
    }

    internal fun stop(reason: String = "MCP 服务已停止。", userInitiated: Boolean = true) {
        if (userInitiated) app.setDesiredActive(false)
        app.stopHarness()
        val srv = httpServer
        httpServer = null
        srv?.stop()
        app.toolRuntime.device.clearSnapshots()
        app.stopping = app.outstanding != null
        if (!app.stopping) {
            runCatching { app.stopService(Intent(app, ServerService::class.java)) }
            app.nm.cancel(NOTICE)
        }
        app.message = reason
        app.changed?.invoke()
    }

}
