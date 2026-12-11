package com.callingapp.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface

data class EncodeConfig(
    val codecName: String,
    val mime: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrate: Int,
    val cbr: Boolean,
    val screen: Boolean = false,
)

/**
 * Hardware encoder fed directly by the camera through an input Surface (zero copy).
 * Tuned for real-time: no B-frames, realtime priority, low-latency output, keyframes on demand.
 */
class VideoEncoder(private val cfg: EncodeConfig, private val listener: Listener) {

    interface Listener {
        /** Codec parameter sets (VPS/SPS/PPS). */
        fun onCodecConfig(csd: ByteArray)
        fun onEncodedFrame(data: ByteArray, keyFrame: Boolean, ptsUs: Long)
        fun onEncoderError(e: Exception)
    }

    private val thread = HandlerThread("encoder", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private lateinit var codec: MediaCodec
    lateinit var inputSurface: Surface
        private set
    @Volatile private var running = false

    fun start() {
        codec = MediaCodec.createByCodecName(cfg.codecName)
        val f = MediaFormat.createVideoFormat(cfg.mime, cfg.width, cfg.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, cfg.bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, cfg.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10) // keyframes mostly on demand (PLI)
            setInteger(MediaFormat.KEY_PRIORITY, 0) // realtime
            setInteger(MediaFormat.KEY_LATENCY, 1) // emit each frame immediately
            setInteger(MediaFormat.KEY_OPERATING_RATE, cfg.fps)
            // A still screen produces no new frames; repeat the last one so keyframes/PLI still get answered.
            if (cfg.screen) setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            val caps = codec.codecInfo.getCapabilitiesForType(cfg.mime)
            val mode = if (cfg.cbr) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            if (caps.encoderCapabilities.isBitrateModeSupported(mode)) setInteger(MediaFormat.KEY_BITRATE_MODE, mode)
            if (cfg.mime == MediaFormat.MIMETYPE_VIDEO_AVC) {
                val high = caps.profileLevels.filter { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh }
                    .maxByOrNull { it.level }
                if (high != null) {
                    setInteger(MediaFormat.KEY_PROFILE, high.profile)
                    setInteger(MediaFormat.KEY_LEVEL, high.level)
                }
            }
        }
        codec.setCallback(callback, Handler(thread.looper))
        codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = codec.createInputSurface()
        codec.start()
        running = true
        Log.i(TAG, "encoder ${cfg.codecName} ${cfg.width}x${cfg.height}@${cfg.fps} ${cfg.bitrate} bps started")
    }

    fun setBitrate(bps: Int) = params { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps) }

    fun requestKeyFrame() = params { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }

    private inline fun params(fill: Bundle.() -> Unit) {
        if (!running) return
        try { codec.setParameters(Bundle().apply(fill)) } catch (e: IllegalStateException) { Log.w(TAG, "setParameters", e) }
    }

    fun stop() {
        running = false
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
        try { inputSurface.release() } catch (_: Exception) {}
        thread.quitSafely()
    }

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(c: MediaCodec, index: Int) = Unit // surface input

        override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (!running) return
            try {
                val buf = c.getOutputBuffer(index)
                if (buf != null && info.size > 0) {
                    val data = ByteArray(info.size)
                    buf.position(info.offset)
                    buf.get(data, 0, info.size)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) listener.onCodecConfig(data)
                    else listener.onEncodedFrame(data, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0, info.presentationTimeUs)
                }
                c.releaseOutputBuffer(index, false)
            } catch (e: IllegalStateException) {
                if (running) listener.onEncoderError(e)
            }
        }

        override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
            Log.e(TAG, "encoder error", e)
            listener.onEncoderError(e)
        }

        override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {
            Log.i(TAG, "encoder output format $format")
        }
    }

    companion object { private const val TAG = "VideoEncoder" }
}
