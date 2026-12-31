package io.manoe.agent.runtime

import io.manoe.agent.Agent
import io.manoe.agent.core.mcp.ApiKeyRecord
import io.manoe.agent.core.mcp.isTunnelAddress
import java.net.Inet4Address
import java.net.NetworkInterface

internal fun Agent.lanAddresses(): List<String> {
    val preferred = ArrayList<String>()
    val others = ArrayList<String>()
    runCatching {
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
        while (ifaces.hasMoreElements()) {
            val iface = ifaces.nextElement()
            if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress &&
                    (addr.isSiteLocalAddress || isTunnelAddress(iface.name, addr.address))) {
                    val ip = addr.hostAddress ?: continue
                    val n = iface.name.lowercase()
                    if (n.startsWith("wlan") || n.startsWith("eth") || n.startsWith("en")) {
                        preferred.add(ip)
                    } else {
                        others.add(ip)
                    }
                }
            }
        }
    }
    return (preferred + others).distinct()
}

internal fun Agent.primaryLanUrl(): String {
    val ip = lanAddresses().firstOrNull()
    return if (ip != null) "http://$ip:$boundPort/mcp" else "http://<手机局域网IP>:$boundPort/mcp"
}

internal fun Agent.loopbackUrl(): String = "http://127.0.0.1:$boundPort/mcp"

internal fun Agent.buildAgentConfigPrompt(key: ApiKeyRecord): String {
    val url = if (config.bindAll) primaryLanUrl() else loopbackUrl()
    val extra = if (config.bindAll) "\n如果是运行在这台手机本机的 Agent（如 dsh / Termux），请将 url 改为：${loopbackUrl()}" else ""
    return """请帮我把下面这台 Android 手机上的 Manoe Streamable HTTP MCP 服务器添加到你的 MCP 配置中。确认工具列表为 device、app、act、ask_user 和 memory，再调用 act({"steps":[],"observe":{"mode":"none"}}) 验收连通性。$extra

```json
{
  "url": "$url",
  "headers": {
"Authorization": "Bearer ${key.token}"
  }
}
```"""
}
