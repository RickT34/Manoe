package io.droidbox.agent

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

internal class Credential(val target: Target, val name: String, val deviceId: String, val token: String) {
    init {
        require(secretPattern.matches(token) && deviceId.matches(Regex("agent_[0-9a-f]{32}")))
    }
}

internal fun json(vararg fields: Pair<String, Any>) = JSONObject().also { value ->
    fields.forEach { (k, v) -> value.put(k, v) }
}

internal fun JSONObject.exact(vararg fields: String) {
    require(length() == fields.size && fields.all { has(it) })
}

internal class LanUnavailable : java.io.IOException()

internal class Transport(
    private val network: ConnectivityManager,
    private val target: Target,
    private val token: String? = null,
    private val lan: Network? = if (target.mode == Mode.LAN_HTTP && !target.loopback)
        network.activeNetwork else null
) {
    private companion object {
        val watchdog = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    }
    @Volatile private var active: HttpURLConnection? = null
    @Volatile private var cancelled = false
    private val sockets by lazy { SSLContext.getInstance("TLS").apply {
        // The manually confirmed DER fingerprint is the only trust anchor, including for
        // self-signed Core leaves. Keep the platform HTTPS hostname verifier intact.
        init(null, arrayOf(object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<X509Certificate>, auth: String) {
                throw CertificateException()
            }
            override fun checkServerTrusted(chain: Array<X509Certificate>, auth: String) {
                val leaf = chain.firstOrNull() ?: throw CertificateException()
                leaf.checkValidity()
                if (!target.matches(leaf.encoded)) throw CertificateException()
            }
        }), null)
    }.socketFactory }

    private fun connect(route: String): HttpURLConnection {
        val url = target.endpoint(route)
        if (target.mode == Mode.LAN_HTTP) {
            // Only canonical IPv4 literals. Avoid DNS and the system HTTP proxy.
            if (target.loopback) return url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
            val selected = lan ?: throw LanUnavailable()
            val caps = network.getNetworkCapabilities(selected) ?: throw LanUnavailable()
            if (network.activeNetwork != selected || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) throw LanUnavailable()
            return selected.openConnection(url, Proxy.NO_PROXY) as HttpURLConnection
        }
        return (url.openConnection() as HttpsURLConnection).apply {
            // Leave platform certificate and hostname checks intact for proxy HTTPS.
            if (target.mode == Mode.PINNED_HTTPS) sslSocketFactory = sockets
        }
    }

    fun stopSession(id: String) {
        Transport(network, target, token, lan).post("stop", json("session_id" to id))
    }

    fun cancel() {
        cancelled = true
        active?.let { connection -> Thread { runCatching { connection.disconnect() } }.start() }
    }

    fun post(route: String, body: JSONObject = JSONObject()): JSONObject {
        check((route == "pair") == (token == null))
        val bytes = body.toString().toByteArray()
        require(bytes.size <= if (route == "result") 12 shl 20 else 4096)
        val conn = connect(route)
        active = conn
        // A read timeout alone does not bound a trickling reply or a blocked upload.
        val limit = if (route == "poll") 19L else 14L
        val timer = watchdog.schedule({ if (active === conn) cancel() }, limit, TimeUnit.SECONDS)
        try {
            check(!cancelled)
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.connectTimeout = 4500
            conn.readTimeout = if (route == "poll") 16500 else 8000
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.setRequestProperty("Connection", "close")
            conn.setRequestProperty("Content-Type", "application/json")
            if (token != null) conn.setRequestProperty("Authorization", "Bearer " + token)
            conn.outputStream.use { check(!cancelled); it.write(bytes) }
            check(conn.responseCode == 200)
            val data = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val block = ByteArray(4096)
                while (true) {
                    val n = input.read(block)
                    if (n < 0) break
                    check(!cancelled && data.size() + n <= if (route == "poll") 131072 else 4096)
                    data.write(block, 0, n)
                }
            }
            check(!cancelled)
            return JSONObject(data.toString("UTF-8"))
        } finally {
            active = null
            timer.cancel(false)
            conn.disconnect()
        }
    }
}
