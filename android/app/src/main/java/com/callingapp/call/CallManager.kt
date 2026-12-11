package com.callingapp.call

import android.content.Intent
import android.media.MediaFormat
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.callingapp.App
import com.callingapp.data.Repo
import com.callingapp.media.EncodeConfig
import com.callingapp.net.NetInfo
import com.callingapp.net.Stats
import com.callingapp.net.Transport
import com.callingapp.probe.DeviceProbe
import com.callingapp.probe.ProbeReport
import com.callingapp.ui.CallActivity
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * 1:1 call state machine + signalling over the chat WebSocket.
 *
 *  caller: invite --> (server adds relay token) --> callee rings --> accept --> both start media
 *  Each side tells the other its local addresses (for a direct Wi-Fi path) and its codec capabilities;
 *  each side then encodes at the best quality the *other* phone can decode.
 */
class CallManager(private val app: App, private val repo: Repo) {

    enum class State { IDLE, OUTGOING, RINGING, INCOMING, CONNECTING, ACTIVE, ENDED }

    class Call(val id: String, val peer: Long, val video: Boolean, val outgoing: Boolean) {
        var state = State.IDLE
        var relayPort = 0
        var relayToken = ""
        var relayWs = false
        var peerData: JSONObject? = null
        var connectedAt = 0L
        var endReason = ""
        var path = ""
    }

    fun interface Listener { fun onCallChanged() }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()
    var call: Call? = null; private set
    var session: CallSession? = null; private set
    var stats: Stats? = null; private set
    private var transport: Transport? = null
    private var ringtone: Ringtone? = null
    private var localSurface: Surface? = null
    private var remoteSurface: Surface? = null
    var muted = false; private set
    var speaker = true; private set
    var remoteVideoSize: Pair<Int, Int>? = null; private set
    var remoteIsScreen = false; private set
    var onRemoteVideoSize: ((Int, Int, Boolean) -> Unit)? = null
    var sharing = false; private set
    var cameraOn = true; private set
    var peerCameraOn = true; private set
    var onPeerCamSize: ((Int, Int) -> Unit)? = null
    private var peerCamSurface: Surface? = null

    val probe: ProbeReport by lazy { DeviceProbe.run(app) }

    init {
        repo.callHandler = { onSignal(it) }
        thread { probe } // warm up (codec enumeration takes a moment)
    }

    fun addListener(l: Listener) = listeners.add(l)
    fun removeListener(l: Listener) = listeners.remove(l)
    private fun changed() = listeners.forEach { it.onCallChanged() }

    // ------------------------------------------------------------------ public actions

    fun startCall(peer: Long, video: Boolean) {
        if (call != null) return
        val c = Call(UUID.randomUUID().toString(), peer, video, outgoing = true)
        c.state = State.OUTGOING
        call = c
        remoteVideoSize = null
        bindTransport()
        signal("invite", c, myData(video))
        openCallScreen()
        main.postDelayed({ if (call === c && (c.state == State.OUTGOING || c.state == State.RINGING)) hangup("no_answer") }, RING_TIMEOUT)
        changed()
    }

    fun accept() {
        val c = call ?: return
        if (c.state != State.INCOMING) return
        stopRing()
        signal("accept", c, myData(c.video))
        c.state = State.CONNECTING
        startMediaIfReady()
        changed()
    }

    fun decline() {
        val c = call ?: return
        stopRing()
        signal("reject", c, JSONObject())
        finish(c, "declined")
    }

    fun hangup(reason: String = "hangup") {
        val c = call ?: return
        signal("end", c, JSONObject().put("reason", reason))
        finish(c, reason)
    }

    /** True while the back camera is in use. */
    var rearCamera = false; private set

    /** Front <-> back camera. Returns an error message, or null when it switched. */
    fun flipCamera(): String? {
        val s = session ?: return "Camera isn't running yet"
        val enc = currentEnc ?: return "This is a voice call"
        val cm = app.getSystemService(android.hardware.camera2.CameraManager::class.java)
        val want = if (rearCamera) android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT
                   else android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
        for (id in cm.cameraIdList) {
            val ch = try { cm.getCameraCharacteristics(id) } catch (_: Exception) { continue }
            if (ch.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING) != want) continue
            val map = ch.get(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            // The encoder keeps its size, so the other camera must deliver exactly that size.
            val sizes = map.getOutputSizes(android.media.MediaCodec::class.java) ?: map.getOutputSizes(android.graphics.SurfaceTexture::class.java) ?: continue
            if (sizes.none { it.width == enc.width && it.height == enc.height }) continue
            s.switchCamera(id, ch.get(android.hardware.camera2.CameraCharacteristics.SENSOR_ORIENTATION) ?: 90)
            rearCamera = !rearCamera
            changed()
            return null
        }
        return if (rearCamera) "No front camera found" else "No back camera that supports ${enc.width}x${enc.height}"
    }

    fun setZoom(z: Float) { session?.setZoom(z) }
    val zoom get() = session?.zoom ?: 1f
    val maxZoom get() = session?.maxZoom ?: 1f

    fun toggleCamera() { cameraOn = !cameraOn; session?.setCameraOn(cameraOn); changed() }

    fun attachPeerCam(s: Surface?) { peerCamSurface = s; session?.setPeerCamSurface(s) }

    fun toggleMute() { muted = !muted; session?.setMuted(muted); changed() }
    fun toggleSpeaker() { speaker = !speaker; session?.setSpeaker(speaker); changed() }

    fun attachSurfaces(local: Surface?, remote: Surface?) {
        localSurface = local; remoteSurface = remote
        val s = session
        if (s != null) s.setSurfaces(local, remote) else startMediaIfReady()
    }

    fun detachSurfaces() {
        localSurface = null; remoteSurface = null
        session?.setSurfaces(null, null)
    }

    // ------------------------------------------------------------------ screen share

    val canShare get() = call?.let { it.video && it.state == State.ACTIVE } == true && session != null

    /** Step 2 (after the user allowed capture): the service goes foreground with type mediaProjection, then hands us the projection. */
    fun beginScreenShare(resultCode: Int, data: Intent) {
        if (!canShare) return
        CallService.update(app, call ?: return, share = true, resultCode = resultCode, data = data)
    }

    /** Called by CallService once it may legally create the projection. */
    fun onProjection(projection: android.media.projection.MediaProjection) {
        val s = session
        if (s == null || call?.state != State.ACTIVE) { projection.stop(); return }
        val cfg = screenEncoding()
        if (cfg == null) { projection.stop(); return }
        try {
            s.startScreenShare(projection, cfg, app.resources.displayMetrics.densityDpi, sideCamEncoding())
            sharing = true
        } catch (e: Exception) {
            Log.e(TAG, "screen share failed", e)
            try { projection.stop() } catch (_: Exception) {}
            sharing = false
        }
        changed()
    }

    fun stopScreenShare() {
        session?.stopScreenShare()
        onShareEnded()
    }

    private fun onShareEnded() {
        if (!sharing) return
        sharing = false
        call?.let { if (it.state == State.ACTIVE) CallService.update(app, it, share = false) }
        changed()
    }

    /**
     * Screen-share encoding: native resolution on capable phones (text stays razor sharp),
     * scaled down on weaker ones; same codec the peer already accepted for the camera.
     */
    /** My camera beside a shared screen: small (about 640 wide), 15 fps, under 1 Mbps. */
    private fun sideCamEncoding(): EncodeConfig? {
        val base = currentEnc ?: return null
        val id = session?.cameraId ?: return null
        val cm = app.getSystemService(android.hardware.camera2.CameraManager::class.java)
        val map = try {
            cm.getCameraCharacteristics(id).get(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        } catch (_: Exception) { null } ?: return null
        val sizes = map.getOutputSizes(android.media.MediaCodec::class.java) ?: map.getOutputSizes(android.graphics.SurfaceTexture::class.java) ?: return null
        val ratio = maxOf(base.width, base.height).toDouble() / minOf(base.width, base.height)
        val small = sizes.filter { maxOf(it.width, it.height) in 320..800 }
        val pick = small.filter { kotlin.math.abs(maxOf(it.width, it.height).toDouble() / minOf(it.width, it.height) - ratio) < 0.05 }
            .maxByOrNull { it.width * it.height } ?: small.maxByOrNull { it.width * it.height } ?: return null
        return base.copy(width = pick.width, height = pick.height, fps = 15, bitrate = 700_000, cbr = false, screen = false)
    }

    private fun screenEncoding(): EncodeConfig? {
        val base = currentEnc ?: return null
        val dm = app.resources.displayMetrics
        var w: Int; var h: Int
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val b = app.getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics.bounds
            w = b.width(); h = b.height()
        } else { w = dm.widthPixels; h = dm.heightPixels }
        val tier = probe.tier.name
        val maxLong = when (tier) { "ULTRA", "HIGH" -> 2560; "MEDIUM" -> 1280; else -> 960 }
        val fps = if (tier == "ULTRA") 60 else 30
        val caps = try {
            android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
                .first { it.name == base.codecName }.getCapabilitiesForType(base.mime).videoCapabilities
        } catch (_: Exception) { null }
        var scale = minOf(1.0, maxLong.toDouble() / maxOf(w, h))
        var sw = 0; var sh = 0
        for (i in 0 until 12) {
            sw = ((w * scale).toInt() / 16) * 16
            sh = ((h * scale).toInt() / 16) * 16
            val ok = caps == null || (caps.isSizeSupported(sw, sh) && caps.areSizeAndRateSupported(sw, sh, fps.toDouble()))
            if (ok) break
            scale *= 0.85
        }
        if (sw < 160 || sh < 160) return null
        val recPixels = base.width.toDouble() * base.height
        val bitrate = (base.bitrate * Math.pow(sw.toDouble() * sh / recPixels, 0.75) * fps / base.fps.coerceAtLeast(1))
            .toInt().coerceIn(base.bitrate, maxOf(base.bitrate, 40_000_000))
        return base.copy(width = sw, height = sh, fps = fps, bitrate = bitrate, cbr = false, screen = true)
    }

    private var currentEnc: EncodeConfig? = null

    // ------------------------------------------------------------------ signalling

    private fun signal(sub: String, c: Call, data: JSONObject) {
        repo.sendCallSignal(JSONObject().put("sub", sub).put("callId", c.id).put("to", c.peer).put("data", data))
    }

    private fun myData(video: Boolean): JSONObject {
        val t = transport
        val addrs = JSONArray()
        NetInfo.localIpv4Addresses().forEach { addrs.put(it) }
        return JSONObject().put("video", video).put("port", t?.localPort ?: 0).put("addrs", addrs).put("caps", caps())
    }

    private fun caps(): JSONObject {
        val p = probe
        return JSONObject()
            .put("tier", p.tier.name)
            .put("hevcDec", p.hevcDec != null)
            .put("hevcDec1080", p.hevcDec?.fps1080 ?: 0)
            .put("avcDec1080", p.avcDec?.fps1080 ?: 0)
    }

    private fun onSignal(o: JSONObject) {
        val sub = o.getString("sub")
        val callId = o.getString("callId")
        val c = call
        if (sub == "invite") {
            val data = o.optJSONObject("data") ?: JSONObject()
            if (c != null) { // busy: reject without touching the current call
                repo.sendCallSignal(JSONObject().put("sub", "busy").put("callId", callId).put("to", o.getLong("from")).put("data", JSONObject()))
                return
            }
            val nc = Call(callId, o.getLong("from"), data.optBoolean("video", true), outgoing = false)
            nc.state = State.INCOMING
            nc.relayPort = o.optInt("relayPort")
            nc.relayToken = o.optString("relayToken")
            nc.relayWs = o.optBoolean("relayWs")
            nc.peerData = data
            call = nc
            remoteVideoSize = null
            bindTransport()
            signal("ringing", nc, JSONObject())
            startRing()
            openCallScreen()
            main.postDelayed({ if (call === nc && nc.state == State.INCOMING) { stopRing(); finish(nc, "missed") } }, RING_TIMEOUT)
            changed()
            return
        }
        if (c == null || c.id != callId) return
        when (sub) {
            "relay" -> { c.relayPort = o.optInt("relayPort"); c.relayToken = o.optString("relayToken"); c.relayWs = o.optBoolean("relayWs") }
            "ringing" -> if (c.state == State.OUTGOING) { c.state = State.RINGING; changed() }
            "accept" -> if (c.outgoing && (c.state == State.OUTGOING || c.state == State.RINGING)) {
                c.peerData = o.optJSONObject("data")
                c.state = State.CONNECTING
                startMediaIfReady()
                changed()
            }
            "reject" -> finish(c, "declined")
            "busy" -> finish(c, "busy")
            "unavailable" -> finish(c, "unavailable")
            "end" -> finish(c, if (c.state == State.INCOMING) "missed" else "ended")
            "answered_elsewhere" -> { stopRing(); finish(c, "answered_elsewhere", log = false) }
        }
    }

    // ------------------------------------------------------------------ media

    private fun bindTransport() {
        val st = Stats()
        stats = st
        transport = Transport(0, st).also { it.start() }
    }

    private fun startMediaIfReady() {
        val c = call ?: return
        if (c.state != State.CONNECTING || session != null) return
        if (c.video && (localSurface == null || remoteSurface == null)) return
        val t = transport ?: return
        val st = stats ?: return
        val pd = c.peerData ?: JSONObject()
        val peerPort = pd.optInt("port")
        val direct = buildList {
            val arr = pd.optJSONArray("addrs") ?: JSONArray()
            for (i in 0 until arr.length()) if (peerPort > 0) add(InetSocketAddress(arr.getString(i), peerPort))
        }
        val side = if (c.outgoing) 0 else 1
        // UDP relay when the server has one; otherwise media goes through the server over WebSocket (Render).
        val wsRelay = c.relayPort <= 0 && c.relayWs && c.relayToken.length == 16
        val relay = when {
            c.relayPort > 0 -> InetSocketAddress(app.prefs.serverHost, c.relayPort)
            wsRelay -> {
                t.useWsRelay(app.prefs.serverHost, app.prefs.serverPort, app.prefs.secure, "/relay?t=${c.relayToken}&s=$side")
                t.wsRelayAddr
            }
            else -> null
        }
        val enc = if (c.video) chooseEncoding(pd.optJSONObject("caps") ?: JSONObject()) else null
        currentEnc = enc
        val cam = probe.camera
        val plan = MediaPlan(
            enc = enc,
            cameraId = cam?.id,
            sensorOrientation = cam?.sensorOrientation ?: 270,
            receiveVideo = c.video,
            audio = true,
            speaker = c.video && speaker,
            directCandidates = if (app.prefs.forceRelay) emptyList() else direct,
            relay = relay,
            relayToken = c.relayToken,
            relaySide = side,
            // Over TCP a queue builds up fast, so the relayed WebSocket stream stays modest.
            relayMaxBitrate = if (wsRelay) 2_500_000 else 8_000_000,
        )
        speaker = plan.speaker
        val s = CallSession(app, t, plan, st, object : CallSession.Events {
            override fun onRemoteVideoSize(width: Int, height: Int, screen: Boolean) = main.post {
                remoteVideoSize = width to height
                remoteIsScreen = screen
                onRemoteVideoSize?.invoke(width, height, screen)
            }.let { }
            override fun onShareStopped() { main.post { onShareEnded() } }
            override fun onPeerCamera(on: Boolean) { main.post { if (call === c) { peerCameraOn = on; changed() } } }
            override fun onPeerCamSize(width: Int, height: Int) { main.post { onPeerCamSize?.invoke(width, height) } }
            override fun onConnected(path: String) = main.post {
                if (call === c && c.state == State.CONNECTING) {
                    c.state = State.ACTIVE
                    c.connectedAt = SystemClock.elapsedRealtime()
                    c.path = path
                    CallService.update(app, c, share = false)
                    changed()
                }
            }.let { }
            override fun onFatal(message: String) = main.post { Log.e(TAG, message) }.let { }
            override fun onMediaTimeout() = main.post { if (call === c) hangup("connection_lost") }.let { }
        })
        session = s
        try {
            s.start(localSurface, remoteSurface)
            s.setMuted(muted)
            s.setCameraOn(cameraOn)
            s.setPeerCamSurface(peerCamSurface)
        } catch (e: Exception) {
            Log.e(TAG, "media start failed", e)
            hangup("failed")
        }
    }

    /** Best encoding this phone can produce that the peer can decode. */
    private fun chooseEncoding(peerCaps: JSONObject): EncodeConfig? {
        val p = probe
        val rec = p.recommended ?: return null
        val cam = p.camera
        var cfg = rec
        val peerHevc = peerCaps.optBoolean("hevcDec", false)
        if (cfg.mime == MediaFormat.MIMETYPE_VIDEO_HEVC && !peerHevc) {
            val avc = p.avcEnc ?: return null
            cfg = cfg.copy(codecName = avc.name, mime = avc.mime, bitrate = (cfg.bitrate * 1.25).toInt().coerceAtMost(avc.maxBitrate))
        }
        val peerDecFps = if (cfg.mime == MediaFormat.MIMETYPE_VIDEO_HEVC) peerCaps.optInt("hevcDec1080") else peerCaps.optInt("avcDec1080")
        if (cfg.width >= 1920 && peerDecFps in 1 until cfg.fps) { // peer can't decode 1080p at this rate
            val s = cam?.bestSize(1280, 720)
            if (s != null) cfg = cfg.copy(width = s.width, height = s.height, bitrate = (cfg.bitrate * 0.5).toInt())
        }
        return cfg
    }

    private fun finish(c: Call, reason: String, log: Boolean = true) {
        if (call !== c) return
        stopRing()
        val wasActive = c.state == State.ACTIVE
        val seconds = if (wasActive) ((SystemClock.elapsedRealtime() - c.connectedAt) / 1000).toInt() else 0
        c.endReason = reason
        c.state = State.ENDED
        session?.stop(); session = null
        transport?.close(); transport = null
        sharing = false
        CallService.stop(app)
        changed()
        // The caller writes the call into the chat history, like WhatsApp.
        if (log && c.outgoing) {
            val kind = if (c.video) "video" else "voice"
            val text = if (wasActive) "$kind|ok|$seconds" else "$kind|$reason|0"
            repo.openDm(c.peer) { conv -> if (conv != null) repo.sendMessage(conv, text, "call") }
        }
        main.postDelayed({
            if (call === c) { call = null; muted = false; speaker = true; remoteIsScreen = false; rearCamera = false; cameraOn = true; peerCameraOn = true; changed() }
        }, 1200)
    }

    private fun openCallScreen() {
        app.startActivity(Intent(app, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        if (!repo.foreground) app.notifier.incomingCall(call ?: return, repo.name(call!!.peer))
    }

    private fun startRing() {
        try {
            ringtone = RingtoneManager.getRingtone(app, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))?.also { it.play() }
        } catch (_: Exception) {}
    }

    private fun stopRing() {
        try { ringtone?.stop() } catch (_: Exception) {}
        ringtone = null
        app.notifier.cancelCall()
    }

    companion object {
        private const val TAG = "CallManager"
        private const val RING_TIMEOUT = 45_000L
    }
}
