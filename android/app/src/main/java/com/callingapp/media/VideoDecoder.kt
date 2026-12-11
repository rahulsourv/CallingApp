package com.callingapp.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface
import com.callingapp.net.StreamConfig

/**
 * Hardware decoder rendering straight into a Surface (zero copy), in low-latency mode where supported.
 * Frames are rendered the moment they are decoded.
 */
class VideoDecoder(
    private val cfg: StreamConfig,
    private val surface: Surface,
    private val onRendered: (ptsUs: Long) -> Unit,
) {
    private class Pending(val data: ByteArray, val flags: Int, val ptsUs: Long)

    private val thread = HandlerThread("decoder", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private lateinit var codec: MediaCodec
    private val lock = Any()
    private val freeInputs = ArrayDeque<Int>()
    private val pending = ArrayDeque<Pending>()
    @Volatile private var running = false
    var lowLatency = false
        private set
    var name = ""
        private set
    @Volatile var overflowDrops = 0
        private set

    fun start() {
        codec = MediaCodec.createDecoderByType(cfg.mime)
        name = codec.name
        val caps = codec.codecInfo.getCapabilitiesForType(cfg.mime)
        val f = MediaFormat.createVideoFormat(cfg.mime, cfg.width, cfg.height).apply {
            setInteger(MediaFormat.KEY_ROTATION, cfg.rotation)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, cfg.width * cfg.height * 3 / 2)
            if (Build.VERSION.SDK_INT >= 30 &&
                caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
            ) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                lowLatency = true
            }
        }
        codec.setCallback(callback, Handler(thread.looper))
        codec.configure(f, surface, null, 0)
        codec.start()
        running = true
        enqueue(Pending(cfg.csd, MediaCodec.BUFFER_FLAG_CODEC_CONFIG, 0))
        Log.i(TAG, "decoder $name ${cfg.width}x${cfg.height} rot=${cfg.rotation} lowLatency=$lowLatency")
    }

    fun submit(data: ByteArray, keyFrame: Boolean, ptsUs: Long) {
        enqueue(Pending(data, if (keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0, ptsUs))
    }

    private fun enqueue(p: Pending) {
        synchronized(lock) {
            if (!running) return
            if (pending.size > 30) { // decoder can't keep up: drop backlog
                pending.clear(); overflowDrops++
                if (p.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME == 0) return
            }
            pending.addLast(p)
            drainLocked()
        }
    }

    private fun drainLocked() {
        while (running && freeInputs.isNotEmpty() && pending.isNotEmpty()) {
            val idx = freeInputs.removeFirst()
            val p = pending.removeFirst()
            try {
                val buf = codec.getInputBuffer(idx) ?: continue
                if (p.data.size > buf.capacity()) {
                    Log.w(TAG, "frame ${p.data.size} > input capacity ${buf.capacity()}, dropped")
                    freeInputs.addFirst(idx)
                    continue
                }
                buf.clear()
                buf.put(p.data)
                codec.queueInputBuffer(idx, 0, p.data.size, p.ptsUs, p.flags)
            } catch (e: IllegalStateException) {
                Log.w(TAG, "queueInput", e)
            }
        }
    }

    fun release() {
        synchronized(lock) { running = false }
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
        thread.quitSafely()
    }

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(c: MediaCodec, index: Int) = synchronized(lock) {
            freeInputs.addLast(index)
            drainLocked()
        }

        override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (!running) return
            try {
                c.releaseOutputBuffer(index, true)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) onRendered(info.presentationTimeUs)
            } catch (_: IllegalStateException) {}
        }

        override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
            Log.e(TAG, "decoder error", e)
        }

        override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {
            Log.i(TAG, "decoder output format $format")
        }
    }

    companion object { private const val TAG = "VideoDecoder" }
}
