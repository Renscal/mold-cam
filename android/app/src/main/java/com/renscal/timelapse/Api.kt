package com.renscal.timelapse

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

/** Routes for the web UI. Everything except the page itself needs the token. */
class Api(private val ctx: Context, private val token: String) : HttpServer.Handler {

    private val nameRule = Regex("^tl_[0-9_]+\\.mp4$")
    private val folderRule = Regex("^tl_[0-9_]+\\.frames$")
    private val frameRule = Regex("^[0-9]{6}\\.jpg$")

    /** Direct LAN requests: must carry the local token. */
    override fun handle(req: Req, res: Res) {
        val given = req.query["token"] ?: req.headers["x-token"] ?: ""
        if (given != token) {
            res.send(401, "text/plain; charset=utf-8", "unauthorized".toByteArray())
            return
        }
        route(req, res)
    }

    /** Requests forwarded by the server, which has already checked the site password. */
    fun handleTrusted(req: Req, res: Res) = route(req, res)

    private fun route(req: Req, res: Res) {
        if (req.method == "GET" && (req.path == "/" || req.path == "/index.html")) {
            res.send(200, "text/html; charset=utf-8", ctx.assets.open("index.html").use { it.readBytes() })
            return
        }

        when {
            req.method == "GET" && req.path == "/api/status" -> ok(res, status())

            req.method == "GET" && req.path == "/api/recordings" ->
                ok(res, JSONObject().put("items", recordings()))

            req.method == "POST" && req.path == "/api/record/start" -> {
                val svc = CaptureService.instance ?: return unavailable(res)
                val j = body(req)
                svc.startRecording(j.optDouble("interval", 2.0).coerceIn(0.5, 3600.0), j.optInt("fps", 30).coerceIn(1, 60))
                ok(res, JSONObject().put("ok", true))
            }

            req.method == "POST" && req.path == "/api/record/stop" -> {
                val svc = CaptureService.instance ?: return unavailable(res)
                svc.stopRecording()
                ok(res, JSONObject().put("ok", true))
            }

            req.method == "POST" && req.path == "/api/twitch/start" -> {
                val svc = CaptureService.instance ?: return unavailable(res)
                val j = body(req)
                val url = j.optString("url").ifBlank { "rtmp://live.twitch.tv/app" }
                val typed = j.optString("key").trim()
                if (typed.isNotEmpty()) Prefs.setTwitchKey(ctx, typed)
                val key = typed.ifEmpty { Prefs.twitchKey(ctx) }
                if (key.isEmpty()) {
                    res.send(400, "text/plain; charset=utf-8", "stream key required".toByteArray())
                    return
                }
                svc.startTwitch(url, key)
                ok(res, JSONObject().put("ok", true))
            }

            req.method == "POST" && req.path == "/api/twitch/stop" -> {
                val svc = CaptureService.instance ?: return unavailable(res)
                svc.stopTwitch()
                ok(res, JSONObject().put("ok", true))
            }

            req.method == "DELETE" && req.path.startsWith("/api/recordings/") ->
                delete(req.path.removePrefix("/api/recordings/"), res)

            req.method == "GET" && req.path.startsWith("/api/frames/") ->
                framesInfo(req.path.removePrefix("/api/frames/"), res)
            req.method == "GET" && req.path.startsWith("/frames/") ->
                frameImage(req.path.removePrefix("/frames/"), res)
            req.method == "GET" && req.path.startsWith("/files/") ->
                file(req.path.removePrefix("/files/"), req, res)

            req.method == "POST" && req.path == "/api/zoom" -> {
                val r = body(req).optDouble("ratio", Double.NaN)
                val svc = CaptureService.instance
                if (r.isNaN() || svc == null) unavailable(res)
                else {
                    svc.setZoom(r.toFloat())
                    ok(res, JSONObject().put("zoom", Hub.zoom.toDouble()).put("zoomMin", Hub.zoomMin.toDouble()).put("zoomMax", Hub.zoomMax.toDouble()))
                }
            }
            req.method == "POST" && req.path == "/api/resolution" -> {
                val b = body(req)
                val w = b.optInt("width", 0)
                val h = b.optInt("height", 0)
                val svc = CaptureService.instance
                if (svc == null || w <= 0 || h <= 0) unavailable(res)
                else {
                    svc.setResolution(w, h)
                    ok(res, JSONObject().put("width", w).put("height", h))
                }
            }
            req.method == "POST" && req.path == "/api/focusstack" -> {
                val svc = CaptureService.instance
                if (svc == null) unavailable(res)
                else {
                    svc.setFocusStack(body(req).optBoolean("on", false))
                    ok(res, JSONObject().put("focusStack", Hub.focusStack).put("focusAvailable", Hub.focusMax > 0f))
                }
            }
            req.method == "GET" && req.path == "/stream.mjpeg" -> mjpeg(res)

            req.method == "GET" && req.path == "/snapshot.jpg" -> {
                Hub.viewerSeenMs = System.currentTimeMillis()
                val jpg = Hub.latestJpeg
                if (jpg == null) unavailable(res) else res.send(200, "image/jpeg", jpg)
            }

            else -> res.send(404, "text/plain; charset=utf-8", "not found".toByteArray())
        }
    }

    private fun ok(res: Res, obj: Any) =
        res.send(200, "application/json; charset=utf-8", obj.toString().toByteArray())

    private fun unavailable(res: Res) =
        res.send(503, "text/plain; charset=utf-8", "capture service not running".toByteArray())

    private fun body(req: Req): JSONObject =
        try {
            if (req.body.isEmpty()) JSONObject() else JSONObject(String(req.body, Charsets.UTF_8))
        } catch (e: Exception) {
            JSONObject()
        }

    private fun status(): JSONObject {
        val now = System.currentTimeMillis()
        Hub.viewerSeenMs = now // the web UI polls this, so keep the live JPEG stream running
        return JSONObject()
            .put("camera", Hub.camera)
            .put("zoom", Hub.zoom.toDouble())
            .put("zoomMin", Hub.zoomMin.toDouble())
            .put("zoomMax", Hub.zoomMax.toDouble())
            .put("focusStack", Hub.focusStack)
            .put("width", Prefs.resolution(ctx).first)
            .put("height", Prefs.resolution(ctx).second)
            .put("focusAvailable", Hub.focusMax > 0f)
            .put("recording", Hub.recording)
            .put("frames", Hub.recFrames)
            .put("interval", Hub.recInterval)
            .put("fps", Hub.recFps)
            .put("speedup", Hub.recInterval * Hub.recFps)
            .put("elapsed", if (Hub.recording) (now - Hub.recStartMs) / 1000 else 0L)
            .put("file", Hub.currentFile)
            .put("twitch", Hub.twitch)
            .put("tunnel", Hub.tunnel)
            .put("hasKey", Prefs.twitchKey(ctx).isNotEmpty())
            .put("error", Hub.error)
            .put("ip", CaptureService.localIp())
            .put("port", CaptureService.PORT)
    }

    private fun recordings(): JSONArray {
        val arr = JSONArray()
        val dir = CaptureService.recordingsDir(ctx)
        val files = dir.listFiles()?.filter { nameRule.matches(it.name) }?.sortedByDescending { it.lastModified() }
            ?: emptyList()
        for (f in files) {
            val side = File(dir, f.nameWithoutExtension + ".json")
            // A file without its .json was cut off mid-recording (power loss or crash) and is unplayable.
            val finished = side.isFile
            if (!finished && f.name != Hub.currentFile) continue
            val meta = if (finished) runCatching { JSONObject(side.readText()) }.getOrNull() else null
            arr.put(
                JSONObject()
                    .put("name", f.name)
                    .put("size", f.length())
                    .put("created", meta?.optLong("created", f.lastModified()) ?: f.lastModified())
                    .put("frames", meta?.optInt("frames", 0) ?: 0)
                    .put("duration", meta?.optDouble("duration_s", 0.0) ?: 0.0)
                    .put("speedup", meta?.optDouble("speedup", 0.0) ?: 0.0)
                    .put("recording", f.name == Hub.currentFile && Hub.recording)
            )
        }
        // Recordings still being written, or waiting to be turned into MP4, are frame folders.
        for (d in dir.listFiles()?.filter { it.isDirectory && folderRule.matches(it.name) } ?: emptyList()) {
            val idx = runCatching { JSONObject(File(d, "index.json").readText()) }.getOrNull() ?: continue
            val active = d.name == Hub.currentFile && Hub.recording
            val frames = idx.optInt("frames", 0)
            arr.put(
                JSONObject()
                    .put("name", d.name)
                    .put("kind", "frames")
                    .put("size", d.walk().filter { it.isFile }.sumOf { it.length() })
                    .put("created", idx.optLong("created", d.lastModified()))
                    .put("frames", frames)
                    .put("duration", frames / idx.optDouble("fps", 1.0).coerceAtLeast(1.0))
                    .put("speedup", idx.optDouble("interval_s", 0.0) * idx.optDouble("fps", 0.0))
                    .put("recording", active)
            )
        }
        return arr
    }

    // Frame list for playing back a recording that is still being written.
    private fun framesInfo(name: String, res: Res) {
        val d = File(CaptureService.recordingsDir(ctx), name)
        if (!folderRule.matches(name) || !d.isDirectory) return notFound(res)
        val files = d.listFiles { f -> frameRule.matches(f.name) }?.map { it.name }?.sorted() ?: emptyList()
        val fps = runCatching { JSONObject(File(d, "index.json").readText()).optInt("fps", 30) }.getOrDefault(30)
        ok(res, JSONObject().put("fps", fps).put("files", JSONArray(files)))
    }

    private fun frameImage(rel: String, res: Res) {
        val parts = rel.split("/")
        if (parts.size != 2 || !folderRule.matches(parts[0]) || !frameRule.matches(parts[1])) return notFound(res)
        val f = File(File(CaptureService.recordingsDir(ctx), parts[0]), parts[1])
        if (!f.isFile) return notFound(res)
        res.send(200, "image/jpeg", f.readBytes())
    }

    private fun notFound(res: Res) =
        res.send(404, "text/plain; charset=utf-8", "not found".toByteArray())

    private fun delete(name: String, res: Res) {
        if (!nameRule.matches(name)) {
            res.send(400, "text/plain; charset=utf-8", "bad name".toByteArray())
            return
        }
        if (name == Hub.currentFile && Hub.recording) {
            res.send(409, "text/plain; charset=utf-8", "recording in progress".toByteArray())
            return
        }
        val dir = CaptureService.recordingsDir(ctx)
        File(dir, name).delete()
        File(dir, name.removeSuffix(".mp4") + ".json").delete()
        ok(res, JSONObject().put("ok", true))
    }

    private fun file(name: String, req: Req, res: Res) {
        val f = File(CaptureService.recordingsDir(ctx), name)
        if (!nameRule.matches(name) || !f.isFile) {
            res.send(404, "text/plain; charset=utf-8", "no such recording".toByteArray())
            return
        }
        val size = f.length()
        var start = 0L
        var end = size - 1
        var partial = false
        req.headers["range"]?.let { r ->
            if (r.startsWith("bytes=")) {
                val parts = r.removePrefix("bytes=").split("-", limit = 2)
                val a = parts[0]
                val b = parts.getOrElse(1) { "" }
                if (a.isNotEmpty()) start = a.toLongOrNull() ?: 0L
                if (b.isNotEmpty()) end = minOf(b.toLongOrNull() ?: end, size - 1)
                partial = true
            }
        }
        if (start > end || start >= size) {
            res.head(416, mapOf("Content-Range" to "bytes */$size"))
            return
        }
        val len = end - start + 1
        val headers = mutableMapOf(
            "Content-Type" to "video/mp4",
            "Accept-Ranges" to "bytes",
            "Content-Length" to len.toString(),
        )
        if (partial) headers["Content-Range"] = "bytes $start-$end/$size"
        res.head(if (partial) 206 else 200, headers)
        val out = res.raw()
        RandomAccessFile(f, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(64 * 1024)
            var remaining = len
            while (remaining > 0) {
                val n = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n < 0) break
                out.write(buf, 0, n)
                remaining -= n
            }
            out.flush()
        }
    }

    private fun mjpeg(res: Res) {
        res.head(200, mapOf("Content-Type" to "multipart/x-mixed-replace; boundary=frame"))
        val out = res.raw()
        var last = -1L
        while (true) {
            Hub.viewerSeenMs = System.currentTimeMillis()
            val seq = Hub.jpegSeq
            val jpg = Hub.latestJpeg
            if (jpg != null && seq != last) {
                out.write("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpg.size}\r\n\r\n".toByteArray())
                out.write(jpg)
                out.write("\r\n".toByteArray())
                out.flush()
                last = seq
            }
            Thread.sleep(40)
        }
    }
}
