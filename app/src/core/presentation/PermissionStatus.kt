package io.manoe.agent.core.presentation

import io.manoe.agent.core.device.policy.SecurityPolicy

internal data class PermissionStatus(
    val accessibility: Boolean,
    val notifications: Boolean,
    val batteryUnrestricted: Boolean
) {
    val coreReady get() = accessibility && notifications
    val missingCore: List<String> get() = buildList {
        if (!accessibility) add("无障碍服务")
        if (!notifications) add("前台通知")
    }
}

internal data class ToolAvailability(
    val name: String,
    val summary: String,
    val available: Boolean,
    val requirement: String
)

internal fun evaluateTools(
    perms: PermissionStatus,
    policy: SecurityPolicy,
    caps: List<String>
): List<ToolAvailability> {
    val ready = perms.coreReady
    val requirement = when {
        !perms.accessibility && !perms.notifications -> "需开启无障碍服务和前台通知"
        !perms.accessibility -> "需开启无障碍服务"
        !perms.notifications -> "需开启前台通知"
        else -> "已就绪"
    }
    return listOf(
        ToolAvailability("act", "批量操作与自动观察，当前策略 ${policy.wire}", ready && "tree" in caps, requirement),
        ToolAvailability("app", "查询和打开应用", ready, requirement),
        ToolAvailability("device", "设备状态和前台应用", ready, requirement),
        ToolAvailability("ask_user", "请求用户接管，等待人工确认", true, "已就绪"),
        ToolAvailability("memory", "按应用读写所有 Agent 共享的记忆", true, "已就绪")
    )
}
