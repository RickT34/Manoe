package io.droidbox.agent

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class HttpStatusError(val code: Int) : IllegalStateException("HTTP $code")

internal class HttpPost {
    private companion object {
        val watchdog = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "Agent HTTP deadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }

    private var active: HttpURLConnection? = null
    @Volatile private var cancelled = false

    fun cancel() = abort(null)

    private fun abort(request: HttpURLConnection?) {
        val conn = synchronized(this) {
            // An expired timer must never cancel a later poll.
            if (cancelled || request != null && active !== request) return
            cancelled = true
            active
        }
        // Stop can originate on Android's main thread.
        if (conn != null) Thread { runCatching { conn.disconnect() } }.start()
    }

    fun <T> send(conn: HttpURLConnection, route: String, bytes: ByteArray, token: String?,
                 decode: (String) -> T): T {
        val poll = route == "poll"
        val resultRoute = route == "result"
        val closing = route == "stop" || route == "revoke"
        var reusable = false
        try {
            synchronized(this) {
                check(!cancelled && active == null)
                active = conn
            }
            val timer = watchdog.schedule(
                { abort(conn) },
                when {
                    resultRoute -> 22L
                    poll -> 19L
                    else -> 14L
                },
                TimeUnit.SECONDS
            )
            try {
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.connectTimeout = 4500
                conn.readTimeout = when {
                    poll -> 16500
                    resultRoute -> 15000
                    else -> 8000
                }
                conn.requestMethod = "POST"
                conn.doOutput = true
                // Streaming prevents a buffered POST being replayed on a stale connection.
                conn.setFixedLengthStreamingMode(bytes.size)
                if (closing) conn.setRequestProperty("Connection", "close")
                conn.setRequestProperty("Content-Type", "application/json")
                if (token != null) conn.setRequestProperty("Authorization", "Bearer " + token)
                check(!cancelled)
                conn.outputStream.use { check(!cancelled); it.write(bytes) }
                check(!cancelled)
                val status = conn.responseCode
                if (status != 200) throw HttpStatusError(status)
                val limit = if (poll) 131072 else 4096
                val length = conn.getHeaderField("Content-Length")?.let {
                    it.toInt().also { n -> check(n in 0..limit) }
                }
                val transfer = conn.getHeaderField("Transfer-Encoding")
                check(transfer == null || length == null && transfer.equals("chunked", true))
                val data = ByteArrayOutputStream()
                conn.inputStream.use { input ->
                    val block = ByteArray(4096)
                    while (true) {
                        val n = input.read(block)
                        if (n < 0) break
                        check(!cancelled && data.size() + n <= limit)
                        data.write(block, 0, n)
                    }
                }
                check(!cancelled && (length == null || length == data.size()))
                val result = decode(data.toString("UTF-8"))
                synchronized(this) {
                    check(!cancelled)
                    active = null
                    reusable = !closing && (length != null || transfer != null)
                }
                return result
            } finally { timer.cancel(false) }
        } finally {
            synchronized(this) { if (active === conn) active = null }
            if (!reusable) conn.disconnect()
        }
    }
}
