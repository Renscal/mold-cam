package com.renscal.timelapse

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * One recording in progress: every kept frame is saved as its own JPEG in [dir],
 * so the recording can be viewed at any time (a half-written MP4 can't be played).
 * When the recording stops, [Compactor] turns the folder into an MP4 and removes the JPEGs.
 */
class FrameFolder(
    val dir: File,
    private val width: Int,
    private val height: Int,
    private val intervalMs: Long,
    private val fps: Int,
) {
    private val startedAt = System.currentTimeMillis()
    private var lastKeptMs = 0L

    var kept = 0
        private set

    init {
        dir.mkdirs()
        writeIndex(finished = false)
    }

    fun shouldKeep(nowMs: Long): Boolean = kept == 0 || nowMs - lastKeptMs >= intervalMs

    fun add(nv12: ByteArray, nowMs: Long) {
        // nv12ToJpeg swaps the chroma in place, so give it a copy.
        val jpg = Frames.nv12ToJpeg(nv12.copyOf(), width, height, 85)
        File(dir, "%06d.jpg".format(kept + 1)).writeBytes(stamp(jpg, System.currentTimeMillis() - startedAt))
        kept++
        lastKeptMs = nowMs
        writeIndex(finished = false) // keeps the frame count current for the list
    }

    // Draws the recording time (MM:SS) at the top centre of the frame, so it is part of the video.
    private fun stamp(jpg: ByteArray, elapsedMs: Long): ByteArray {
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

    fun finish() = writeIndex(finished = true)

    private fun writeIndex(finished: Boolean) {
        JSONObject()
            .put("created", startedAt)
            .put("width", width)
            .put("height", height)
            .put("interval_s", intervalMs / 1000.0)
            .put("fps", fps)
            .put("frames", kept)
            .put("finished", finished)
            .also { File(dir, "index.json").writeText(it.toString()) }
    }
}
