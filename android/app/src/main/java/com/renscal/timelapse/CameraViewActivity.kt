package com.renscal.timelapse

import android.app.Activity
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

// Shows what the camera sees, refreshed about 6 times a second while it is open.
class CameraViewActivity : Activity() {

    private lateinit var image: ImageView
    private lateinit var status: TextView
    private lateinit var zoomLabel: TextView
    private lateinit var stackBtn: Button
    private val ui = Handler(Looper.getMainLooper())
    private var shownSeq = -1L
    private val tick = object : Runnable {
        override fun run() {
            // Tell the capture service someone is watching, so it keeps producing frames.
            Hub.viewerSeenMs = System.currentTimeMillis()
            val seq = Hub.jpegSeq
            val jpg = Hub.latestJpeg
            if (jpg != null && seq != shownSeq) {
                BitmapFactory.decodeByteArray(jpg, 0, jpg.size)?.let {
                    image.setImageBitmap(it)
                    shownSeq = seq
                }
            }
            status.text = when {
                Hub.camera != "on" -> "Camera: ${Hub.camera}"
                jpg == null -> "Waiting for the first frame..."
                else -> "Live (${Hub.recFrames} frames recorded)"
            }
            zoomLabel.text = "Zoom %.1fx".format(Hub.zoom)
            stackBtn.text = if (Hub.focusStack) "All-in-focus: on" else "All-in-focus: off"
            ui.postDelayed(this, 150)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        image = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        status = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(24, 24, 24, 24)
        }
        zoomLabel = TextView(this).apply { textSize = 15f; setPadding(24, 0, 24, 0) }
        val zoomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(Button(this@CameraViewActivity).apply { text = "Zoom -"; setOnClickListener { CaptureService.instance?.setZoom(Hub.zoom / 1.25f) } })
            addView(zoomLabel)
            addView(Button(this@CameraViewActivity).apply { text = "Zoom +"; setOnClickListener { CaptureService.instance?.setZoom(Hub.zoom * 1.25f) } })
        }
        stackBtn = Button(this).apply {
            text = if (Hub.focusStack) "All-in-focus: on" else "All-in-focus: off"
            setOnClickListener {
                CaptureService.instance?.setFocusStack(!Hub.focusStack)
                text = if (Hub.focusStack) "All-in-focus: on" else "All-in-focus: off"
            }
        }
        val back = Button(this).apply {
            text = "Back"
            setOnClickListener { finish() }
        }
        setContentView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(24, 24, 24, 24)
                addView(status)
                addView(zoomRow)
                addView(stackBtn)
                addView(image, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
                addView(back)
            }
        )
    }

    override fun onResume() {
        super.onResume()
        ui.post(tick)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(tick)
    }
}
