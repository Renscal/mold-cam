package com.renscal.timelapse

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer

/**
 * One timelapse recording. Only frames that pass [shouldKeep] are ever encoded;
 * everything else is dropped on the capture thread, so skipped frames use no storage.
 * Kept frames get consecutive timestamps at [fps], which is what speeds the video up.
 */
class TimelapseSession(
    val file: File,
    width: Int,
    height: Int,
    private val intervalMs: Long,
    private val fps: Int,
    private val startedAt: Long = System.currentTimeMillis(),
) {
    private val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private var track = -1
    private var muxerStarted = false
    private var lastKeptMs = 0L

    var kept = 0
        private set

    private val encoder = H264Encoder(
        width = width,
        height = height,
        fps = fps,
        bitrate = 8_000_000,
        cbr = false,
        keyframeSec = 1,
        sink = object : H264Encoder.Sink {
            override fun onFormat(format: MediaFormat) {
                track = muxer.addTrack(format)
                muxer.start()
                muxerStarted = true
            }

            override fun onSample(data: ByteBuffer, info: MediaCodec.BufferInfo) {
                if (!muxerStarted || (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return
                muxer.writeSampleData(track, data, info)
            }
        },
    )

    fun shouldKeep(nowMs: Long): Boolean = kept == 0 || nowMs - lastKeptMs >= intervalMs

    fun add(nv12: ByteArray, nowMs: Long) {
        val ptsUs = kept * 1_000_000L / fps
        if (encoder.encode(nv12, ptsUs, timeoutUs = 500_000L)) {
            kept++
            lastKeptMs = nowMs
        }
    }

    fun finish() {
        encoder.finish()
        if (muxerStarted) muxer.stop()
        muxer.release()
        if (!muxerStarted || kept == 0) {
            file.delete()
            return
        }
        val intervalSec = intervalMs / 1000.0
        JSONObject()
            .put("file", file.name)
            .put("created", startedAt)
            .put("interval_s", intervalSec)
            .put("fps", fps)
            .put("frames", kept)
            .put("duration_s", kept.toDouble() / fps)
            .put("speedup", intervalSec * fps)
            .also { File(file.parentFile, file.nameWithoutExtension + ".json").writeText(it.toString()) }
    }
}
