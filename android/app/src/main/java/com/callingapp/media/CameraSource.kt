package com.callingapp.media

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Surface

/**
 * Camera2 capture straight into the encoder's input surface (+ a local preview surface).
 * Locks the AE frame-rate range to the target fps so the encoder gets a steady cadence.
 */
class CameraSource(
    private val ctx: Context,
    val cameraId: String,
    private val fps: Int,
    private val onError: (String) -> Unit,
) {
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    @Volatile private var closed = false
    var fpsRange: Range<Int>? = null
        private set

    /** Zoom the phone camera supports: 1x up to maxZoom. Applies to the preview and the encoded stream. */
    var maxZoom = 1f
        private set
    @Volatile var zoom = 1f
        private set
    private var useZoomRatio = false
    private var activeArray: android.graphics.Rect? = null
    private var targets: List<Surface> = emptyList()

    @SuppressLint("MissingPermission")
    fun open(targets: List<Surface>) {
        val cm = ctx.getSystemService(CameraManager::class.java)
        val ch = cm.getCameraCharacteristics(cameraId)
        fpsRange = pickFpsRange(ch, fps)
        this.targets = targets
        activeArray = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val ratioRange = if (android.os.Build.VERSION.SDK_INT >= 30) ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null
        if (ratioRange != null && ratioRange.upper > 1f) { useZoomRatio = true; maxZoom = ratioRange.upper }
        else maxZoom = ch.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                if (closed) { d.close(); return }
                device = d
                startSession(d, targets)
            }
            override fun onDisconnected(d: CameraDevice) { d.close(); device = null }
            override fun onError(d: CameraDevice, error: Int) {
                d.close(); device = null
                onError("Camera error $error")
            }
        }, handler)
    }

    @Suppress("DEPRECATION")
    private fun startSession(d: CameraDevice, targets: List<Surface>) {
        d.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (closed) { s.close(); return }
                session = s
                try {
                    s.setRepeatingRequest(request(d), null, handler)
                } catch (e: Exception) {
                    onError("Camera request failed: ${e.message}")
                }
            }
            override fun onConfigureFailed(s: CameraCaptureSession) {
                onError("Camera session configuration failed (size/fps combination not supported)")
            }
        }, handler)
    }

    private fun request(d: CameraDevice) = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
        targets.forEach { addTarget(it) }
        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        fpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        // EIS adds latency and crops; keep it off for calls.
        set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        if (zoom > 1f) {
            if (useZoomRatio && android.os.Build.VERSION.SDK_INT >= 30) set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
            else activeArray?.let { a ->
                val w = (a.width() / zoom).toInt(); val h = (a.height() / zoom).toInt()
                val l = a.left + (a.width() - w) / 2; val t = a.top + (a.height() - h) / 2
                set(CaptureRequest.SCALER_CROP_REGION, android.graphics.Rect(l, t, l + w, t + h))
            }
        }
    }.build()

    /** Pinch zoom. Lens switching on multi-camera phones is done by the camera itself with CONTROL_ZOOM_RATIO. */
    fun setZoom(z: Float) {
        val nz = z.coerceIn(1f, maxZoom)
        if (nz == zoom) return
        zoom = nz
        handler.post {
            val d = device ?: return@post
            val s = session ?: return@post
            if (closed) return@post
            try { s.setRepeatingRequest(request(d), null, handler) } catch (_: Exception) {}
        }
    }

    fun close() {
        closed = true
        try { session?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        session = null; device = null
        thread.quitSafely()
    }

    companion object {
        /** Prefer a fixed [fps,fps] range; otherwise the range ending at fps with the highest floor. */
        fun pickFpsRange(ch: CameraCharacteristics, fps: Int): Range<Int>? {
            val ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
            ranges.firstOrNull { it.lower == fps && it.upper == fps }?.let { return it }
            ranges.filter { it.upper == fps }.maxByOrNull { it.lower }?.let { return it }
            return ranges.filter { it.upper <= fps }.maxWithOrNull(compareBy({ it.upper }, { it.lower }))
                .also { Log.w("CameraSource", "no AE range for $fps fps, using $it") }
        }
    }
}
