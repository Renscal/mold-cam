package com.renscal.timelapse

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.Protocol
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Keeps an outbound WebSocket to the relay server. The server sends HTTP requests down
 * this connection; the phone runs them through [Api] and sends the raw HTTP responses back.
 *
 * Binary frames from phone: [type u8][request id u32][payload]. type 2 = data, 3 = end.
 * Text messages from server: req, cancel, pause, resume.
 */
class TunnelClient(private val api: Api, private val url: String, private val token: String) {

    private val client = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "tunnel-req").apply { isDaemon = true } }
    private val cancelled = ConcurrentHashMap.newKeySet<Int>()
    private val paused = ConcurrentHashMap.newKeySet<Int>()

    @Volatile private var ws: WebSocket? = null
    @Volatile private var running = false

    fun start() {
        running = true
        Thread({ loop() }, "tunnel").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        ws?.close(1000, "stopped")
        ws = null
        Hub.tunnel = "off"
    }

    private fun loop() {
        var delayMs = 2000L
        while (running) {
            val done = CountDownLatch(1)
            var opened = false
            val request = try {
                Request.Builder().url(url).header("Authorization", "Bearer $token").build()
            } catch (e: IllegalArgumentException) {
                Hub.tunnel = "error: bad server URL"
                Thread.sleep(60_000L)
                continue
            }
            client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    ws = webSocket
                    opened = true
                    Hub.tunnel = "connected"
                }

                override fun onMessage(webSocket: WebSocket, text: String) = handleText(text)

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    done.countDown()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    Hub.tunnel = "error: " + (response?.let { "HTTP ${it.code}" } ?: t.message)
                    done.countDown()
                }
            })
            done.await()
            ws = null
            cancelled.clear()
            paused.clear()
            delayMs = if (opened) 2000L else minOf(delayMs * 2, 60_000L)
            if (running) {
                if (opened) Hub.tunnel = "reconnecting"
                Thread.sleep(delayMs)
            }
        }
    }

    private fun handleText(text: String) {
        val m = try {
            JSONObject(text)
        } catch (e: Exception) {
            return
        }
        val id = m.optInt("id")
        when (m.optString("type")) {
            "req" -> pool.execute { serve(id, m) }
            "cancel" -> cancelled.add(id)
            "pause" -> paused.add(id)
            "resume" -> paused.remove(id)
        }
    }

    private fun serve(id: Int, m: JSONObject) {
        val out = FrameOut(id)
        try {
            val path = URLDecoder.decode(m.optString("path").replace("+", "%2B"), "UTF-8")
            val headers = HashMap<String, String>()
            m.optJSONObject("headers")?.let { h ->
                for (k in h.keys()) headers[k.lowercase()] = h.getString(k)
            }
            val body = android.util.Base64.decode(m.optString("body"), android.util.Base64.DEFAULT)
            val req = Req(m.optString("method"), path, parseQuery(m.optString("query")), headers, body)
            api.handleTrusted(req, Res(out))
        } catch (e: Exception) {
            // client went away, or the request was malformed
        } finally {
            out.end()
        }
    }

    private fun sendFrame(type: Int, id: Int, src: ByteArray, off: Int, len: Int) {
        val frame = ByteArray(5 + len)
        frame[0] = type.toByte()
        frame[1] = (id ushr 24).toByte()
        frame[2] = (id ushr 16).toByte()
        frame[3] = (id ushr 8).toByte()
        frame[4] = id.toByte()
        System.arraycopy(src, off, frame, 5, len)
        val socket = ws ?: throw IOException("tunnel down")
        if (!socket.send(frame.toByteString())) throw IOException("tunnel send failed")
    }

    /** Output stream for one request: everything written is sent to the server as data frames. */
    private inner class FrameOut(private val id: Int) : OutputStream() {
        private var ended = false

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len == 0) return
            waitForRoom()
            sendFrame(2, id, b, off, len)
        }

        fun end() {
            if (ended) return
            ended = true
            if (!cancelled.contains(id)) {
                try {
                    sendFrame(3, id, ByteArray(0), 0, 0)
                } catch (e: IOException) {
                    // tunnel already down
                }
            }
            cancelled.remove(id)
            paused.remove(id)
        }

        private fun waitForRoom() {
            while (true) {
                if (cancelled.contains(id)) throw IOException("cancelled")
                val socket = ws ?: throw IOException("tunnel down")
                val isPaused = paused.contains(id)
                if (!isPaused && socket.queueSize() < 4_000_000L) return
                Thread.sleep(20)
            }
        }
    }
}
