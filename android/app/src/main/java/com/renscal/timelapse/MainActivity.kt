package com.renscal.timelapse

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var info: TextView
    private lateinit var zoomLabel: TextView
    private lateinit var stackBtn: Button
    private lateinit var urlField: EditText
    private lateinit var tokenField: EditText
    private val ui = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            render()
            ui.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        info = TextView(this).apply {
            textSize = 15f
            setPadding(24, 24, 24, 24)
        }
        val start = Button(this).apply {
            text = "Start camera + web server"
            setOnClickListener { requestAndStart() }
        }
        urlField = EditText(this).apply {
            hint = "Server URL"
            setText(Prefs.tunnelUrl(this@MainActivity))
        }
        tokenField = EditText(this).apply {
            hint = "Server device token"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(Prefs.tunnelToken(this@MainActivity))
        }
        val save = Button(this).apply {
            text = "Save server settings"
            setOnClickListener {
                Prefs.saveTunnel(this@MainActivity, urlField.text.toString().trim(), tokenField.text.toString().trim())
                if (CaptureService.instance != null) CaptureService.instance?.restartTunnel()
                else startCapture()
            }
        }
        val view = Button(this).apply {
            text = "View camera"
            setOnClickListener { startActivity(Intent(this@MainActivity, CameraViewActivity::class.java)) }
        }
        zoomLabel = TextView(this).apply { textSize = 15f; setPadding(24, 0, 24, 0) }
        val zoomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(Button(this@MainActivity).apply { text = "Zoom -"; setOnClickListener { CaptureService.instance?.setZoom(Hub.zoom / 1.25f) } })
            addView(zoomLabel)
            addView(Button(this@MainActivity).apply { text = "Zoom +"; setOnClickListener { CaptureService.instance?.setZoom(Hub.zoom * 1.25f) } })
        }
        stackBtn = Button(this).apply {
            text = if (Hub.focusStack) "All-in-focus: on" else "All-in-focus: off"
            setOnClickListener {
                CaptureService.instance?.setFocusStack(!Hub.focusStack)
                text = if (Hub.focusStack) "All-in-focus: on" else "All-in-focus: off"
            }
        }
        val stop = Button(this).apply {
            text = "Stop"
            setOnClickListener { stopService(Intent(this@MainActivity, CaptureService::class.java)) }
        }
        setContentView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(24, 24, 24, 24)
                addView(info)
                addView(urlField)
                addView(tokenField)
                addView(save)
                addView(start)
                addView(view)
                addView(zoomRow)
                addView(stackBtn)
                addView(stop)
            }
        )
    }

    override fun onResume() {
        super.onResume()
        ui.post(refresh)
        // Start on its own whenever the app is opened, unless it is already running.
        if (CaptureService.instance == null) requestAndStart()
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(refresh)
    }

    private fun render() {
        val ip = CaptureService.localIp()
        val token = Prefs.token(this)
        zoomLabel.text = "Zoom %.1fx".format(Hub.zoom)
        stackBtn.text = if (Hub.focusStack) "All-in-focus: on" else "All-in-focus: off"
        info.text = buildString {
            appendLine("Web UI (same Wi-Fi):")
            appendLine("http://$ip:${CaptureService.PORT}/?token=$token")
            appendLine()
            appendLine("Camera: ${Hub.camera}  (zoom ${"%.1f".format(Hub.zoom)}x)")
            appendLine("Recording: ${if (Hub.recording) "yes, ${Hub.recFrames} frames" else "no"}")
            appendLine("Twitch: ${Hub.twitch}")
            appendLine("Server link: ${Hub.tunnel}")
            if (Hub.error.isNotEmpty()) appendLine("Last error: ${Hub.error}")
        }
    }

    private fun requestAndStart() {
        val perms = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startCapture() else requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) startCapture()
    }

    private fun startCapture() {
        startForegroundService(Intent(this, CaptureService::class.java))
    }
}
