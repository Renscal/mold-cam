package com.renscal.timelapse

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Starts the capture service after the phone reboots. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            context.startForegroundService(Intent(context, CaptureService::class.java))
        }
    }
}
