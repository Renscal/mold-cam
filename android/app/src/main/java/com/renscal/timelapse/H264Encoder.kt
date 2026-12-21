package com.renscal.timelapse

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.nio.ByteBuffer

/**
 * Synchronous H.264 encoder fed with packed NV12 frames.
 * All calls must come from one thread (the capture thread).
 */
class H264Encoder(
    private val width: Int,
    private val height: Int,
    fps: Int,
    bitrate: Int,
    cbr: Boolean,
    keyframeSec: Int,
    private val sink: Sink,
) {
    interface Sink {
        fun onFormat(format: MediaFormat) {}
        fun onSample(data: ByteBuffer, info: MediaCodec.BufferInfo)
    }

    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private val info = MediaCodec.BufferInfo()
    private var stride = width
    private var sliceHeight = height
    private var eos = false

    init {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, keyframeSec)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                if (cbr) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val inFmt = codec.inputFormat
        if (inFmt.containsKey(MediaFormat.KEY_STRIDE)) stride = inFmt.getInteger(MediaFormat.KEY_STRIDE)
        if (inFmt.containsKey(MediaFormat.KEY_SLICE_HEIGHT)) sliceHeight = inFmt.getInteger(MediaFormat.KEY_SLICE_HEIGHT)
    }

    /** Queues one NV12 frame. Returns false if the encoder had no free input buffer in time. */
    fun encode(nv12: ByteArray, ptsUs: Long, timeoutUs: Long = 10_000L): Boolean {
        drain(0)
        val idx = codec.dequeueInputBuffer(timeoutUs)
        if (idx < 0) return false
        val buf = codec.getInputBuffer(idx) ?: return false
        buf.clear()
        for (r in 0 until height) {
            buf.position(r * stride)
            buf.put(nv12, r * width, width)
        }
        val uvOffset = stride * sliceHeight
        val uvStart = width * height
        for (r in 0 until height / 2) {
            buf.position(uvOffset + r * stride)
            buf.put(nv12, uvStart + r * width, width)
        }
        val size = uvOffset + stride * (height / 2)
        codec.queueInputBuffer(idx, 0, size, ptsUs, 0)
        drain(0)
        return true
    }

    /** Flushes the encoder and releases it. */
    fun finish() {
        var idx = -1
        var tries = 0
        while (idx < 0 && tries < 100) {
            idx = codec.dequeueInputBuffer(20_000)
            if (idx < 0) drain(0)
            tries++
        }
        if (idx >= 0) codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        var guard = 0
        while (!eos && guard++ < 200) drain(20_000)
        try {
            codec.stop()
        } catch (e: IllegalStateException) {
            // already stopped after an error; release anyway
        }
        codec.release()
    }

    private fun drain(timeoutUs: Long) {
        while (!eos) {
            val idx = codec.dequeueOutputBuffer(info, timeoutUs)
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> sink.onFormat(codec.outputFormat)
                idx >= 0 -> {
                    val buf = codec.getOutputBuffer(idx)
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        sink.onSample(buf, info)
                    }
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) eos = true
                    codec.releaseOutputBuffer(idx, false)
                }
            }
        }
    }
}
