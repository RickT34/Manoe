package io.manoe.agent.core.mcp

// Shared address space (100.64.0.0/10) used by Tailscale and some carriers.
internal fun isSharedIpv4(bytes: ByteArray): Boolean =
    bytes.size == 4 && bytes[0].toInt() == 100 && bytes[1].toInt() in 64..127

internal fun isTunnelAddress(iface: String, bytes: ByteArray): Boolean =
    isSharedIpv4(bytes) && listOf("tun", "tailscale", "wg", "utun").any { iface.startsWith(it, ignoreCase = true) }

internal data class ServerConfig(
    val port: Int = 18080,
    val bindAll: Boolean = true,
    val autoStart: Boolean = true,
    val keepOnLock: Boolean = true
) {
    val bindHost: String get() = if (bindAll) "0.0.0.0" else "127.0.0.1"
    val validPort: Boolean get() = port in 1024..65535
}
