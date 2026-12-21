package com.renscal.timelapse

import android.content.Context
import java.security.SecureRandom

/** State shared between the capture service and the HTTP API. */
object Hub {
    @Volatile var camera = "starting"
    @Volatile var zoom = 1f
    @Volatile var zoomMin = 1f
    @Volatile var zoomMax = 1f
    @Volatile var camControl: androidx.camera.core.CameraControl? = null
    @Volatile var focusStack = false  // all-in-focus: merge several focus distances into one frame
    @Volatile var focusMax = 0f       // closest focus in dioptres; 0 = fixed focus lens
    @Volatile var camControl2: androidx.camera.camera2.interop.Camera2CameraControl? = null
    @Volatile var recording = false
    @Volatile var recFrames = 0
    @Volatile var recInterval = 2.0
    @Volatile var recFps = 30
    @Volatile var recStartMs = 0L
    @Volatile var currentFile = ""
    @Volatile var twitch = "off"
    @Volatile var tunnel = "off"
    @Volatile var error = ""
    @Volatile var latestJpeg: ByteArray? = null
    @Volatile var jpegSeq = 0L
    @Volatile var viewerSeenMs = 0L
}

/** Small persistent settings, private to the app. */
object Prefs {
    private const val FILE = "timelapse"

    fun zoom(ctx: Context): Float =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getFloat("zoom", 1f)

    fun focusStack(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean("focusStack", true)

    fun resolution(ctx: Context): Pair<Int, Int> {
        val p = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return Pair(p.getInt("resW", 1920), p.getInt("resH", 1080))
    }

    fun saveResolution(ctx: Context, w: Int, h: Int) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putInt("resW", w).putInt("resH", h).apply()
    }

    fun saveFocusStack(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean("focusStack", on).apply()
    }

    fun saveZoom(ctx: Context, z: Float) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putFloat("zoom", z).apply()
    }

    fun token(ctx: Context): String {
        val p = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        p.getString("token", null)?.let { return it }
        val t = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        p.edit().putString("token", t).apply()
        return t
    }

    fun twitchKey(ctx: Context): String =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString("twitch_key", "") ?: ""

    /** Recording settings and whether recording should be running (resumes after restarts/reboots). */
    data class Rec(val wanted: Boolean, val intervalSec: Double, val fps: Int)

    fun recording(ctx: Context): Rec {
        val p = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return Rec(p.getBoolean("rec_wanted", false), p.getFloat("rec_interval", 60f).toDouble(), p.getInt("rec_fps", 30))
    }

    fun saveRecording(ctx: Context, rec: Rec) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean("rec_wanted", rec.wanted)
            .putFloat("rec_interval", rec.intervalSec.toFloat())
            .putInt("rec_fps", rec.fps)
            .apply()
    }

    /** Keyboards insert stray spaces (e.g. "127. 0. 0. 1"); URLs and tokens never contain whitespace. */
    private fun clean(s: String) = s.filter { !it.isWhitespace() }

    fun tunnelUrl(ctx: Context): String =
        clean(ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString("tunnel_url", DEFAULT_TUNNEL_URL) ?: DEFAULT_TUNNEL_URL)

    fun tunnelToken(ctx: Context): String =
        clean(ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString("tunnel_token", "") ?: "")

    fun saveTunnel(ctx: Context, url: String, token: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString("tunnel_url", clean(url)).putString("tunnel_token", clean(token)).apply()
    }

    const val DEFAULT_TUNNEL_URL = "wss://mold.rscal.dev/ws/phone"

    fun setTwitchKey(ctx: Context, key: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString("twitch_key", key).apply()
    }
}
