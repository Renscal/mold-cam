package com.renscal.timelapse

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream

/** Frame conversion helpers. Frames are packed NV12: full Y plane, then interleaved U,V. */
object Frames {

    fun toNv12(img: ImageProxy, out: ByteArray) {
        val w = img.width
        val h = img.height
        val yP = img.planes[0]
        val uP = img.planes[1]
        val vP = img.planes[2]

        val yBuf = yP.buffer
        var o = 0
        for (r in 0 until h) {
            val rowStart = r * yP.rowStride
            if (yP.pixelStride == 1) {
                yBuf.position(rowStart)
                yBuf.get(out, o, w)
            } else {
                for (c in 0 until w) out[o + c] = yBuf.get(rowStart + c * yP.pixelStride)
            }
            o += w
        }

        val uBuf = uP.buffer
        val vBuf = vP.buffer
        var p = w * h
        for (r in 0 until h / 2) {
            val uRow = r * uP.rowStride
            val vRow = r * vP.rowStride
            for (c in 0 until w / 2) {
                out[p++] = uBuf.get(uRow + c * uP.pixelStride)
                out[p++] = vBuf.get(vRow + c * vP.pixelStride)
            }
        }
    }

    /** Swaps the chroma pairs in place (NV12 -> NV21) and compresses to JPEG. Call after encoding. */
    fun nv12ToJpeg(nv12: ByteArray, w: Int, h: Int, quality: Int): ByteArray {
        var i = w * h
        val end = w * h * 3 / 2
        while (i < end) {
            val u = nv12[i]
            nv12[i] = nv12[i + 1]
            nv12[i + 1] = u
            i += 2
        }
        val os = ByteArrayOutputStream(w * h / 4)
        YuvImage(nv12, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), quality, os)
        return os.toByteArray()
    }
}
