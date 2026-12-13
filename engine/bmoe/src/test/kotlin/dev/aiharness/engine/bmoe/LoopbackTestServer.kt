package dev.aiharness.engine.bmoe

import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Minimal single-purpose loopback HTTP/1.1 server for unit tests.
 *
 * `com.sun.net.httpserver.HttpServer` is a JDK-internal class that is absent from
 * `android.jar`, so an Android library module's unit tests cannot compile against
 * it. This server supports exactly what the bmoe tests need: fixed-length request
 * bodies, a single response per request (headers, optional body, early truncation,
 * delayed 204) and `Connection: close` semantics.
 */
internal class LoopbackTestServer(private val handler: (Exchange) -> Unit) : AutoCloseable {
    private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    @Volatile private var closed = false
    private val acceptor = Thread {
        while (!closed) {
            val socket = runCatching { server.accept() }.getOrNull() ?: break
            Thread { runCatching { serve(socket) } }.apply { isDaemon = true }.start()
        }
    }.apply { isDaemon = true; start() }

    val port: Int get() = server.localPort

    private fun serve(socket: Socket) {
        socket.use { s ->
            val input = BufferedInputStream(s.getInputStream())
            val requestLine = input.readAsciiLine() ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 3) return
            val headers = mutableMapOf<String, MutableList<String>>()
            while (true) {
                val line = input.readAsciiLine() ?: return
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers.getOrPut(line.substring(0, colon).trim().lowercase()) { mutableListOf() }
                        .add(line.substring(colon + 1).trim())
                }
            }
            val contentLength = headers["content-length"]?.firstOrNull()?.toIntOrNull() ?: 0
            val body = ByteArray(contentLength).let { bytes ->
                var off = 0
                while (off < bytes.size) {
                    val n = input.read(bytes, off, bytes.size - off)
                    if (n < 0) return
                    off += n
                }
                bytes
            }
            val exchange = Exchange(parts[0], parts[1], Headers(headers), body, s.getOutputStream())
            try {
                handler(exchange)
            } finally {
                exchange.close()
            }
        }
    }

    override fun close() {
        closed = true
        runCatching { server.close() }
    }

    class Headers(private val map: Map<String, List<String>>) {
        fun getFirst(name: String): String? = map[name.lowercase()]?.firstOrNull()
    }

    class Exchange(
        val requestMethod: String,
        val path: String,
        val requestHeaders: Headers,
        val requestBody: ByteArray,
        private val output: OutputStream,
    ) {
        private val responseHeaders0 = mutableMapOf<String, String>()

        val responseHeaders = ResponseHeaders()

        inner class ResponseHeaders {
            fun set(name: String, value: String) { responseHeaders0[name] = value }
        }

        @Volatile private var responded = false

        fun sendResponseHeaders(status: Int, length: Long) {
            check(!responded) { "response already started" }
            responded = true
            val sb = StringBuilder("HTTP/1.1 $status ${reason(status)}\r\n")
            for ((name, value) in responseHeaders0) sb.append(name).append(": ").append(value).append("\r\n")
            if (status != 204 && length != -1L) sb.append("Content-Length: ").append(length).append("\r\n")
            sb.append("Connection: close\r\n\r\n")
            output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }

        val responseBody: OutputStream get() = output

        fun close() {
            runCatching { output.flush() }
            runCatching { output.close() }
        }
    }

    private companion object {
        fun reason(status: Int): String = when (status) {
            200 -> "OK"
            204 -> "No Content"
            500 -> "Internal Server Error"
            503 -> "Service Unavailable"
            else -> "Status"
        }
    }
}

private fun InputStream.readAsciiLine(): String? {
    val bytes = mutableListOf<Byte>()
    while (true) {
        val b = read()
        if (b < 0) return if (bytes.isEmpty()) null else bytes.toByteArray().decodeToString()
        if (b == '\n'.code) break
        if (b != '\r'.code) bytes.add(b.toByte())
    }
    return bytes.toByteArray().decodeToString()
}

/** A Process fake that only reports exit, for BmoeProcessOwnership lifecycle tests. */
internal class FixtureBmoeProcess : Process() {
    @Volatile var exited = false
    override fun exitValue(): Int = if (exited) 0 else throw IllegalThreadStateException()
    override fun waitFor(): Int = error("fixture has no real process")
    override fun destroy(): Unit = error("fixture has no real process")
    override fun getOutputStream(): java.io.OutputStream = error("fixture has no streams")
    override fun getInputStream(): java.io.InputStream = error("fixture has no streams")
    override fun getErrorStream(): java.io.InputStream = error("fixture has no streams")
}
