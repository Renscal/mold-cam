package com.renscal.timelapse

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Owns the camera, the timelapse recorder, the Twitch stream and the web server.
 * All encoder state is touched only on [frameExec], the CameraX analysis thread.
 */
// Lens distances for all-in-focus, in dioptres (0 = infinity). Each is clamped to the lens's closest focus.
private val STACK_DIOPTERS = floatArrayOf(0f, 0.5f, 1f, 1.5f, 2.5f, 4f)
private const val SETTLE_MS = 500L // wait for the lens to move before using a frame

class CaptureService : LifecycleService() {

    companion object {
        const val PORT = 8080
        private const val CHANNEL_ID = "capture"

        /** Each recording is split into files this long, so a power cut only loses the current file. */
        private const val SEGMENT_MS = 60 * 60 * 1000L

        @Volatile
        var instance: CaptureService? = null
            private set

        fun recordingsDir(ctx: Context): File =
            File(ctx.getExternalFilesDir(null), "timelapses").apply { mkdirs() }

        fun localIp(): String = try {
            NetworkInterface.getNetworkInterfaces()?.toList()
                ?.flatMap { it.inetAddresses.toList() }
                ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress ?: "127.0.0.1"
        } catch (e: Exception) {
            "127.0.0.1"
        }
    }

    private val frameExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "frames").apply { isDaemon = true }
    }
    private var server: HttpServer? = null
    private var tunnel: TunnelClient? = null
    private lateinit var api: Api
    private var nv12: ByteArray? = null

    // ---- state below is touched only on frameExec ----
    private var recordWanted = false
    private var recIntervalMs = 2000L
    private var recFps = 30
    private var timelapse: FrameFolder? = null
    private var publisher: RtmpPublisher? = null
    private var live: H264Encoder? = null
    private var liveStartNs = 0L
    private var lastLiveNs = 0L
    private var lastJpegMs = 0L
    private var segStartMs = 0L

    override fun onCreate() {
        super.onCreate()
        instance = this
        // Finish any folders left behind by a crash or reboot.
        recordingsDir(this).listFiles { f -> f.isDirectory && f.name.endsWith(".frames") }?.forEach { Compactor.enqueue(it) }
        startInForeground()
        api = Api(this, Prefs.token(this))
        restartTunnel()
        try {
            server = HttpServer(PORT, api).also { it.start() }
        } catch (e: IOException) {
            Hub.error = "web server on port $PORT: ${e.message}"
        }
        startCamera()

        // Resume recording if it was running before the app/phone restarted.
        val rec = Prefs.recording(this)
        if (rec.wanted) {
            frameExec.execute {
                recIntervalMs = (rec.intervalSec * 1000).toLong()
                recFps = rec.fps
                Hub.recInterval = rec.intervalSec
                Hub.recFps = rec.fps
                recordWanted = true
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_STICKY
    }

    override fun onDestroy() {
        server?.stop()
        tunnel?.stop()
        tunnel = null
        frameExec.execute {
            stopRecordingNow()
            stopLiveNow()
        }
        Hub.camera = "off"
        instance = null
        super.onDestroy()
    }

    // ---------- public controls (called from HTTP threads) ----------

    fun startRecording(intervalSec: Double, fps: Int) {
        Prefs.saveRecording(this, Prefs.Rec(true, intervalSec, fps))
        frameExec.execute { applyStart(intervalSec, fps) }
    }

    private fun applyStart(intervalSec: Double, fps: Int) {
        recIntervalMs = (intervalSec * 1000).toLong()
        recFps = fps
        Hub.recInterval = intervalSec
        Hub.recFps = fps
        recordWanted = true
    }

    fun stopRecording() {
        val rec = Prefs.recording(this)
        Prefs.saveRecording(this, rec.copy(wanted = false))
        frameExec.execute {
            recordWanted = false
            stopRecordingNow()
        }
    }

    /** Connects to the RTMP ingest; frames start flowing to it once they arrive. */
    fun startTwitch(ingestUrl: String, key: String) {
        Hub.twitch = "connecting"
        Hub.error = ""
        Thread({
            try {
                val (host, port, app) = parseRtmpUrl(ingestUrl)
                val pub = RtmpPublisher(host, port, app, key)
                pub.connect()
                frameExec.execute {
                    publisher?.close()
                    publisher = pub
                    Hub.twitch = "waiting for frames"
                }
            } catch (e: Exception) {
                Hub.twitch = "error"
                Hub.error = "Twitch: ${e.message}"
            }
        }, "rtmp-connect").apply { isDaemon = true; start() }
    }

    fun stopTwitch() = frameExec.execute { stopLiveNow() }

    /** (Re)connects to the relay server using the saved URL and device token. */
    fun restartTunnel() {
        tunnel?.stop()
        tunnel = null
        val token = Prefs.tunnelToken(this)
        if (token.isEmpty()) {
            Hub.tunnel = "no token set"
            return
        }
        tunnel = TunnelClient(api, Prefs.tunnelUrl(this), token).also { it.start() }
    }

    // ---------- lifecycle helpers ----------

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Timelapse camera", NotificationManager.IMPORTANCE_LOW)
        )
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Timelapse Cam running")
            .setContentText("Web UI: http://${localIp()}:$PORT")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else {
            startForeground(1, notification)
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val (rw, rh) = Prefs.resolution(this)
                val selector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(rw, rh), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                    )
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(selector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    .setOutputImageRotationEnabled(true)
                    .setTargetRotation(Surface.ROTATION_0) // portrait, as the phone is held
                    .build()
                analysis.setAnalyzer(frameExec) { onFrame(it) }
                provider.unbindAll()
                val cam = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
                Hub.camControl = cam.cameraControl
                val zs = cam.cameraInfo.zoomState.value
                Hub.zoomMin = zs?.minZoomRatio ?: 1f
                Hub.zoomMax = zs?.maxZoomRatio ?: 1f
                setZoom(Prefs.zoom(this))
                Hub.camControl2 = Camera2CameraControl.from(cam.cameraControl)
                Hub.focusMax = Camera2CameraInfo.from(cam.cameraInfo)
                    .getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                setFocusStack(Prefs.focusStack(this))
                Hub.camera = "on"
            } catch (e: Exception) {
                Hub.camera = "error"
                Hub.error = "camera: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    // Digital/optical zoom, kept within what the camera supports. Saved, so it survives restarts.
    fun setZoom(ratio: Float) {
        val z = ratio.coerceIn(Hub.zoomMin, Hub.zoomMax)
        Hub.camControl?.setZoomRatio(z)
        Hub.zoom = z
        Prefs.saveZoom(this, z)
    }

    // Twitch gets only the timelapse frames: each saved frame is shown for one second, then the next one.
    private var livePtsUs = 0L

    private fun sendKeptToTwitch(nv12: ByteArray, w: Int, h: Int) {
        val enc = live ?: return
        try {
            repeat(30) {
                enc.encode(nv12, livePtsUs)
                livePtsUs += 33_333L
            }
        } catch (e: Exception) {
            Hub.error = "Twitch: ${e.message}"
            stopLiveNow()
        }
    }

    // Changing the size ends the current recording and the Twitch stream, which are tied to the old size.
    fun setResolution(w: Int, h: Int) {
        Prefs.saveResolution(this, w, h)
        frameExec.execute {
            stopRecordingNow()
            stopLiveNow()
        }
        startCamera()
    }

    // All-in-focus on or off. Off returns to normal continuous autofocus.
    fun setFocusStack(on: Boolean) {
        Hub.focusStack = on
        Prefs.saveFocusStack(this, on)
        if (!on && stackFrames == null) restoreAutofocus()
    }

    private var stackFrames: MutableList<ByteArray>? = null
    private var stackStep = 0
    private var stackStartMs = 0L
    private var stackKeepMs = 0L

    private fun startStack(nowMs: Long) {
        stackFrames = ArrayList()
        stackStep = 0
        stackKeepMs = nowMs
        stackStartMs = nowMs
        setFocusDiopters(STACK_DIOPTERS[0])
    }

    // frameExec: called once the lens has settled at the current step.
    private fun stackStep(buf: ByteArray, w: Int, h: Int, nowMs: Long, tl: FrameFolder?) {
        val frames = stackFrames ?: return
        frames.add(buf.copyOf())
        stackStep++
        if (stackStep < STACK_DIOPTERS.size) {
            setFocusDiopters(STACK_DIOPTERS[stackStep])
            stackStartMs = nowMs
            return
        }
        stackFrames = null
        restoreAutofocus()
        try {
            if (tl != null) {
                val fused = FocusStack.fuse(frames, w, h)
                tl.add(fused, stackKeepMs)
                sendKeptToTwitch(fused, w, h)
                Hub.recFrames = tl.kept
            }
        } catch (e: Exception) {
            Hub.error = "focus stack: ${e.message}"
        }
    }

    private fun setFocusDiopters(d: Float) {
        val c = Hub.camControl2 ?: return
        if (Hub.focusMax <= 0f) return // fixed-focus lens
        c.setCaptureRequestOptions(
            CaptureRequestOptions.Builder()
                .setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                .setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, d.coerceAtMost(Hub.focusMax))
                .build()
        )
    }

    private fun restoreAutofocus() {
        Hub.camControl2?.setCaptureRequestOptions(
            CaptureRequestOptions.Builder()
                .setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                .build()
        )
    }

    // ---------- frame pipeline (frameExec thread) ----------

    private fun onFrame(image: ImageProxy) {
        try {
            val w = image.width
            val h = image.height
            val nowMs = SystemClock.elapsedRealtime()
            val nowNs = SystemClock.elapsedRealtimeNanos()

            if (timelapse != null && nowMs - segStartMs >= SEGMENT_MS) stopRecordingNow() // rotate to a new file
            if (recordWanted && timelapse == null) {
                val f = newRecordingDir()
                timelapse = FrameFolder(f, w, h, recIntervalMs, recFps)
                segStartMs = nowMs
                Hub.recording = true
                Hub.recFrames = 0
                Hub.recStartMs = System.currentTimeMillis()
                Hub.currentFile = f.name
            }
            val pub = publisher
            if (pub != null && live == null) startLive(pub, w, h)

            val tl = timelapse
            val lv = live
            if (stackFrames == null && tl != null && Hub.focusStack && Hub.focusMax > 0f && tl.shouldKeep(nowMs)) startStack(nowMs)
            val stacking = stackFrames != null
            val wantTl = !stacking && tl != null && tl.shouldKeep(nowMs)
            val wantStack = stacking && nowMs - stackStartMs >= SETTLE_MS
            val wantJpeg = nowMs - Hub.viewerSeenMs < 5_000 && nowMs - lastJpegMs >= 100
            if (!wantTl && !wantStack && !wantJpeg) return

            val size = w * h * 3 / 2
            var buf = nv12
            if (buf == null || buf.size != size) {
                buf = ByteArray(size)
                nv12 = buf
            }
            Frames.toNv12(image, buf)

            if (wantStack) stackStep(buf, w, h, nowMs, tl)

            if (wantTl) {
                try {
                    tl!!.add(buf, nowMs)
                    sendKeptToTwitch(buf, w, h)
                    Hub.recFrames = tl.kept
                } catch (e: Exception) {
                    Hub.error = "recording: ${e.message}"
                    recordWanted = false
                    stopRecordingNow()
                }
            }
            if (wantJpeg) {
                lastJpegMs = nowMs
                // Done after the encoders, since this swaps the chroma order in place.
                val live = Frames.nv12ToJpeg(buf, w, h, 85)
                Hub.latestJpeg = if (timelapse != null) Frames.stampTime(live, nowMs - segStartMs) else live
                Hub.jpegSeq++
            }
        } catch (e: Exception) {
            Hub.error = "frame: ${e.message}"
        } finally {
            image.close()
        }
    }

    private fun stopRecordingNow() {
        val tl = timelapse ?: return
        timelapse = null
        Hub.recording = false
        try {
            tl.finish()
            Compactor.enqueue(tl.dir)
        } catch (e: Exception) {
            Hub.error = "recording: ${e.message}"
        }
    }

    private fun startLive(pub: RtmpPublisher, w: Int, h: Int) {
        try {
            liveStartNs = SystemClock.elapsedRealtimeNanos()
            livePtsUs = 0L
            lastLiveNs = 0L
            live = H264Encoder(
                width = w,
                height = h,
                fps = 30,
                bitrate = 3_000_000,
                cbr = true,
                keyframeSec = 2,
                sink = LiveSink(pub, w, h, 30, 3_000_000),
            )
            Hub.twitch = "live"
        } catch (e: Exception) {
            publisher = null
            pub.close()
            Hub.twitch = "error"
            Hub.error = "Twitch encoder: ${e.message}"
        }
    }

    private fun stopLiveNow() {
        val enc = live
        live = null
        try {
            enc?.finish()
        } catch (e: Exception) {
            // encoder already failed
        }
        publisher?.close()
        publisher = null
        if (Hub.twitch != "error") Hub.twitch = "off"
    }

    private fun newRecordingDir(): File {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return File(recordingsDir(this), "tl_$stamp.frames")
    }

    private fun parseRtmpUrl(url: String): Triple<String, Int, String> {
        val rest = url.trim().removePrefix("rtmp://").trimEnd('/')
        val slash = rest.indexOf('/')
        val hostPort = if (slash >= 0) rest.substring(0, slash) else rest
        val app = if (slash >= 0) rest.substring(slash + 1) else "live"
        val host = hostPort.substringBefore(':')
        val port = hostPort.substringAfter(':', "1935").toIntOrNull() ?: 1935
        require(host.isNotEmpty() && app.isNotEmpty()) { "bad ingest URL" }
        return Triple(host, port, app)
    }

    /** Feeds encoded live video into RTMP; SPS/PPS come from the codec output format or config buffer. */
    private class LiveSink(
        private val pub: RtmpPublisher,
        private val w: Int,
        private val h: Int,
        private val fps: Int,
        private val bitrate: Int,
    ) : H264Encoder.Sink {
        private var sps: ByteArray? = null
        private var pps: ByteArray? = null
        private var announced = false

        override fun onFormat(format: MediaFormat) {
            val c0 = format.getByteBuffer("csd-0")
            val c1 = format.getByteBuffer("csd-1")
            if (c0 != null && c1 != null) {
                storeParams(bytesOf(c0))
                storeParams(bytesOf(c1))
            }
            announceIfReady()
        }

        override fun onSample(data: ByteBuffer, info: MediaCodec.BufferInfo) {
            val bytes = ByteArray(info.size)
            data.get(bytes)
            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                storeParams(bytes)
                announceIfReady()
                return
            }
            if (!announced) return
            val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
            pub.sendVideoFrame(bytes, key, info.presentationTimeUs / 1000)
        }

        private fun bytesOf(b: ByteBuffer): ByteArray {
            val copy = ByteArray(b.remaining())
            b.duplicate().get(copy)
            return copy
        }

        private fun storeParams(annexB: ByteArray) {
            for ((s, e) in H264Util.nalRanges(annexB)) {
                when (annexB[s].toInt() and 0x1f) {
                    7 -> sps = annexB.copyOfRange(s, e)
                    8 -> pps = annexB.copyOfRange(s, e)
                }
            }
        }

        private fun announceIfReady() {
            val s = sps
            val p = pps
            if (!announced && s != null && p != null) {
                pub.announce(w, h, fps, bitrate, s, p)
                announced = true
            }
        }
    }
}
