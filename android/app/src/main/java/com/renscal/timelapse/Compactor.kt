package com.renscal.timelapse

import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue

/**
 * Turns finished frame folders into MP4 files, one at a time, on a background thread.
 * The JPEGs are deleted only after the MP4 and its .json are written, so nothing is lost if this stops partway.
 */
object Compactor {
    private val queue = LinkedBlockingQueue<File>()
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private val jpgName = Regex("[0-9]{6}\\.jpg")

    init {
        Thread({
            while (true) {
                val dir = queue.take()
                try {
                    compact(dir)
                } catch (e: Exception) {
                    Hub.error = "compact ${dir.name}: ${e.message}"
                } finally {
                    pending.remove(dir.name)
                }
            }
        }, "compactor").apply { isDaemon = true; start() }
    }

    fun enqueue(dir: File) {
        if (pending.add(dir.name)) queue.add(dir)
    }

    private fun compact(dir: File) {
        val index = JSONObject(File(dir, "index.json").readText())
        val jpgs = dir.listFiles { f -> jpgName.matches(f.name) }?.sortedBy { it.name } ?: emptyList()
        if (jpgs.isEmpty()) {
            dir.deleteRecursively()
            return
        }
        val w = index.getInt("width")
        val h = index.getInt("height")
        val mp4 = File(dir.parentFile, dir.name.removeSuffix(".frames") + ".mp4")
        val session = TimelapseSession(
            file = mp4,
            width = w,
            height = h,
            intervalMs = (index.getDouble("interval_s") * 1000).toLong(),
            fps = index.getInt("fps"),
            startedAt = index.getLong("created"),
        )
        val nv12 = ByteArray(w * h * 3 / 2)
        for (j in jpgs) {
            val bmp = BitmapFactory.decodeFile(j.absolutePath) ?: continue
            Frames.argbToNv12(bmp, nv12)
            bmp.recycle()
            session.add(nv12, 0L)
        }
        session.finish() // writes the .json only when the MP4 is complete
        if (File(dir.parentFile, mp4.nameWithoutExtension + ".json").isFile) dir.deleteRecursively()
    }
}
