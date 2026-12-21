package com.renscal.timelapse

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Minimal RTMP publisher for H.264 video (plain rtmp://, e.g. Twitch ingest on port 1935).
 * Protocol details: simple handshake, AMF0 commands, FLV video tags with AVCC NAL units.
 */
class RtmpPublisher(
    private val host: String,
    private val port: Int,
    private val app: String,
    private val streamKey: String,
) {
    private class Msg(val type: Int, val payload: ByteArray)

    private class Chunk {
        var type = 0
        var len = 0
        var sid = 0
        var ext = false
        var buf: ByteArrayOutputStream? = null
        var remaining = 0
    }

    private var socket: Socket? = null
    private var out: OutputStream? = null
    private val messages = LinkedBlockingQueue<Msg>()
    private val chunks = HashMap<Int, Chunk>()
    private var outChunk = 128
    private var inChunk = 128

    @Volatile
    var open = false
        private set

    /** Connects, handshakes and publishes. Blocks for a few seconds. */
    fun connect() {
        val s = Socket()
        s.connect(InetSocketAddress(host, port), 10_000)
        s.soTimeout = 15_000
        s.tcpNoDelay = true
        socket = s
        val input = DataInputStream(BufferedInputStream(s.getInputStream()))
        val o = BufferedOutputStream(s.getOutputStream())
        out = o

        // Simple handshake: C0+C1, read S0+S1+S2, send C2 (echo of S1).
        val c1 = ByteArray(1536)
        java.util.Random().nextBytes(c1)
        for (i in 0 until 8) c1[i] = 0
        o.write(3)
        o.write(c1)
        o.flush()
        input.readUnsignedByte()
        val s1 = ByteArray(1536)
        input.readFully(s1)
        input.readFully(ByteArray(1536))
        o.write(s1)
        o.flush()

        open = true
        Thread({ readLoop(input) }, "rtmp-reader").apply { isDaemon = true; start() }

        sendMessage(2, 1, 0, 0L, be32(4096)) // set chunk size (sent with the default size)
        outChunk = 4096
        sendMessage(2, 5, 0, 0L, be32(2_500_000)) // window ack size

        val connectObj = linkedMapOf<String, Any?>(
            "app" to app,
            "flashVer" to "FMLE/3.0 (compatible; TimelapseCam)",
            "tcUrl" to "rtmp://$host:$port/$app",
            "type" to "nonprivate",
            "fpad" to false,
            "capabilities" to 15.0,
            "audioCodecs" to 3191.0,
            "videoCodecs" to 252.0,
            "videoFunction" to 1.0,
        )
        sendCommand(3, 0, "connect", 1.0, connectObj)
        await("_result", 10_000)

        sendCommand(3, 0, "createStream", 2.0, null)
        await("_result", 10_000)

        sendCommand(8, 1, "publish", 0.0, null, streamKey, "live")
        await("NetStream.Publish.Start", 10_000)
    }

    /** Sends the stream metadata and H.264 decoder configuration. Call once before frames. */
    fun announce(width: Int, height: Int, fps: Int, bitrate: Int, sps: ByteArray, pps: ByteArray) {
        val meta = ByteArrayOutputStream()
        amfWrite(meta, "@setDataFrame")
        amfWrite(meta, "onMetaData")
        meta.write(0x08)
        meta.u32(6)
        amfProps(
            meta,
            linkedMapOf(
                "width" to width.toDouble(),
                "height" to height.toDouble(),
                "framerate" to fps.toDouble(),
                "videodatarate" to bitrate / 1000.0,
                "videocodecid" to 7.0,
                "encoder" to "TimelapseCam",
            ),
        )
        sendMessage(4, 18, 1, 0L, meta.toByteArray())

        // AVCDecoderConfigurationRecord
        val avcc = ByteArrayOutputStream()
        avcc.write(1)
        avcc.write(sps[1].toInt())
        avcc.write(sps[2].toInt())
        avcc.write(sps[3].toInt())
        avcc.write(0xFF)
        avcc.write(0xE1)
        avcc.write(sps.size shr 8)
        avcc.write(sps.size and 0xff)
        avcc.write(sps)
        avcc.write(1)
        avcc.write(pps.size shr 8)
        avcc.write(pps.size and 0xff)
        avcc.write(pps)

        val tag = ByteArrayOutputStream()
        tag.write(0x17) // keyframe, AVC
        tag.write(0)    // AVC sequence header
        tag.write(0)
        tag.write(0)
        tag.write(0)
        tag.write(avcc.toByteArray())
        sendMessage(6, 9, 1, 0L, tag.toByteArray())
    }

    /** Sends one access unit (Annex-B NAL units) at [tsMs] milliseconds from stream start. */
    fun sendVideoFrame(annexB: ByteArray, key: Boolean, tsMs: Long) {
        val os = ByteArrayOutputStream(annexB.size + 16)
        os.write(if (key) 0x17 else 0x27)
        os.write(1)
        os.write(0)
        os.write(0)
        os.write(0)
        for ((s, e) in H264Util.nalRanges(annexB)) {
            val type = annexB[s].toInt() and 0x1f
            if (type == 7 || type == 8 || type == 9) continue // SPS, PPS and AUD are sent separately
            os.u32(e - s)
            os.write(annexB, s, e - s)
        }
        sendMessage(6, 9, 1, tsMs, os.toByteArray())
    }

    fun close() {
        open = false
        try {
            socket?.close()
        } catch (e: IOException) {
            // already closed
        }
    }

    // ---------- internals ----------

    private fun await(marker: String, timeoutMs: Long) {
        val end = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) throw IOException("RTMP timeout waiting for $marker")
            val m = messages.poll(left, TimeUnit.MILLISECONDS) ?: throw IOException("RTMP timeout waiting for $marker")
            val text = String(m.payload, Charsets.ISO_8859_1)
            if (text.contains("_error") || text.contains("Rejected") || text.contains("BadName") || text.contains("Failed")) {
                throw IOException("RTMP server refused: ${text.filter { it.code in 32..126 }.take(160)}")
            }
            if (text.contains(marker)) return
        }
    }

    private fun readLoop(input: DataInputStream) {
        try {
            while (true) {
                val b0 = input.readUnsignedByte()
                val fmt = b0 ushr 6
                var csid = b0 and 0x3f
                if (csid == 0) {
                    csid = input.readUnsignedByte() + 64
                } else if (csid == 1) {
                    val lo = input.readUnsignedByte()
                    val hi = input.readUnsignedByte()
                    csid = lo + hi * 256 + 64
                }
                val c = chunks.getOrPut(csid) { Chunk() }
                if (fmt <= 2) {
                    val ts = u24In(input)
                    if (fmt <= 1) {
                        c.len = u24In(input)
                        c.type = input.readUnsignedByte()
                    }
                    if (fmt == 0) c.sid = Integer.reverseBytes(input.readInt())
                    c.ext = ts == 0xFFFFFF
                    if (c.ext) input.readInt()
                    c.buf = ByteArrayOutputStream(c.len)
                    c.remaining = c.len
                } else {
                    if (c.remaining == 0) {
                        c.buf = ByteArrayOutputStream(c.len)
                        c.remaining = c.len
                    }
                    if (c.ext) input.readInt()
                }
                val n = minOf(c.remaining, inChunk)
                val part = ByteArray(n)
                input.readFully(part)
                c.buf!!.write(part)
                c.remaining -= n
                if (c.remaining == 0) {
                    val payload = c.buf!!.toByteArray()
                    c.buf = null
                    onMessage(c.type, payload)
                }
            }
        } catch (e: IOException) {
            // connection closed
        } finally {
            open = false
        }
    }

    private fun onMessage(type: Int, payload: ByteArray) {
        when (type) {
            1 -> if (payload.size >= 4) inChunk = ByteBuffer.wrap(payload).int and 0x7fffffff
            4 -> if (payload.size >= 6 && ByteBuffer.wrap(payload).short.toInt() == 6) {
                // ping request -> ping response
                sendMessage(2, 4, 0, 0L, byteArrayOf(0, 7) + payload.copyOfRange(2, 6))
            }
            18, 20 -> messages.offer(Msg(type, payload))
        }
    }

    private fun u24In(input: DataInputStream): Int =
        (input.readUnsignedByte() shl 16) or (input.readUnsignedByte() shl 8) or input.readUnsignedByte()

    private fun sendCommand(csid: Int, sid: Int, name: String, tx: Double, vararg args: Any?) {
        val os = ByteArrayOutputStream()
        amfWrite(os, name)
        amfWrite(os, tx)
        for (a in args) amfWrite(os, a)
        sendMessage(csid, 20, sid, 0L, os.toByteArray())
    }

    /** Writes one RTMP message, split into chunks of the outgoing chunk size. */
    private fun sendMessage(csid: Int, type: Int, sid: Int, ts: Long, payload: ByteArray) {
        val os = ByteArrayOutputStream(payload.size + payload.size / outChunk * 5 + 32)
        val ext = ts >= 0xFFFFFF
        val tsField = if (ext) 0xFFFFFF else ts.toInt()
        var off = 0
        var first = true
        do {
            val n = minOf(outChunk, payload.size - off)
            os.write(if (first) csid else (0xC0 or csid))
            if (first) {
                os.u24(tsField)
                os.u24(payload.size)
                os.write(type)
                os.write(sid and 0xff) // message stream id is little-endian
                os.write((sid shr 8) and 0xff)
                os.write((sid shr 16) and 0xff)
                os.write((sid shr 24) and 0xff)
            }
            if (ext) os.u32(ts.toInt())
            os.write(payload, off, n)
            off += n
            first = false
        } while (off < payload.size)
        synchronized(this) {
            val o = out ?: throw IOException("RTMP not connected")
            o.write(os.toByteArray())
            o.flush()
        }
    }

    private fun sendUserControl(event: Int, data: ByteArray) {
        sendMessage(2, 4, 0, 0L, byteArrayOf((event shr 8).toByte(), event.toByte()) + data)
    }

    private fun amfProps(os: ByteArrayOutputStream, props: Map<String, Any?>) {
        for ((k, v) in props) {
            val kb = k.toByteArray(Charsets.UTF_8)
            os.write(kb.size shr 8)
            os.write(kb.size and 0xff)
            os.write(kb)
            amfWrite(os, v)
        }
        os.write(0)
        os.write(0)
        os.write(9)
    }

    private fun amfWrite(os: ByteArrayOutputStream, v: Any?) {
        when (v) {
            null -> os.write(0x05)
            is String -> {
                val b = v.toByteArray(Charsets.UTF_8)
                os.write(0x02)
                os.write(b.size shr 8)
                os.write(b.size and 0xff)
                os.write(b)
            }
            is Number -> {
                os.write(0x00)
                val bits = java.lang.Double.doubleToRawLongBits(v.toDouble())
                for (i in 7 downTo 0) os.write(((bits ushr (i * 8)) and 0xFF).toInt())
            }
            is Boolean -> {
                os.write(0x01)
                os.write(if (v) 1 else 0)
            }
            is Map<*, *> -> {
                os.write(0x03)
                @Suppress("UNCHECKED_CAST")
                amfProps(os, v as Map<String, Any?>)
            }
            else -> throw IllegalArgumentException("unsupported AMF value: ${v::class}")
        }
    }

    private fun be32(v: Int): ByteArray = ByteArrayOutputStream(4).also { it.u32(v) }.toByteArray()
}
