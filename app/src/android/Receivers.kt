package io.manoe.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class Stop : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val agent = context.applicationContext as Agent
        if (agent.harnessRunning && !agent.running) {
            agent.stopHarness()
        } else {
            agent.stop("已通过通知栏停止 MCP 服务。", userInitiated = true)
        }
    }
}

class PauseToggle : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val agent = context.applicationContext as Agent
        if (!agent.harnessRunning) return
        if (agent.harnessWaitingUser) {
            agent.resumeHarnessHandover("")
        } else {
            agent.pauseHarness()
        }
    }
}

class Boot : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            (context.applicationContext as Agent).onSystemTrigger("boot")
        }
    }
}
