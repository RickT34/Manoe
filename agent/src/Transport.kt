package io.droidbox.agent

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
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

internal class Transport(private val target: Target, private val token: String? = null) {
    private companion object {
        val watchdog = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    }
    @Volatile private var active: HttpsURLConnection? = null
    @Volatile private var cancelled = false
    private val sockets = SSLContext.getInstance("TLS").apply {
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
    }.socketFactory

    fun cancel() {
        cancelled = true
        active?.let { connection -> Thread { runCatching { connection.disconnect() } }.start() }
    }

    fun post(route: String, body: JSONObject = JSONObject()): JSONObject {
        require(route in setOf("pair", "session", "poll", "result", "stop", "revoke"))
        check((route == "pair") == (token == null))
        val bytes = body.toString().toByteArray()
        require(bytes.size <= if (route == "result") 12 shl 20 else 4096)
        val conn = URL(target.origin + "/agent/v1/" + route).openConnection() as HttpsURLConnection
        active = conn
        // A read timeout alone does not bound a trickling reply or a blocked upload.
        val limit = if (route == "poll") 19L else 14L
        val timer = watchdog.schedule({ if (active === conn) cancel() }, limit, TimeUnit.SECONDS)
        try {
            check(!cancelled)
            conn.sslSocketFactory = sockets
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
