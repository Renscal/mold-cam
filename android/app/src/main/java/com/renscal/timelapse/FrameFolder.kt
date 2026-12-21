package com.renscal.timelapse

import org.json.JSONObject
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
        val jpg = Frames.nv12ToJpeg(nv12.copyOf(), width, height, 95)
        File(dir, "%06d.jpg".format(kept + 1)).writeBytes(Frames.stampTime(jpg, System.currentTimeMillis() - startedAt))
        kept++
        lastKeptMs = nowMs
        writeIndex(finished = false) // keeps the frame count current for the list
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
