package com.renscal.timelapse

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface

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

    /** Packed NV12 (Y plane, then interleaved U,V) from an ARGB bitmap. */
    fun argbToNv12(bmp: android.graphics.Bitmap, out: ByteArray) {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        var yi = 0
        for (i in 0 until w * h) {
            val c = px[i]
            val r = (c shr 16) and 255
            val g = (c shr 8) and 255
            val b = c and 255
            out[yi++] = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(0, 255).toByte()
        }
        var ci = w * h
        for (y in 0 until h step 2) {
            for (x in 0 until w step 2) {
                var rs = 0
                var gs = 0
                var bs = 0
                for (dy in 0..1) for (dx in 0..1) {
                    val c = px[(y + dy) * w + x + dx]
                    rs += (c shr 16) and 255
                    gs += (c shr 8) and 255
                    bs += c and 255
                }
                val r = rs / 4
                val g = gs / 4
                val b = bs / 4
                out[ci++] = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255).toByte()
                out[ci++] = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(0, 255).toByte()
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

    /** Draws the recording time (MM:SS) at the top centre of a JPEG. Used for saved frames and the live view. */
    fun stampTime(jpg: ByteArray, elapsedMs: Long): ByteArray {
        val src = BitmapFactory.decodeByteArray(jpg, 0, jpg.size) ?: return jpg
        val bmp = src.copy(Bitmap.Config.ARGB_8888, true)
        src.recycle()
        val total = elapsedMs / 1000
        val text = "%02d:%02d".format(total / 60, total % 60)
        val size = bmp.height * 0.07f
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = size
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        val outline = Paint(fill).apply {
            style = Paint.Style.STROKE
            strokeWidth = size * 0.12f
            color = Color.BLACK
        }
        val x = bmp.width / 2f
        val y = bmp.height * 0.04f + size
        val canvas = Canvas(bmp)
        canvas.drawText(text, x, y, outline)
        canvas.drawText(text, x, y, fill)
        val os = ByteArrayOutputStream(bmp.byteCount / 8)
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, os)
        bmp.recycle()
        return os.toByteArray()
    }
}
