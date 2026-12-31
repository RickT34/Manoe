package io.manoe.agent.core.mcp

import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.JsonCodec
import io.manoe.agent.core.tools.ToolRuntime
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class McpHttpServer(
    private val bindHost: String,
    private val port: Int,
    private val keys: ApiKeyManager,
    private val engine: ToolRuntime,
    private val healthSupplier: () -> JObj,
    private val onCallLog: (McpCallLog) -> Unit = {}
) {
    private val running = AtomicBoolean(false)
    @Volatile private var socket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var pool: ExecutorService? = null

    val isRunning: Boolean get() = running.get()
    val boundPort: Int get() = socket?.localPort ?: port

    fun start() {
        if (!running.compareAndSet(false, true)) return
        try {
            val srv = ServerSocket(port, 32, InetAddress.getByName(bindHost))
            srv.reuseAddress = true
            socket = srv
            val workers = ThreadPoolExecutor(0, 32, 20, TimeUnit.SECONDS, SynchronousQueue(),
                ThreadFactory { r -> Thread(r, "manoe-mcp-worker").apply { isDaemon = true } })
            pool = workers
            val thread = Thread({
                while (running.get()) {
                    val client = try {
                        srv.accept()
                    } catch (_: SocketException) {
                        break
                    } catch (_: Exception) {
                        if (!running.get()) break
                        continue
                    }
                    try {
                        workers.execute { handleClient(client) }
                    } catch (_: RejectedExecutionException) {
                        runCatching { client.close() }
                    }
                }
            }, "manoe-mcp-accept").apply { isDaemon = true }
            acceptThread = thread
            thread.start()
        } catch (e: Exception) {
            running.set(false)
            runCatching { socket?.close() }
            socket = null
            pool?.shutdownNow()
            pool = null
            throw e
        }
    }

    private val sessions = LinkedHashMap<String, Pair<String, McpSession>>(16, 0.75f, true)

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { socket?.close() }
        socket = null
        pool?.shutdownNow()
        synchronized(sessions) { sessions.clear() }
        pool = null
        acceptThread = null
    }

    private fun handleClient(client: Socket) {
        client.use { sock ->
            sock.soTimeout = 15_000
            sock.tcpNoDelay = true
            val input = BufferedInputStream(sock.getInputStream())
            val output = sock.getOutputStream()
            var handled = 0
            val maxRequestsPerConn = 64
            while (running.get() && handled < maxRequestsPerConn) {
                val req = try {
                    readHttpRequest(input) ?: return
                } catch (_: SocketTimeoutException) {
                    return
                } catch (_: HttpTooLarge) {
                    writeResponse(output, 413, "Payload Too Large", "application/json", """{"error":"payload_too_large"}""", keepAlive = false)
                    return
                } catch (_: Exception) {
                    if (handled == 0) {
                        runCatching {
                            writeResponse(output, 400, "Bad Request", "application/json", """{"error":"bad_request"}""", keepAlive = false)
                        }
                    }
                    return
                }
                handled++
                val connHdr = req.headers["connection"].orEmpty().lowercase()
                val keepAlive = handled < maxRequestsPerConn && when {
                    connHdr.contains("close") -> false
                    req.version == "HTTP/1.1" -> true
                    req.version == "HTTP/1.0" -> connHdr.contains("keep-alive")
                    else -> false
                }

                val rawTarget = req.target
                val path = rawTarget.substringBefore('?')

                if (path == "/health") {
                    if (req.method != "GET") {
                        writeResponse(output, 405, "Method Not Allowed", "application/json", """{"error":"method_not_allowed"}""", mapOf("Allow" to "GET"), keepAlive = keepAlive)
                    } else {
                        val payload = JsonCodec.stringify(healthSupplier())
                        writeResponse(output, 200, "OK", "application/json; charset=utf-8", payload, keepAlive = keepAlive)
                    }
                    if (!keepAlive) return
                    continue
                }

                if (path != "/mcp") {
                    writeResponse(output, 404, "Not Found", "application/json", """{"error":"not_found"}""", keepAlive = keepAlive)
                    if (!keepAlive) return
                    continue
                }

                when (req.method) {
                    "OPTIONS" -> {
                        writeResponse(output, 204, "No Content", null, "", mapOf("Allow" to "POST, DELETE, OPTIONS"), keepAlive = keepAlive)
                        if (!keepAlive) return
                        continue
                    }
                    "GET" -> {
                        writeResponse(output, 405, "Method Not Allowed", "application/json", """{"error":"method_not_allowed"}""", mapOf("Allow" to "POST"), keepAlive = keepAlive)
                        if (!keepAlive) return
                        continue
                    }
                    "POST", "DELETE" -> {}
                    else -> {
                        writeResponse(output, 405, "Method Not Allowed", "application/json", """{"error":"method_not_allowed"}""", mapOf("Allow" to "POST"), keepAlive = keepAlive)
                        if (!keepAlive) return
                        continue
                    }
                }

                val auth = req.headers["authorization"] ?: ""
                val token = if (auth.startsWith("Bearer ", ignoreCase = true)) auth.substring(7).trim() else ""
                val keyRecord = keys.verify(token)
                if (keyRecord == null) {
                    writeResponse(
                        output, 401, "Unauthorized", "application/json",
                        """{"error":"unauthorized"}""",
                        mapOf("WWW-Authenticate" to """Bearer realm="Manoe""""),
                        keepAlive = keepAlive
                    )
                    if (!keepAlive) return
                    continue
                }

                val sid = req.headers["mcp-session-id"]
                val session = synchronized(sessions) {
                    if (sid == null) McpSession(engine) else sessions[sid]?.takeIf { it.first == keyRecord.id }?.second
                }
                if (session == null) {
                    writeResponse(output, 404, "Not Found", "application/json", """{"error":"unknown_session"}""", keepAlive = keepAlive)
                    if (!keepAlive) return
                    continue
                }
                if (req.method == "DELETE") {
                    if (sid != null) synchronized(sessions) { sessions.remove(sid) }
                    writeResponse(output, 204, "No Content", null, "", keepAlive = keepAlive)
                    if (!keepAlive) return
                    continue
                }
                val started = System.currentTimeMillis()
                val (responseJson, opName, ok) = JsonRpcHandler(engine).handleJsonRpc(req.body, cancelled = { !running.get() }, session = session)
                val headers = if (opName == "initialize" && ok && responseJson != null) {
                    val id = java.util.UUID.randomUUID().toString()
                    synchronized(sessions) {
                        if (sessions.size >= 64) sessions.remove(sessions.keys.first())
                        sessions[id] = keyRecord.id to session
                    }
                    mapOf("Mcp-Session-Id" to id)
                } else emptyMap()
                val elapsed = System.currentTimeMillis() - started
                if (opName !in setOf("ping", "notifications/initialized")) {
                    runCatching {
                        onCallLog(McpCallLog(started, keyRecord.name, opName, ok, elapsed))
                    }
                }

                if (responseJson == null) {
                    writeResponse(output, 202, "Accepted", null, "", keepAlive = keepAlive)
                } else {
                    writeResponse(output, 200, "OK", "application/json; charset=utf-8", responseJson, headers, keepAlive = keepAlive)
                }
                if (!keepAlive) return
            }
        }
    }

    private class HttpTooLarge : Exception()
    private data class HttpRequest(
        val method: String,
        val target: String,
        val version: String,
        val headers: Map<String, String>,
        val body: String
    )

    private fun readLine(input: InputStream, maxLen: Int = 8192): String? {
        val out = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (out.size() >= maxLen) throw HttpTooLarge()
                out.write(b)
            }
        }
        return out.toString("ISO-8859-1")
    }

    private fun readHttpRequest(input: InputStream): HttpRequest? {
        val requestLine = readLine(input) ?: return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) throw IllegalArgumentException("bad request line")
        val method = parts[0].uppercase()
        val target = parts[1]
        val version = parts.getOrNull(2)?.uppercase() ?: "HTTP/1.1"
        val headers = LinkedHashMap<String, String>()
        var headerCount = 0
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            if (++headerCount > 64) throw IllegalArgumentException("too many headers")
            val colon = line.indexOf(':')
            if (colon > 0) {
                val k = line.substring(0, colon).trim().lowercase()
                val v = line.substring(colon + 1).trim()
                headers[k] = v
            }
        }
        val maxBody = 1_048_576
        val te = headers["transfer-encoding"].orEmpty().lowercase()
        val bodyBytes = if (te.contains("chunked")) {
            val buf = ByteArrayOutputStream()
            while (true) {
                val sizeLine = readLine(input) ?: throw IllegalArgumentException("eof in chunked")
                val chunkLen = sizeLine.substringBefore(';').trim().toIntOrNull(16)
                    ?: throw IllegalArgumentException("bad chunk size")
                if (chunkLen == 0) {
                    while (true) {
                        val trailer = readLine(input) ?: break
                        if (trailer.isEmpty()) break
                    }
                    break
                }
                if (buf.size() + chunkLen > maxBody) throw HttpTooLarge()
                val chunk = readExact(input, chunkLen)
                buf.write(chunk)
                readLine(input) // trailing CRLF
            }
            buf.toByteArray()
        } else {
            val len = headers["content-length"]?.toIntOrNull() ?: 0
            if (len < 0) throw IllegalArgumentException("negative content-length")
            if (len > maxBody) throw HttpTooLarge()
            if (len == 0) ByteArray(0) else readExact(input, len)
        }
        return HttpRequest(method, target, version, headers, String(bodyBytes, Charsets.UTF_8))
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(buf, offset, count - offset)
            if (n < 0) throw IllegalArgumentException("unexpected EOF")
            offset += n
        }
        return buf
    }

    private fun writeResponse(
        output: java.io.OutputStream,
        status: Int,
        reason: String,
        contentType: String?,
        body: String,
        extraHeaders: Map<String, String> = emptyMap(),
        keepAlive: Boolean = false
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(256)
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
        if (contentType != null) sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(bytes.size).append("\r\n")
        sb.append("Cache-Control: no-store\r\n")
        if (keepAlive) {
            sb.append("Connection: keep-alive\r\n")
            sb.append("Keep-Alive: timeout=15, max=64\r\n")
        } else {
            sb.append("Connection: close\r\n")
        }
        for ((k, v) in extraHeaders) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (bytes.isNotEmpty()) output.write(bytes)
        output.flush()
    }
}
