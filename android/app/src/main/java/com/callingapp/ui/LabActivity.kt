package com.callingapp.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.MediaFormat
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.callingapp.call.CallSession
import com.callingapp.call.MediaPlan
import com.callingapp.net.Transport
import java.net.InetSocketAddress
import com.callingapp.media.EncodeConfig
import com.callingapp.net.NetInfo
import com.callingapp.net.Stats
import com.callingapp.probe.DeviceProbe
import com.callingapp.probe.ProbeReport

/**
 * Quality lab: probe the phone, then run a loopback or a two-phone call with live stats.
 */
class LabActivity : Activity() {

    private lateinit var probe: ProbeReport
    private val ui = Handler(Looper.getMainLooper())
    private var session: CallSession? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var statsTask: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        probe = DeviceProbe.run(this)
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        }
        showSetup()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        probe = DeviceProbe.run(this)
        showSetup()
    }

    override fun onPause() {
        super.onPause()
        if (session != null) { stopSession(); showSetup() }
    }

    // ------------------------------------------------------------------ setup screen

    private fun showSetup() {
        val prefs = getSharedPreferences("lab", Context.MODE_PRIVATE)
        val rec = probe.recommended
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(32))
        }
        col.addView(text("Quality lab", 20f, bold = true))
        col.addView(text(probe.text(), 11f, mono = true).apply { setPadding(0, dp(8), 0, dp(8)) })
        col.addView(text("My IP: " + NetInfo.localIpv4().joinToString(", ").ifEmpty { "none" } + "\n" + NetInfo.wifi(this), 12f, mono = true))

        val peer = edit("Peer phone IP (for a two-phone call)", prefs.getString("peer", "") ?: "", InputType.TYPE_CLASS_PHONE)
        val port = edit("Port", prefs.getString("port", "50000") ?: "50000", InputType.TYPE_CLASS_NUMBER)
        val codec = spinner(listOf("HEVC (H.265)", "H.264"), if (rec?.mime == MediaFormat.MIMETYPE_VIDEO_AVC || probe.hevcEnc == null) 1 else 0)
        val resList = listOf("1920x1080", "1280x720", "960x540")
        val res = spinner(resList, resList.indexOf("${rec?.width ?: 1280}x${rec?.height ?: 720}").coerceAtLeast(0))
        val camMax = probe.camera?.fpsRanges?.maxOfOrNull { it.upper } ?: 30
        val fpsList = listOf("60", "30", "24").filter { it.toInt() <= camMax }.ifEmpty { listOf("30") }
        val fps = spinner(fpsList, fpsList.indexOf((rec?.fps ?: 30).toString()).coerceAtLeast(0))
        val mbps = edit("Bitrate Mbps", ((rec?.bitrate ?: 8_000_000) / 1_000_000).toString(), InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val mode = spinner(listOf("VBR", "CBR"), 0)
        val loss = edit("Simulated packet loss %", "0", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)

        col.addView(label("Peer IP")); col.addView(peer)
        col.addView(label("Port")); col.addView(port)
        col.addView(label("Codec")); col.addView(codec)
        col.addView(label("Resolution")); col.addView(res)
        col.addView(label("FPS")); col.addView(fps)
        col.addView(label("Bitrate (Mbps)")); col.addView(mbps)
        col.addView(label("Rate control")); col.addView(mode)
        col.addView(label("Simulated loss % (tests NACK recovery)")); col.addView(loss)

        fun start(loopback: Boolean) {
            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.CAMERA), 1); return
            }
            val cam = probe.camera ?: return toast("No camera found")
            val hevc = codec.selectedItemPosition == 0
            val enc = (if (hevc) probe.hevcEnc else probe.avcEnc) ?: return toast("No encoder for that codec")
            val (w, h) = resList[res.selectedItemPosition].split("x").map { it.toInt() }
            val size = cam.bestSize(w, h)
            val bitrate = ((mbps.text.toString().toDoubleOrNull() ?: 8.0) * 1_000_000).toInt().coerceIn(500_000, enc.maxBitrate)
            val peerIp = if (loopback) "127.0.0.1" else peer.text.toString().trim()
            if (peerIp.isEmpty()) return toast("Enter the other phone's IP")
            val portNum = port.text.toString().toIntOrNull() ?: 50000
            prefs.edit().putString("peer", peer.text.toString().trim()).putString("port", portNum.toString()).apply()
            val cfg = EncodeConfig(enc.name, enc.mime, size.width, size.height, fpsList[fps.selectedItemPosition].toInt(), bitrate, cbr = mode.selectedItemPosition == 1)
            val p = LabParams(peerIp, portNum, cfg, MediaPlan(
                enc = cfg, cameraId = cam.id, sensorOrientation = cam.sensorOrientation,
                receiveVideo = true, audio = false, speaker = false,
                fixedPeer = InetSocketAddress(peerIp, portNum),
                simulatedLoss = ((loss.text.toString().toDoubleOrNull() ?: 0.0) / 100.0).coerceIn(0.0, 0.5),
            ))
            showCall(p, loopback)
        }

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(16), 0, 0) }
        row.addView(button("Loopback test") { start(true) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(button("Call peer") { start(false) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(row)

        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            setBackgroundColor(0xFF0E1116.toInt())
            addView(col)
        })

        // Test hook: adb shell am start -n com.callingapp/.ui.MainActivity --ez autoLoopback true --es loss 5 --es mbps 16
        if (intent.getBooleanExtra("autoLoopback", false)) {
            intent.getStringExtra("loss")?.let { loss.setText(it) }
            intent.getStringExtra("mbps")?.let { mbps.setText(it) }
            intent.removeExtra("autoLoopback")
            ui.post { start(true) }
        }
    }

    // ------------------------------------------------------------------ call screen

    private fun showCall(p: LabParams, loopback: Boolean) {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); fitsSystemWindows = true }

        val remoteFrame = AspectFrame(this)
        val remoteView = SurfaceView(this)
        remoteFrame.addView(remoteView, FrameLayout.LayoutParams(-1, -1))
        root.addView(remoteFrame, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))

        val localFrame = AspectFrame(this).apply { aspect = p.enc.height.toFloat() / p.enc.width }
        val localView = SurfaceView(this).apply {
            setZOrderMediaOverlay(true)
            holder.setFixedSize(p.enc.width, p.enc.height)
        }
        localFrame.addView(localView, FrameLayout.LayoutParams(-1, -1))
        root.addView(localFrame, FrameLayout.LayoutParams(dp(110), dp(196), Gravity.TOP or Gravity.END).apply {
            setMargins(0, dp(8), dp(8), 0)
        })

        val statsView = text("starting…", 10.5f, mono = true).apply {
            setBackgroundColor(0x99000000.toInt())
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        root.addView(statsView, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(6), dp(6), dp(124), 0) })

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(8), 0, dp(8), dp(12)) }
        bar.addView(button("Keyframe") { session?.forceKeyFrame() }, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(button("Stop") { stopSession(); showSetup() }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        setContentView(root)

        var ready = 0
        val cb = object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                ready++
                if (ready == 2 && session == null) startSession(p, loopback, localView, remoteView, remoteFrame, statsView)
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (session != null) stopSession()
            }
        }
        remoteView.holder.addCallback(cb)
        localView.holder.addCallback(cb)
    }

    private fun startSession(
        p: LabParams, loopback: Boolean, localView: SurfaceView, remoteView: SurfaceView,
        remoteFrame: AspectFrame, statsView: TextView,
    ) {
        val stats = Stats()
        val s = CallSession(this, Transport(p.port, stats), p.plan, stats, object : CallSession.Events {
            override fun onRemoteVideoSize(width: Int, height: Int, screen: Boolean) {
                ui.post { remoteFrame.aspect = width.toFloat() / height }
            }
            override fun onConnected(path: String) = Unit
            override fun onMediaTimeout() = Unit
            override fun onFatal(message: String) {
                ui.post { toast(message) }
            }
        })
        try {
            s.start(localView.holder.surface, remoteView.holder.surface)
        } catch (e: Exception) {
            toast("Start failed: ${e.message}")
            try { s.stop() } catch (_: Exception) {}
            return
        }
        session = s
        wifiLock = NetInfo.acquireWifiLock(this)
        val mode = if (loopback) "LOOPBACK (this phone → itself)" else "CALL → ${p.peerIp}:${p.port}"
        val task = object : Runnable {
            override fun run() {
                val cur = session ?: return
                statsView.text = cur.stats.report(cur.txDesc, "$mode\n${NetInfo.wifi(this@LabActivity)}\n${thermal()}")
                ui.postDelayed(this, 500)
            }
        }
        statsTask = task
        ui.postDelayed(task, 500)
    }

    private fun stopSession() {
        statsTask?.let { ui.removeCallbacks(it) }
        statsTask = null
        session?.stop()
        session = null
        try { wifiLock?.release() } catch (_: Exception) {}
        wifiLock = null
    }

    private fun thermal(): String {
        if (Build.VERSION.SDK_INT < 29) return ""
        val pm = getSystemService(PowerManager::class.java)
        val status = when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> "cool"
            PowerManager.THERMAL_STATUS_LIGHT -> "light"
            PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
            PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
            else -> "CRITICAL"
        }
        val headroom = if (Build.VERSION.SDK_INT >= 30) " headroom %.2f".format(pm.getThermalHeadroom(10)) else ""
        return "THERMAL $status$headroom"
    }

    // ------------------------------------------------------------------ tiny view helpers

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun text(s: String, sp: Float, bold: Boolean = false, mono: Boolean = false) = TextView(this).apply {
        text = s
        setTextColor(0xFFE6EDF3.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        typeface = when {
            mono -> Typeface.MONOSPACE
            bold -> Typeface.DEFAULT_BOLD
            else -> Typeface.DEFAULT
        }
    }

    private fun label(s: String) = text(s, 12f).apply { setPadding(0, dp(10), 0, 0); alpha = 0.7f }

    private fun edit(hint: String, value: String, type: Int) = EditText(this).apply {
        this.hint = hint
        setText(value)
        inputType = type
        setTextColor(Color.WHITE)
        setHintTextColor(0xFF7D8590.toInt())
    }

    private fun spinner(items: List<String>, selected: Int) = Spinner(this).apply {
        adapter = ArrayAdapter(this@LabActivity, android.R.layout.simple_spinner_dropdown_item, items)
        setSelection(selected.coerceIn(0, items.size - 1))
    }

    private fun button(s: String, onClick: () -> Unit) = Button(this).apply {
        text = s
        setOnClickListener { onClick() }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}


data class LabParams(val peerIp: String, val port: Int, val enc: EncodeConfig, val plan: MediaPlan)
