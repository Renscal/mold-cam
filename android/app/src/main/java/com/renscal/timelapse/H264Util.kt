package com.renscal.timelapse

import java.io.OutputStream

object H264Util {
    /** Returns [start, end) byte ranges of each NAL unit in an Annex-B buffer (start codes excluded). */
    fun nalRanges(d: ByteArray): List<Pair<Int, Int>> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i + 2 < d.size) {
            if (d[i] == 0.toByte() && d[i + 1] == 0.toByte() && d[i + 2] == 1.toByte()) {
                starts.add(i + 3)
                i += 3
            } else {
                i++
            }
        }
        val out = ArrayList<Pair<Int, Int>>()
        for ((k, s) in starts.withIndex()) {
            var e = if (k + 1 < starts.size) starts[k + 1] - 3 else d.size
            while (e > s && d[e - 1] == 0.toByte()) e-- // trailing zeros belong to the next 4-byte start code
            if (e > s) out.add(s to e)
        }
        return out
    }
}

fun OutputStream.u24(v: Int) {
    write((v shr 16) and 0xff)
    write((v shr 8) and 0xff)
    write(v and 0xff)
}

fun OutputStream.u32(v: Int) {
    write((v ushr 24) and 0xff)
    write((v ushr 16) and 0xff)
    write((v ushr 8) and 0xff)
    write(v and 0xff)
}
