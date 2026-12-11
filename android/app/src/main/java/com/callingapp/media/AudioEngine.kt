package com.callingapp.media

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.callingapp.net.Proto
import java.nio.ByteBuffer
import kotlin.concurrent.thread

/**
 * Call audio: 48 kHz mono 16-bit PCM in 10 ms packets (uncompressed = lossless, ~0.8 Mbps; Opus comes later
 * for weak networks). Uses the VOICE_COMMUNICATION path so the phone's own echo canceller and noise
 * suppressor run. The receive side has a small adaptive jitter buffer (30–80 ms).
 */
class AudioEngine(private val ctx: Context, private val sendPacket: (ByteArray, Int) -> Unit) {

    @Volatile var muted = false
    @Volatile private var running = false
    private val queue = ArrayDeque<ByteArray>()
    private val lock = Object()
    private var rec: AudioRecord? = null
    private var track: AudioTrack? = null
    private var recThread: Thread? = null
    private var playThread: Thread? = null
    private val am = ctx.getSystemService(AudioManager::class.java)
    private var effects = mutableListOf<android.media.audiofx.AudioEffect>()
    @Volatile var underruns = 0L; private set
    @Volatile var received = 0L; private set

    @SuppressLint("MissingPermission")
    fun start(speaker: Boolean) {
        running = true
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        setSpeaker(speaker)

        val minOut = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minOut, FRAME_BYTES * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .also { if (Build.VERSION.SDK_INT >= 26) it.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) }
            .build()
        playThread = thread(name = "audio-play") { playLoop() }

        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            val minIn = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            try {
                val r = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(minIn, FRAME_BYTES * 4))
                if (r.state == AudioRecord.STATE_INITIALIZED) {
                    rec = r
                    if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(r.audioSessionId)?.let { it.enabled = true; effects += it }
                    if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(r.audioSessionId)?.let { it.enabled = true; effects += it }
                    if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(r.audioSessionId)?.let { it.enabled = true; effects += it }
                    recThread = thread(name = "audio-rec") { recordLoop(r) }
                } else r.release()
            } catch (e: Exception) {
                Log.w(TAG, "mic unavailable", e)
            }
        }
    }

    fun setSpeaker(on: Boolean) {
        if (Build.VERSION.SDK_INT >= 31) {
            if (on) {
                am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?.let { am.setCommunicationDevice(it) }
            } else am.clearCommunicationDevice()
        } else {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = on
        }
    }

    private fun recordLoop(r: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val pkt = ByteArray(Proto.AUDIO_HDR + FRAME_BYTES)
        var seq = 0
        r.startRecording()
        while (running) {
            var off = 0
            while (off < FRAME_BYTES && running) {
                val n = r.read(pkt, Proto.AUDIO_HDR + off, FRAME_BYTES - off)
                if (n <= 0) break
                off += n
            }
            if (off < FRAME_BYTES || muted) continue
            val bb = ByteBuffer.wrap(pkt)
            bb.put(Proto.T_AUDIO); bb.put(0); bb.putInt(seq++); bb.putLong(SystemClock.elapsedRealtimeNanos() / 1000)
            sendPacket(pkt, pkt.size)
        }
        try { r.stop() } catch (_: Exception) {}
    }

    fun onPacket(buf: ByteArray, len: Int) {
        if (len != Proto.AUDIO_HDR + FRAME_BYTES) return
        val pcm = buf.copyOfRange(Proto.AUDIO_HDR, len)
        received++
        synchronized(lock) {
            queue.addLast(pcm)
            if (queue.size > MAX_FRAMES) while (queue.size > TARGET_FRAMES) queue.removeFirst() // latency grew: catch up
            lock.notifyAll()
        }
    }

    private fun playLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val t = track ?: return
        val silence = ByteArray(FRAME_BYTES)
        t.play()
        var buffering = true
        while (running) {
            val frame: ByteArray? = synchronized(lock) {
                if (buffering && queue.size < PREBUFFER) { lock.wait(5); null }
                else {
                    buffering = false
                    queue.removeFirstOrNull().also { if (it == null) { buffering = true; underruns++ } }
                }
            }
            t.write(frame ?: silence, 0, FRAME_BYTES)
        }
        try { t.stop() } catch (_: Exception) {}
    }

    fun stop() {
        running = false
        synchronized(lock) { lock.notifyAll() }
        recThread?.join(300); playThread?.join(300)
        effects.forEach { try { it.release() } catch (_: Exception) {} }
        try { rec?.release() } catch (_: Exception) {}
        try { track?.release() } catch (_: Exception) {}
        setSpeaker(false)
        am.mode = AudioManager.MODE_NORMAL
    }

    companion object {
        private const val TAG = "AudioEngine"
        const val RATE = 48_000
        const val FRAME_BYTES = 960 // 10 ms of 48 kHz mono s16
        private const val PREBUFFER = 3
        private const val TARGET_FRAMES = 4
        private const val MAX_FRAMES = 10
    }
}
