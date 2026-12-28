package io.droidbox.agent

import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private class Reply(val body: String = "{}", val length: Int = body.length,
                    val status: Int = 200, val stall: Boolean = false) :
    HttpURLConnection(URL("http://127.0.0.1/")) {
    val disconnected = CountDownLatch(1)
    val waiting = CountDownLatch(1)
    var writes = 0
    override fun connect() {}
    override fun usingProxy() = false
    override fun disconnect() = disconnected.countDown()
    override fun getHeaderField(name: String) = if (name == "Content-Length") length.toString() else null
    override fun getOutputStream(): ByteArrayOutputStream {
        check(fixedContentLength == 2 && !instanceFollowRedirects)
        writes++
        return ByteArrayOutputStream()
    }
    override fun getResponseCode(): Int {
        if (stall) {
            waiting.countDown()
            check(disconnected.await(3, TimeUnit.SECONDS))
            throw IOException()
        }
        return status
    }
    override fun getInputStream() = body.byteInputStream()
}

internal fun checkHttpPost() {
    val bytes = "{}".toByteArray()
    val client = HttpPost()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val requests = CopyOnWriteArrayList<Pair<String, Int>>()
    server.createContext("/") { exchange ->
        check(exchange.requestMethod == "POST" && exchange.requestBody.readBytes().contentEquals(bytes))
        val path = exchange.requestURI.path
        requests.add(path to exchange.remoteAddress.port)
        // Drop after consuming the POST, before sending headers. It must not be replayed.
        if (path == "/drop") exchange.close() else {
            exchange.sendResponseHeaders(200, if (path == "/poll") 0 else bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
    }
    server.start()
    try {
        fun send(path: String): String {
            val url = URL("http://127.0.0.1:${server.address.port}/$path")
            return client.send(url.openConnection(Proxy.NO_PROXY) as HttpURLConnection, path, bytes, null) { it }
        }
        for (route in listOf("session", "poll", "result")) check(send(route) == "{}")
        check(requests.map { it.second }.distinct().size == 1)
        check(runCatching { send("drop") }.isFailure)
        check(requests.map { it.first } == listOf("/session", "/poll", "/result", "/drop"))
    } finally { server.stop(0) }

    fun post(reply: Reply, route: String = "result") =
        client.send(reply, route, bytes, null) { check(it == "{}") }
    val ok = Reply()
    post(ok)
    check(ok.disconnected.count == 1L)
    for (route in listOf("stop", "revoke")) {
        val terminal = Reply()
        post(terminal, route)
        check(terminal.disconnected.count == 0L)
    }
    for (bad in listOf(Reply(length = 3), Reply("x".repeat(4097)), Reply("bad"),
            Reply(status = 307), Reply(status = 503))) {
        check(runCatching { post(bad) }.isFailure)
        check(bad.disconnected.count == 0L && bad.writes == 1)
    }
    for (status in listOf(401, 403, 409, 503)) {
        val reply = Reply(status = status)
        val err = runCatching { post(reply) }.exceptionOrNull()
        check(err is HttpStatusError && err.code == status && reply.disconnected.count == 0L && reply.writes == 1)
    }
    val stalled = Reply(stall = true)
    val aborted = AtomicBoolean()
    val worker = Thread { aborted.set(runCatching { post(stalled, "poll") }.exceptionOrNull() is IOException) }
    worker.start()
    check(stalled.waiting.await(2, TimeUnit.SECONDS))
    val concurrent = Reply()
    check(runCatching { post(concurrent) }.isFailure && concurrent.writes == 0)
    client.cancel()
    worker.join(2000)
    check(aborted.get() && stalled.writes == 1)
    val late = Reply()
    check(runCatching { post(late) }.isFailure && late.writes == 0)
    println("HTTP reuse, dropped POST, cancellation, framing and error checks passed")
}
