package com.renscal.timelapse

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

class Req(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>,
    val body: ByteArray,
)

class Res(private val os: OutputStream) {
    fun head(code: Int, headers: Map<String, String>) {
        val sb = StringBuilder("HTTP/1.1 $code ${reason(code)}\r\n")
        for ((k, v) in headers) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("Cache-Control: no-store\r\nConnection: close\r\n\r\n")
        os.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        os.flush()
    }

    fun send(code: Int, contentType: String, body: ByteArray) {
        head(code, mapOf("Content-Type" to contentType, "Content-Length" to body.size.toString()))
        os.write(body)
        os.flush()
    }

    fun raw(): OutputStream = os

    private fun reason(c: Int) = when (c) {
        200 -> "OK"
        206 -> "Partial Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        409 -> "Conflict"
        416 -> "Range Not Satisfiable"
        503 -> "Service Unavailable"
        else -> "Error"
    }
}

/** Tiny threaded HTTP/1.1 server. Each connection is closed after one response. */
class HttpServer(private val port: Int, private val handler: Handler) {

    fun interface Handler {
        fun handle(req: Req, res: Res)
    }

    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "http").apply { isDaemon = true } }
    private var server: ServerSocket? = null

    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress("0.0.0.0", port), 50)
        server = ss
        Thread({
            while (!ss.isClosed) {
                val s = try {
                    ss.accept()
                } catch (e: IOException) {
                    break
                }
                pool.execute { serve(s) }
            }
        }, "http-accept").apply { isDaemon = true; start() }
    }

    fun stop() {
        server?.close()
        pool.shutdownNow()
    }

    private fun serve(sock: Socket) {
        sock.use { s ->
            try {
                s.soTimeout = 20_000
                val inp = BufferedInputStream(s.getInputStream())
                val first = readLine(inp) ?: return
                val parts = first.split(' ')
                if (parts.size < 2) return
                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLine(inp) ?: break
                    if (line.isEmpty()) break
                    val c = line.indexOf(':')
                    if (c > 0) headers[line.substring(0, c).trim().lowercase()] = line.substring(c + 1).trim()
                }
                val len = (headers["content-length"]?.toIntOrNull() ?: 0).coerceIn(0, 65_536)
                val body = ByteArray(len)
                var got = 0
                while (got < len) {
                    val n = inp.read(body, got, len - got)
                    if (n < 0) break
                    got += n
                }
                val target = parts[1]
                val qi = target.indexOf('?')
                val rawPath = if (qi >= 0) target.substring(0, qi) else target
                val path = URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8")
                val query = parseQuery(if (qi >= 0) target.substring(qi + 1) else "")
                handler.handle(Req(parts[0], path, query, headers, body), Res(s.getOutputStream()))
            } catch (e: Exception) {
                // client went away or sent garbage
            }
        }
    }

    private fun readLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = inp.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) break
            if (c != '\r'.code) {
                sb.append(c.toChar())
                if (sb.length > 8192) return null
            }
        }
        return sb.toString()
    }

}

fun parseQuery(q: String): Map<String, String> =
    q.split('&').filter { it.isNotEmpty() }.associate {
        val kv = it.split('=', limit = 2)
        URLDecoder.decode(kv[0], "UTF-8") to URLDecoder.decode(kv.getOrElse(1) { "" }, "UTF-8")
    }
