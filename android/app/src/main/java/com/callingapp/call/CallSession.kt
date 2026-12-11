package com.callingapp.call

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.callingapp.media.AudioEngine
import com.callingapp.media.CameraSource
import com.callingapp.media.EncodeConfig
import com.callingapp.media.VideoDecoder
import com.callingapp.media.VideoEncoder
import com.callingapp.media.ScreenSource
import com.callingapp.net.FrameAssembler
import com.callingapp.net.Proto
import com.callingapp.net.Stats
import com.callingapp.net.StreamConfig
import com.callingapp.net.Transport
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import kotlin.random.Random

/** Everything a session needs to know about what to send/receive and how to reach the peer. */
data class MediaPlan(
    val enc: EncodeConfig?, // null = don't send video
    val cameraId: String?,
    val sensorOrientation: Int,
    val receiveVideo: Boolean,
    val audio: Boolean,
    val speaker: Boolean,
    val fixedPeer: InetSocketAddress? = null, // lab/loopback: skip connectivity checks
    val directCandidates: List<InetSocketAddress> = emptyList(),
    val relay: InetSocketAddress? = null,
    val relayToken: String = "",
    val relaySide: Int = 0,
    val relayMaxBitrate: Int = 8_000_000,
    val simulatedLoss: Double = 0.0,
    val pacingFactor: Double = 3.0,
)

/**
 * One call's media: camera -> encoder -> our UDP protocol -> peer, peer -> assembler -> decoder -> screen,
 * plus audio both ways.
 *
 * Path selection (our own small "ICE"): probe every direct address of the peer (same Wi-Fi = best quality)
 * while binding to our relay. Direct wins if it answers; otherwise media goes through the relay, and we keep
 * probing so we can upgrade to direct later.
 */
class CallSession(
    private val ctx: Context,
    private val transport: Transport,
    private val plan: MediaPlan,
    val stats: Stats,
    private val events: Events,
) : Transport.Listener, VideoEncoder.Listener, FrameAssembler.Output {

    interface Events {
        fun onRemoteVideoSize(width: Int, height: Int, screen: Boolean)
        fun onShareStopped() {}
        fun onPeerCamera(on: Boolean) {}
        fun onPeerCamSize(width: Int, height: Int) {}
        fun onConnected(path: String)
        fun onFatal(message: String)
        fun onMediaTimeout()
    }

    private val assembler = FrameAssembler(stats, this)

    // Stream 2: my camera while my screen is stream 1 (sender), or the peer's camera beside their screen (receiver).
    private val assembler2 = FrameAssembler(stats, SideRx())
    @Volatile private var sideEnc: VideoEncoder? = null
    private var sideCfg: EncodeConfig? = null
    private var sideCsd: ByteArray? = null
    private var sideFrameId = 0
    private var sideTs = Long.MIN_VALUE
    @Volatile var cameraOn = true; private set
    @Volatile var peerCameraOn = true; private set
    @Volatile private var decoder2: VideoDecoder? = null
    @Volatile private var peerCamSurface: Surface? = null
    private var lastCfg2: StreamConfig? = null
    @Volatile private var encoder: VideoEncoder? = null
    private var camera: CameraSource? = null
    private var screen: ScreenSource? = null
    @Volatile private var activeEnc: EncodeConfig? = plan.enc
    private var localPreview: Surface? = null
    private var lastRemoteCfg: StreamConfig? = null
    private val decoderLock = Any()
    val sharing get() = screen != null
    private var audio: AudioEngine? = null
    @Volatile private var decoder: VideoDecoder? = null
    @Volatile private var remoteSurface: Surface? = null

    private var csd: ByteArray? = null
    private var frameId = 0
    private var lastKeyReqNs = 0L
    private var lastPingNs = 0L
    private var bestRttUs = Long.MAX_VALUE
    private val ctrl = ByteArray(Proto.MAX_DATAGRAM)
    private var tsToElapsedUs: Long = Long.MIN_VALUE

    // connectivity
    private val startNs = System.nanoTime()
    @Volatile var path = "connecting"; private set
    private var directPeer: InetSocketAddress? = null
    private var relayBound = false
    private var lastProbeNs = 0L
    private var lastBindNs = 0L
    private val nonce = Random.nextLong()
    @Volatile private var lastMediaRxNs = System.nanoTime()
    private var connectedNotified = false
    @Volatile private var stopped = false

    val txDesc: String
        get() = activeEnc?.let {
            val codec = if (it.mime.endsWith("hevc")) "HEVC" else "H.264"
            val src = if (it.screen) "SCREEN" else "cam${camera?.fpsRange ?: ""}"
            "$codec ${it.width}x${it.height}@${it.fps} $src ${currentBitrate / 1_000_000.0} Mbps ${if (it.cbr) "CBR" else "VBR"}"
        } ?: "audio only"

    @Volatile private var currentBitrate = plan.enc?.bitrate ?: 0

    fun start(localPreview: Surface?, remote: Surface?) {
        remoteSurface = remote
        transport.simulatedLoss = plan.simulatedLoss
        transport.pacingBps = pacingFor(currentBitrate)
        transport.listener = this
        transport.start()

        plan.fixedPeer?.let { transport.peer = it; setConnected("fixed") }

        this.localPreview = localPreview
        startCamera()
        if (plan.audio) {
            audio = AudioEngine(ctx) { p, n -> transport.sendControl(p, n) }.also { it.start(plan.speaker) }
        }
    }

    // ------------------------------------------------------------------ video sources (main thread)

    // The camera in use; flipCamera() changes it. Its mounting angle goes to the peer as the stream rotation.
    @Volatile private var camId: String? = plan.cameraId
    @Volatile private var camOrientation: Int = plan.sensorOrientation
    val cameraId get() = camId

    val zoom get() = camera?.zoom ?: 1f
    val maxZoom get() = camera?.maxZoom ?: 1f
    fun setZoom(z: Float) { camera?.setZoom(z) }

    /** Switch front <-> back without restarting the encoder: the next keyframe carries the new rotation. */
    fun switchCamera(id: String, orientation: Int) {
        if (stopped) return
        camId = id; camOrientation = orientation
        val enc = encoder ?: return
        if (screen != null || camera == null) return // sharing: used when the camera comes back
        tsToElapsedUs = Long.MIN_VALUE // the other sensor may use a different clock
        openCamera(id, plan.enc!!.fps, enc)
        enc.requestKeyFrame()
    }

    private fun startCamera() {
        val cfg = plan.enc ?: return
        val camId = camId ?: return
        activeEnc = cfg.copy(bitrate = currentBitrate.takeIf { it > 0 } ?: cfg.bitrate)
        val enc = VideoEncoder(activeEnc!!, this)
        enc.start()
        encoder = enc
        if (cameraOn) openCamera(camId, cfg.fps, enc)
    }

    private fun openCamera(camId: String, fps: Int, enc: VideoEncoder) {
        val keepZoom = camera?.takeIf { it.cameraId == camId }?.zoom ?: 1f
        camera?.close()
        val cam = CameraSource(ctx, camId, fps) { events.onFatal(it) }
        cam.open(listOfNotNull(localPreview, enc.inputSurface))
        cam.setZoom(keepZoom)
        camera = cam
    }

    private fun stopVideoSource() {
        screen?.stop(); screen = null
        camera?.close(); camera = null
        encoder?.stop(); encoder = null
        sideEnc?.stop(); sideEnc = null; sideCsd = null
        csd = null
        tsToElapsedUs = Long.MIN_VALUE // the new source may use a different clock
    }

    /** Replace the camera with the phone screen (Discord-style "Share screen"). */
    fun startScreenShare(projection: android.media.projection.MediaProjection, cfg: EncodeConfig, dpi: Int, side: EncodeConfig?) {
        if (stopped) { projection.stop(); return }
        stopVideoSource()
        var c = cfg
        if (path == "relay" && c.bitrate > plan.relayMaxBitrate) c = c.copy(bitrate = plan.relayMaxBitrate)
        activeEnc = c
        currentBitrate = c.bitrate
        transport.pacingBps = pacingFor(c.bitrate)
        val enc = VideoEncoder(c, this)
        enc.start()
        encoder = enc
        val src = ScreenSource(projection, c.width, c.height, dpi) { stopScreenShare(); events.onShareStopped() }
        src.start(enc.inputSurface)
        screen = src
        sideCfg = side
        if (cameraOn) startSideCamera()
    }

    /** While sharing, the camera keeps going as a small second stream (until it's turned off). */
    private fun startSideCamera() {
        val cfg = sideCfg ?: return
        val id = camId ?: return
        if (sideEnc != null) return
        try {
            val enc = VideoEncoder(cfg, SideTx())
            enc.start()
            sideEnc = enc
            sideTs = Long.MIN_VALUE
            openCamera(id, cfg.fps, enc)
        } catch (e: Exception) {
            Log.w(TAG, "camera beside the screen failed", e)
            stopSideCamera()
        }
    }

    private fun stopSideCamera() {
        camera?.close(); camera = null
        sideEnc?.stop(); sideEnc = null; sideCsd = null
    }

    /** Camera on/off. Off: the peer sees my avatar instead of a frozen picture. */
    fun setCameraOn(on: Boolean) {
        if (stopped || on == cameraOn) return
        cameraOn = on
        if (screen != null) {
            if (on) startSideCamera() else stopSideCamera()
        } else {
            val enc = encoder
            val id = camId
            if (on && enc != null && id != null) { openCamera(id, plan.enc!!.fps, enc); enc.requestKeyFrame() }
            if (!on) { camera?.close(); camera = null }
        }
        stateDirty = true // sent from the network thread (never the main thread)
    }

    @Volatile private var stateDirty = false

    private fun sendState() = transport.sendControl(byteArrayOf(Proto.T_STATE, if (cameraOn) 1 else 0))

    /** Where the peer's camera goes while they share their screen (null: not shown). */
    fun setPeerCamSurface(surface: Surface?) {
        if (stopped) return
        synchronized(decoderLock) {
            if (surface === peerCamSurface) return
            peerCamSurface = surface
            decoder2?.release(); decoder2 = null
        }
        if (surface != null) Thread({
            synchronized(decoderLock) {
                if (stopped || peerCamSurface !== surface || decoder2 != null) return@synchronized
                val cfg = lastCfg2 ?: return@synchronized
                createDecoder2(cfg, surface)
                assembler2.requestResync()
            }
            transport.sendControl(byteArrayOf(Proto.T_PLI2, 0))
        }, "peer-cam").start()
    }

    private fun createDecoder2(cfg: StreamConfig, surface: Surface) {
        val dec = VideoDecoder(cfg, surface) { }
        try {
            dec.start()
            decoder2 = dec
            val rotated = cfg.rotation % 180 != 0
            events.onPeerCamSize(if (rotated) cfg.height else cfg.width, if (rotated) cfg.width else cfg.height)
        } catch (e: Exception) {
            Log.w(TAG, "peer camera decoder failed", e)
            try { dec.release() } catch (_: Exception) {}
        }
    }

    private inner class SideTx : VideoEncoder.Listener {
        override fun onCodecConfig(csd: ByteArray) {
            sideCsd = csd
            transport.sendConfig(sideConfig(csd), 1)
        }

        override fun onEncodedFrame(data: ByteArray, keyFrame: Boolean, ptsUs: Long) {
            if (sideTs == Long.MIN_VALUE) {
                val real = SystemClock.elapsedRealtimeNanos() / 1000
                val mono = System.nanoTime() / 1000
                sideTs = if (kotlin.math.abs(real - ptsUs) <= kotlin.math.abs(mono - ptsUs)) 0L else real - mono
            }
            if (keyFrame) sideCsd?.let { transport.sendConfig(sideConfig(it), 1) }
            transport.sendVideoFrame(sideFrameId++, data, keyFrame, ptsUs + sideTs, 1)
        }

        override fun onEncoderError(e: Exception) { Log.w(TAG, "camera encoder (beside screen)", e) }

        private fun sideConfig(csd: ByteArray): StreamConfig {
            val c = sideCfg!!
            return StreamConfig(StreamConfig.codecId(c.mime), c.width, c.height, camOrientation, c.fps, csd)
        }
    }

    private inner class SideRx : FrameAssembler.Output {
        override fun onStreamConfig(cfg: StreamConfig) {
            if (stopped) return
            synchronized(decoderLock) {
                lastCfg2 = cfg
                decoder2?.release(); decoder2 = null
                val surface = peerCamSurface ?: return
                createDecoder2(cfg, surface)
            }
        }

        override fun onFrame(data: ByteArray, keyFrame: Boolean, captureUs: Long) {
            synchronized(decoderLock) {
                try { decoder2?.submit(data, keyFrame, captureUs) } catch (_: IllegalStateException) {}
            }
        }

        override fun sendNack(seqs: IntArray, n: Int) {
            val bb = ByteBuffer.wrap(ctrl)
            bb.put(Proto.T_NACK2); bb.put(0); bb.putShort(n.toShort())
            for (i in 0 until n) bb.putInt(seqs[i])
            transport.sendControl(ctrl, bb.position())
        }

        override fun requestKeyFrame() {
            if (plan.receiveVideo) transport.sendControl(byteArrayOf(Proto.T_PLI2, 0))
        }
    }

    /** Back to the camera. */
    fun stopScreenShare() {
        if (screen == null || stopped) return
        stopVideoSource()
        currentBitrate = plan.enc?.bitrate ?: 0
        if (path == "relay") capBitrateForRelay()
        transport.pacingBps = pacingFor(currentBitrate)
        startCamera()
    }

    // A surface can feed only one producer: while the camera lets go of a surface the decoder must wait.
    @Volatile private var decoderHoldUntil = 0L

    /**
     * Activity surfaces come and go (app to background and back), and the call screen swaps them
     * (tap the self-view: camera on the big view, peer on the small one). Media keeps flowing.
     */
    fun setSurfaces(local: Surface?, remote: Surface?) {
        if (stopped) return
        val remoteChanged = remote !== remoteSurface
        val cameraHadRemote = remote != null && remote === localPreview
        if (remoteChanged) synchronized(decoderLock) {
            remoteSurface = remote
            decoder?.release(); decoder = null // frees the surface right away, so the camera may take it
        }
        if (local !== localPreview) {
            localPreview = local
            val enc = if (screen == null) encoder else sideEnc
            val fps = if (screen == null) plan.enc!!.fps else sideCfg?.fps ?: 15
            val id = camId
            if (camera != null && enc != null && id != null) openCamera(id, fps, enc)
        }
        if (remoteChanged && remote != null) {
            val wait = if (cameraHadRemote) 400L else 0L
            decoderHoldUntil = SystemClock.elapsedRealtime() + wait
            // Off the main thread: decoder start blocks, and the keyframe request goes over the network.
            Thread({
                if (wait > 0) try { Thread.sleep(wait) } catch (_: InterruptedException) { return@Thread }
                if (stopped) return@Thread
                synchronized(decoderLock) {
                    if (remoteSurface !== remote || decoder != null) return@synchronized
                    val cfg = lastRemoteCfg ?: return@synchronized
                    createDecoder(cfg, remote)
                    assembler.requestResync()
                    requestKeyFrame()
                }
            }, "surface-swap").start()
        }
    }

    fun stop() {
        stopped = true
        screen?.stop(); screen = null
        camera?.close(); camera = null
        encoder?.stop(); encoder = null
        sideEnc?.stop(); sideEnc = null
        audio?.stop(); audio = null
        transport.listener = null
        transport.close()
        synchronized(decoderLock) { decoder?.release(); decoder = null; decoder2?.release(); decoder2 = null }
    }

    fun forceKeyFrame() { encoder?.requestKeyFrame() }
    fun setMuted(m: Boolean) { audio?.muted = m }
    fun setSpeaker(on: Boolean) { audio?.setSpeaker(on) }

    fun setBitrate(bps: Int) {
        currentBitrate = bps
        encoder?.setBitrate(bps)
        transport.pacingBps = pacingFor(bps)
    }

    private fun pacingFor(bps: Int) = (bps * plan.pacingFactor).toLong().coerceAtLeast(10_000_000L)

    private fun setConnected(p: String) {
        path = p
        stats.pathDesc = p
        if (!connectedNotified) {
            connectedNotified = true
            lastMediaRxNs = System.nanoTime()
            events.onConnected(p)
        }
    }

    // ------------------------------------------------------------------ connectivity (receive thread)

    private fun probe(type: Byte, to: InetSocketAddress) {
        val bb = ByteBuffer.wrap(ctrl)
        bb.put(type); bb.put(0); bb.putLong(nonce)
        transport.sendTo(to, ctrl, bb.position())
    }

    private fun bindRelay() {
        val r = plan.relay ?: return
        val tok = plan.relayToken.toByteArray()
        if (tok.size != 16) return
        val p = ByteArray(18)
        p[0] = Proto.RELAY_BIND; p[1] = plan.relaySide.toByte()
        System.arraycopy(tok, 0, p, 2, 16)
        transport.sendTo(r, p)
    }

    private fun connectivityTick(now: Long) {
        if (plan.fixedPeer != null) return
        val sinceStart = now - startNs
        // Probe direct candidates often at first, then slowly (to upgrade relay -> direct later).
        val probeEvery = if (directPeer == null && sinceStart < 3_000_000_000L) 100_000_000L else 1_000_000_000L
        if (directPeer == null && sinceStart < 30_000_000_000L && now - lastProbeNs > probeEvery) {
            lastProbeNs = now
            plan.directCandidates.forEach { probe(Proto.T_PROBE, it) }
        }
        // Relay binding doubles as NAT keepalive.
        val bindEvery = if (relayBound) 2_000_000_000L else 250_000_000L
        if (plan.relay != null && now - lastBindNs > bindEvery) {
            lastBindNs = now
            bindRelay()
        }
        if (directPeer == null && relayBound && path != "relay" && sinceStart > 1_500_000_000L) {
            transport.peer = plan.relay
            capBitrateForRelay()
            setConnected("relay")
        }
        if (connectedNotified && now - lastMediaRxNs > 20_000_000_000L) {
            lastMediaRxNs = now
            events.onMediaTimeout()
        }
    }

    private fun capBitrateForRelay() {
        if (currentBitrate > plan.relayMaxBitrate) setBitrate(plan.relayMaxBitrate)
    }

    private fun onDirect(from: InetSocketAddress) {
        if (directPeer != null) return
        directPeer = from
        transport.peer = from
        activeEnc?.let { if (currentBitrate < it.bitrate) setBitrate(it.bitrate) }
        if (connectedNotified) { path = "direct"; stats.pathDesc = "direct ${from.address.hostAddress}" }
        else setConnected("direct ${from.address.hostAddress}")
        forceKeyFrame()
    }

    // ------------------------------------------------------------------ encoder thread

    override fun onCodecConfig(csd: ByteArray) {
        this.csd = csd
        transport.sendConfig(streamConfig(csd))
    }

    override fun onEncodedFrame(data: ByteArray, keyFrame: Boolean, ptsUs: Long) {
        if (tsToElapsedUs == Long.MIN_VALUE) {
            val real = SystemClock.elapsedRealtimeNanos() / 1000
            val mono = System.nanoTime() / 1000
            tsToElapsedUs = if (kotlin.math.abs(real - ptsUs) <= kotlin.math.abs(mono - ptsUs)) 0L else real - mono
        }
        if (keyFrame) {
            csd?.let { transport.sendConfig(streamConfig(it)) }
            stats.encKeyFrames.incrementAndGet()
        }
        stats.encFrames.incrementAndGet()
        stats.encBytes.addAndGet(data.size.toLong())
        transport.sendVideoFrame(frameId++, data, keyFrame, ptsUs + tsToElapsedUs)
    }

    override fun onEncoderError(e: Exception) = events.onFatal("Encoder error: ${e.message}")

    private fun streamConfig(csd: ByteArray): StreamConfig {
        val e = activeEnc!!
        return StreamConfig(
            codec = StreamConfig.codecId(e.mime),
            width = e.width,
            height = e.height,
            rotation = if (e.screen) 0 else camOrientation,
            fps = e.fps,
            csd = csd,
            screen = e.screen,
        )
    }

    // ------------------------------------------------------------------ receive thread

    override fun onPacket(buf: ByteArray, len: Int, from: InetSocketAddress) {
        val now = System.nanoTime()
        when (buf[0]) {
            Proto.T_VIDEO, Proto.T_CONFIG -> {
                lastMediaRxNs = now
                if (plan.receiveVideo) assembler.onPacket(buf, len, now)
            }
            Proto.T_VIDEO2, Proto.T_CONFIG2 -> {
                lastMediaRxNs = now
                if (plan.receiveVideo) assembler2.onPacket(buf, len, now)
            }
            Proto.T_NACK2 -> {
                val bb = ByteBuffer.wrap(buf, 2, len - 2)
                val n = (bb.getShort().toInt() and 0xFFFF).coerceAtMost((len - 4) / 4)
                val seqs = IntArray(n) { bb.getInt() }
                transport.retransmit(seqs, n, 1)
            }
            Proto.T_PLI2 -> sideEnc?.requestKeyFrame()
            Proto.T_STATE -> {
                val on = buf[1].toInt() and 1 != 0
                if (on != peerCameraOn) { peerCameraOn = on; events.onPeerCamera(on) }
            }
            Proto.T_AUDIO -> { lastMediaRxNs = now; audio?.onPacket(buf, len) }
            Proto.T_NACK -> {
                val bb = ByteBuffer.wrap(buf, 2, len - 2)
                val n = (bb.getShort().toInt() and 0xFFFF).coerceAtMost((len - 4) / 4)
                val seqs = IntArray(n) { bb.getInt() }
                transport.retransmit(seqs, n)
            }
            Proto.T_PLI -> {
                stats.pliReceived.incrementAndGet()
                if (now - lastKeyReqNs > 150_000_000L) {
                    lastKeyReqNs = now
                    encoder?.requestKeyFrame()
                }
            }
            Proto.T_PING -> {
                lastMediaRxNs = now
                val t0 = ByteBuffer.wrap(buf, 2, 8).getLong()
                val bb = ByteBuffer.wrap(ctrl)
                bb.put(Proto.T_PONG); bb.put(0); bb.putLong(t0); bb.putLong(nowUs())
                transport.sendControl(ctrl, bb.position())
            }
            Proto.T_PONG -> onPong(buf)
            Proto.T_PROBE -> {
                if (len >= 10 && ByteBuffer.wrap(buf, 2, 8).getLong() == nonce) return // our own probe (loopback)
                probe(Proto.T_PROBE_ACK, from)
                if (directPeer == null) probe(Proto.T_PROBE, from) // peer-reflexive: confirm the reverse direction
            }
            Proto.T_PROBE_ACK -> onDirect(from)
            Proto.RELAY_BOUND -> relayBound = true
        }
    }

    private fun onPong(buf: ByteArray) {
        val bb = ByteBuffer.wrap(buf, 2, 16)
        val t0 = bb.getLong(); val t1 = bb.getLong()
        val rtt = nowUs() - t0
        if (rtt !in 0..5_000_000) return
        stats.rttUs = if (stats.rttUs == 0L) rtt else (stats.rttUs * 7 + rtt) / 8
        assembler.rttNs = stats.rttUs * 1000
        if (rtt <= bestRttUs * 5 / 4 + 200) {
            bestRttUs = minOf(bestRttUs, rtt)
            val off = t1 - (t0 + rtt / 2)
            stats.clockOffsetUs = if (stats.clockOffsetUs == 0L) off else (stats.clockOffsetUs * 3 + off) / 4
        }
    }

    override fun onTick(nowNs: Long) {
        connectivityTick(nowNs)
        if (transport.peer == null) return
        assembler.onTick(nowNs)
        assembler2.onTick(nowNs)
        if (stateDirty) { stateDirty = false; sendState() }
        if (nowNs - lastPingNs > 500_000_000L) {
            lastPingNs = nowNs
            sendState()
            val bb = ByteBuffer.wrap(ctrl)
            bb.put(Proto.T_PING); bb.put(0); bb.putLong(nowUs())
            transport.sendControl(ctrl, bb.position())
        }
    }

    override fun onStreamConfig(cfg: StreamConfig) {
        if (stopped) return
        Log.i(TAG, "remote stream ${cfg.codecLabel} ${cfg.width}x${cfg.height}@${cfg.fps} rot=${cfg.rotation} screen=${cfg.screen}")
        synchronized(decoderLock) {
            lastRemoteCfg = cfg
            if (SystemClock.elapsedRealtime() < decoderHoldUntil) return // the pending swap creates it
            decoder?.release(); decoder = null
            val surface = remoteSurface ?: return
            createDecoder(cfg, surface)
        }
    }

    private fun createDecoder(cfg: StreamConfig, surface: Surface) {
        val dec = VideoDecoder(cfg, surface) { captureUs -> onRendered(captureUs) }
        try {
            dec.start()
            decoder = dec
            stats.rxDesc = "${cfg.codecLabel} ${cfg.width}x${cfg.height}@${cfg.fps}${if (cfg.screen) " SCREEN" else ""}  ${dec.name}${if (dec.lowLatency) " LL" else ""}"
            val rotated = cfg.rotation % 180 != 0
            events.onRemoteVideoSize(if (rotated) cfg.height else cfg.width, if (rotated) cfg.width else cfg.height, cfg.screen)
        } catch (e: Exception) {
            try { dec.release() } catch (_: Exception) {}
            events.onFatal("Decoder failed: ${e.message}")
        }
    }

    override fun onFrame(data: ByteArray, keyFrame: Boolean, captureUs: Long) {
        synchronized(decoderLock) {
            try { decoder?.submit(data, keyFrame, captureUs) } catch (_: IllegalStateException) {}
        }
    }

    override fun sendNack(seqs: IntArray, n: Int) {
        val bb = ByteBuffer.wrap(ctrl)
        bb.put(Proto.T_NACK); bb.put(0); bb.putShort(n.toShort())
        for (i in 0 until n) bb.putInt(seqs[i])
        transport.sendControl(ctrl, bb.position())
        stats.nackPackets.incrementAndGet()
    }

    override fun requestKeyFrame() {
        if (plan.receiveVideo) transport.sendControl(byteArrayOf(Proto.T_PLI, 0))
    }

    // ------------------------------------------------------------------ decoder thread

    private fun onRendered(captureUs: Long) {
        stats.decFrames.incrementAndGet()
        val lat = nowUs() - (captureUs - stats.clockOffsetUs)
        stats.lastRawLatencyUs = lat
        if (lat in 0..5_000_000) {
            stats.latencySumUs.addAndGet(lat)
            stats.latencyCount.incrementAndGet()
        }
    }

    private fun nowUs() = SystemClock.elapsedRealtimeNanos() / 1000

    companion object { private const val TAG = "CallSession" }
}
