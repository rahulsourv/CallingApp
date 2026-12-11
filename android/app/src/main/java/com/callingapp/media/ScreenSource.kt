package com.callingapp.media

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface

/**
 * Mirrors the phone screen into a Surface (the encoder's input) through MediaProjection.
 * Zero-copy like the camera path: compositor -> encoder, no CPU pixel work.
 */
class ScreenSource(
    private val projection: MediaProjection,
    private val width: Int,
    private val height: Int,
    private val dpi: Int,
    private val onStopped: () -> Unit,
) {
    private var display: VirtualDisplay? = null
    @Volatile private var stopped = false
    private val main = Handler(Looper.getMainLooper())

    private val callback = object : MediaProjection.Callback() {
        override fun onStop() {
            // User tapped "Stop sharing" in the status bar, or the system revoked it.
            if (!stopped) main.post { onStopped() }
        }
    }

    fun start(target: Surface) {
        projection.registerCallback(callback, main) // must happen before createVirtualDisplay (Android 14+)
        display = projection.createVirtualDisplay(
            "callingapp-share", width, height, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, target, null, null,
        )
        Log.i(TAG, "sharing screen ${width}x$height @${dpi}dpi")
    }

    fun stop() {
        if (stopped) return
        stopped = true
        try { display?.release() } catch (_: Exception) {}
        display = null
        try { projection.unregisterCallback(callback) } catch (_: Exception) {}
        try { projection.stop() } catch (_: Exception) {}
    }

    companion object { private const val TAG = "ScreenSource" }
}
