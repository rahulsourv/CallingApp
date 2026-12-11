package com.callingapp.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.callingapp.App
import com.callingapp.R
import com.callingapp.call.CallManager
import com.callingapp.call.CallManager.State
import com.callingapp.net.NetInfo
import kotlin.math.abs

/** Call screen: full-bleed remote video, draggable self-view, auto-hiding controls, screen sharing. */
class CallActivity : Activity() {

    private val app = App.I
    private val calls get() = app.calls
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var root: FrameLayout
    private lateinit var waiting: LinearLayout
    private lateinit var waitingStatus: TextView
    private lateinit var topBar: FrameLayout
    private var statsBtn: FrameLayout? = null
    private lateinit var topStatus: TextView
    private lateinit var controls: LinearLayout
    private lateinit var statsView: TextView
    private lateinit var shareBanner: TextView
    private var remoteFrame: AspectFrame? = null
    private var localTile: FrameLayout? = null
    private var sharingOverlay: View? = null
    private var userFit: Boolean? = null // set when the user double-taps the video to switch fit/fill

    private var showStats = false
    private var controlsVisible = true
    private var builtFor: String? = null
    private var builtState: State? = null
    private var builtMuted = false
    private var builtSpeaker = false
    private var builtSharing = false
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    private val listener = CallManager.Listener { render() }
    private val ticker = object : Runnable {
        override fun run() { renderStatus(); ui.postDelayed(this, 500) }
    }
    private val autoHide = Runnable { setControlsVisible(false) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        if (calls.call == null) { finish(); return }
        build()
    }

    // ------------------------------------------------------------------ layout

    private fun build() {
        val c = calls.call ?: return
        builtFor = c.id
        val name = app.repo.name(c.peer)
        root = FrameLayout(this).apply { setBackgroundColor(CALL_BG) }
        remoteFrame = null; localTile = null; sharingOverlay = null

        if (c.video) buildVideoSurfaces() else calls.attachSurfaces(null, null)

        // Centered avatar + name + status: while ringing/connecting, and for voice calls.
        waiting = vbox().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(avatar(name, c.peer, 112))
            addView(label(name, 28f, Color.WHITE, bold = true, lines = 1).apply { setPadding(0, dp(20), 0, dp(4)) }, LinearLayout.LayoutParams(WRAP, WRAP))
        }
        waitingStatus = label("", 16f, 0xFFB8C2C8.toInt())
        waiting.addView(waitingStatus, LinearLayout.LayoutParams(WRAP, WRAP))
        root.addView(waiting, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER).apply { bottomMargin = dp(120) })

        // Top bar over video: name + timer/path.
        // Top bar over video: minimise · name + timer/path · stats.
        topBar = FrameLayout(this).apply {
            setPadding(dp(16), dp(10), dp(16), dp(40))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x99000000.toInt(), 0))
        }
        topBar.addView(roundButton(R.drawable.ic_back, CTRL, size = 44) { onBackPressedCompat() },
            FrameLayout.LayoutParams(dp(44), dp(44), Gravity.START or Gravity.TOP))
        val titles = vbox().apply { gravity = Gravity.CENTER_HORIZONTAL }
        titles.addView(label(name, 17f, Color.WHITE, bold = true, lines = 1).apply { setShadowLayer(6f, 0f, 1f, Color.BLACK) }, LinearLayout.LayoutParams(WRAP, WRAP))
        topStatus = label("", 13f, 0xFFD5DAE0.toInt()).apply { setShadowLayer(6f, 0f, 1f, Color.BLACK) }
        titles.addView(topStatus, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(2) })
        topBar.addView(titles, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = dp(2) })
        statsBtn = roundButton(R.drawable.ic_stats, CTRL, size = 44) { toggleStats() }
        topBar.addView(statsBtn, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.END or Gravity.TOP))
        root.addView(topBar, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))

        shareBanner = label("$name is sharing their screen", 13.5f, Color.WHITE).apply {
            background = rounded(0xCC15181C.toInt(), dp(16).toFloat())
            setPadding(dp(14), dp(7), dp(14), dp(7))
            visibility = View.GONE
        }
        root.addView(shareBanner, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(84) })

        statsView = label("", 10f, Color.WHITE).apply {
            typeface = Typeface.MONOSPACE
            background = rounded(0xB3000000.toInt(), dp(8).toFloat())
            setPadding(dp(10), dp(8), dp(10), dp(8))
            visibility = View.GONE
        }
        root.addView(statsView, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START).apply { setMargins(dp(12), dp(76), dp(12), 0) })

        controls = vbox().apply {
            gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(16), dp(40), dp(16), dp(28))
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0x8C000000.toInt(), 0))
        }
        root.addView(controls, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))

        root.setOnClickListener { onVideoTap() }
        applyInsets(root, light = false)
        setContentView(root)
        builtState = null
        render()
    }

    private fun buildVideoSurfaces() {
        // Remote: centre-cropped camera, or a fitted (never cropped) shared screen.
        val clip = FrameLayout(this).apply { clipChildren = true }
        val rf = AspectFrame(this).apply { fill = true }
        calls.remoteVideoSize?.let { (w, h) -> rf.aspect = w.toFloat() / h }
        val remote = SurfaceView(this)
        rf.addView(remote, FrameLayout.LayoutParams(MATCH, MATCH))
        clip.addView(rf, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
        root.addView(clip, FrameLayout.LayoutParams(MATCH, MATCH))
        remoteFrame = rf
        calls.onRemoteVideoSize = { w, h, _ -> rf.aspect = w.toFloat() / h; applyFit(); render() }
        applyFit()

        // Local self-view tile: draggable, snaps to the nearest side.
        val rec = calls.probe.recommended
        val lw = rec?.width ?: 1280
        val lh = rec?.height ?: 720
        val tile = FrameLayout(this).apply {
            background = rounded(0xFF22262C.toInt(), dp(18).toFloat())
            setPadding(dp(2), dp(2), dp(2), dp(2))
            elevation = dp(8).toFloat()
        }
        val lf = AspectFrame(this).apply { aspect = lh.toFloat() / lw; fill = true }
        val local = SurfaceView(this).apply { setZOrderMediaOverlay(true); holder.setFixedSize(lw, lh) }
        lf.addView(local, FrameLayout.LayoutParams(MATCH, MATCH))
        tile.addView(FrameLayout(this).apply { clipChildren = true; addView(lf, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER)) })
        val overlay = vbox().apply {
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF15181C.toInt())
            addView(icon(R.drawable.ic_screen_share, C.accentHi, 30))
            addView(label("You're sharing\nyour screen", 11.5f, Color.WHITE).apply { gravity = Gravity.CENTER; setPadding(dp(4), dp(6), dp(4), 0) })
            visibility = View.GONE
        }
        tile.addView(overlay, FrameLayout.LayoutParams(MATCH, MATCH))
        sharingOverlay = overlay
        root.addView(tile, FrameLayout.LayoutParams(dp(112), dp(196), Gravity.TOP or Gravity.END).apply { setMargins(dp(14), dp(96), dp(14), 0) })
        localTile = tile
        makeDraggable(tile)

        var ready = 0
        val cb = object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {
                if (++ready == 2) calls.attachSurfaces(local.holder.surface, remote.holder.surface)
            }
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) = Unit
            override fun surfaceDestroyed(h: SurfaceHolder) {
                if (ready-- == 2) calls.detachSurfaces()
            }
        }
        remote.holder.addCallback(cb); local.holder.addCallback(cb)
    }

    private fun applyFit() {
        val rf = remoteFrame ?: return
        rf.fill = !(userFit ?: calls.remoteIsScreen)
    }

    private var lastTap = 0L
    private fun onVideoTap() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTap < 300 && remoteFrame != null) { // double tap: fit <-> fill
            userFit = !(userFit ?: calls.remoteIsScreen)
            applyFit()
            lastTap = 0
            setControlsVisible(true)
            return
        }
        lastTap = now
        val c = calls.call ?: return
        if (c.video && c.state == State.ACTIVE) setControlsVisible(!controlsVisible)
    }

    private fun makeDraggable(v: View) {
        var dx = 0f; var dy = 0f; var downX = 0f; var downY = 0f
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dx = v.translationX - e.rawX; dy = v.translationY - e.rawY; downX = e.rawX; downY = e.rawY }
                MotionEvent.ACTION_MOVE -> { v.translationX = e.rawX + dx; v.translationY = e.rawY + dy }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (abs(e.rawX - downX) < dp(6) && abs(e.rawY - downY) < dp(6)) return@setOnTouchListener true
                    val innerW = root.width - root.paddingLeft - root.paddingRight
                    val leftX = -(innerW - v.width - dp(28)).toFloat()
                    val targetX = if (v.x + v.width / 2f < root.width / 2f) leftX else 0f
                    val maxY = (root.height - root.paddingTop - root.paddingBottom - v.height - dp(96) - dp(130)).toFloat()
                    v.animate().translationX(targetX).translationY(v.translationY.coerceIn(0f, maxOf(0f, maxY))).setDuration(180).start()
                }
            }
            true
        }
    }

    // ------------------------------------------------------------------ controls

    private fun roundButton(res: Int, bg: Int, tint: Int = Color.WHITE, size: Int = 56, onClick: () -> Unit) = FrameLayout(this).apply {
        if (bg == CTRL) glassBg(size / 2, dark = true, elevationDp = 6) else glassBg(size / 2, tint = bg, elevationDp = 6)
        addView(ImageView(this@CallActivity).apply {
            setImageResource(res)
            imageTintList = android.content.res.ColorStateList.valueOf(tint)
        }, FrameLayout.LayoutParams(dp(size * 26 / 56), dp(size * 26 / 56), Gravity.CENTER))
        setOnClickListener { onClick(); bumpAutoHide() }
    }

    private fun labeled(btn: View, text: String, size: Int) = vbox().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        addView(btn, LinearLayout.LayoutParams(dp(size), dp(size)))
        addView(label(text, 13f, 0xFFDDDDDD.toInt()).apply { setPadding(0, dp(8), 0, 0) }, LinearLayout.LayoutParams(WRAP, WRAP))
    }

    private fun buildControls() {
        controls.removeAllViews()
        val c = calls.call ?: return
        builtState = c.state; builtMuted = calls.muted; builtSpeaker = calls.speaker; builtSharing = calls.sharing
        when (c.state) {
            State.INCOMING -> {
                val row = hbox().apply { gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(24)) }
                row.addView(labeled(roundButton(R.drawable.ic_close, C.danger, size = 72) { calls.decline() }, "Decline", 72))
                row.addView(View(this), lp(dp(96), 1))
                row.addView(labeled(roundButton(if (c.video) R.drawable.ic_videocam else R.drawable.ic_call, C.ok, size = 72) { calls.accept() }, "Accept", 72))
                controls.addView(row)
            }
            State.ENDED -> Unit
            else -> {
                // Discord-style row of round buttons: grey glass when off, white when on, red to hang up.
                val bar = hbox().apply { gravity = Gravity.CENTER }
                fun add(v: View) = bar.addView(v, LinearLayout.LayoutParams(dp(58), dp(58)).apply { setMargins(dp(6), 0, dp(6), 0) })
                fun toggle(on: Boolean) = if (on) Color.WHITE else CTRL
                fun tint(on: Boolean) = if (on) 0xFF15181C.toInt() else Color.WHITE
                add(roundButton(if (calls.speaker) R.drawable.ic_volume_up else R.drawable.ic_volume_down,
                    toggle(calls.speaker), tint(calls.speaker)) { calls.toggleSpeaker() })
                if (c.video && c.state == State.ACTIVE) {
                    add(roundButton(R.drawable.ic_screen_share, if (calls.sharing) C.accent else CTRL) { toggleShare() })
                }
                add(roundButton(if (calls.muted) R.drawable.ic_mic_off else R.drawable.ic_mic,
                    toggle(calls.muted), tint(calls.muted)) { calls.toggleMute() })
                add(roundButton(R.drawable.ic_close, C.danger) { calls.hangup() })
                controls.addView(bar, LinearLayout.LayoutParams(WRAP, WRAP))
            }
        }
    }

    private fun toggleShare() {
        if (calls.sharing) { calls.stopScreenShare(); return }
        if (!calls.canShare) return
        val mpm = getSystemService(MediaProjectionManager::class.java)
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_SHARE)
        } catch (e: Exception) {
            Toast.makeText(this, "Screen sharing isn't available on this phone", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SHARE && resultCode == RESULT_OK && data != null) {
            calls.beginScreenShare(resultCode, data)
            Toast.makeText(this, "Sharing your screen. Switch to any app.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleStats() {
        showStats = !showStats
        statsView.visibility = if (showStats && controlsVisible) View.VISIBLE else View.GONE
        statsBtn?.let { b ->
            if (showStats) b.glassBg(22, tint = Color.WHITE, elevationDp = 6) else b.glassBg(22, dark = true, elevationDp = 6)
            (b.getChildAt(0) as ImageView).imageTintList = android.content.res.ColorStateList.valueOf(if (showStats) 0xFF15181C.toInt() else Color.WHITE)
        }
        renderStatus()
        bumpAutoHide()
    }

    private fun setControlsVisible(v: Boolean) {
        controlsVisible = v
        for (view in listOf<View>(controls, topBar)) {
            if (v) {
                if (view === controls || view.visibility != View.GONE) view.visibility = View.VISIBLE
                view.animate().alpha(1f).setDuration(180).start()
            } else {
                view.animate().alpha(0f).setDuration(180).withEndAction {
                    if (!controlsVisible && view.visibility == View.VISIBLE) view.visibility = View.INVISIBLE
                }.start()
            }
        }
        statsView.visibility = if (showStats && v) View.VISIBLE else View.GONE
        bumpAutoHide()
    }

    private fun bumpAutoHide() {
        ui.removeCallbacks(autoHide)
        val c = calls.call ?: return
        if (c.video && c.state == State.ACTIVE && calls.remoteVideoSize != null && controlsVisible && !showStats) ui.postDelayed(autoHide, 5000)
    }

    // ------------------------------------------------------------------ state

    private fun render() {
        val c = calls.call
        if (c == null) { finish(); return }
        if (c.id != builtFor) { build(); return }
        if (c.state != builtState || calls.muted != builtMuted || calls.speaker != builtSpeaker || calls.sharing != builtSharing) {
            buildControls()
        }
        if (c.state == State.ACTIVE && wifiLock == null) wifiLock = NetInfo.acquireWifiLock(this)

        val haveRemoteVideo = c.video && c.state == State.ACTIVE && calls.remoteVideoSize != null
        if (!haveRemoteVideo && !controlsVisible) setControlsVisible(true)
        waiting.visibility = if (haveRemoteVideo) View.GONE else View.VISIBLE
        topBar.visibility = when {
            !haveRemoteVideo -> View.GONE
            controlsVisible -> View.VISIBLE
            else -> View.INVISIBLE
        }
        root.setBackgroundColor(if (haveRemoteVideo) Color.BLACK else CALL_BG)
        localTile?.visibility = if (c.state == State.ACTIVE || c.state == State.CONNECTING) View.VISIBLE else View.INVISIBLE
        sharingOverlay?.visibility = if (calls.sharing) View.VISIBLE else View.GONE
        shareBanner.visibility = if (haveRemoteVideo && calls.remoteIsScreen) View.VISIBLE else View.GONE
        renderStatus()
        bumpAutoHide()
    }

    private fun statusText(c: CallManager.Call): String = when (c.state) {
        State.OUTGOING -> "Calling…"
        State.RINGING -> "Ringing…"
        State.INCOMING -> if (c.video) "Incoming video call" else "Incoming voice call"
        State.CONNECTING -> "Connecting…"
        State.ACTIVE -> {
            val sec = ((SystemClock.elapsedRealtime() - c.connectedAt) / 1000).toInt()
            val path = calls.session?.path ?: c.path
            "${Fmt.duration(sec)}  ·  ${if (path.startsWith("direct")) "direct Wi-Fi" else if (path == "relay") "via server" else path}"
        }
        State.ENDED -> when (c.endReason) {
            "declined" -> "Declined"
            "busy" -> "Busy"
            "unavailable" -> "Unavailable (offline)"
            "no_answer" -> "No answer"
            "missed" -> "Missed call"
            "connection_lost" -> "Connection lost"
            else -> "Call ended"
        }
        State.IDLE -> ""
    }

    private fun renderStatus() {
        val c = calls.call ?: return
        val t = statusText(c)
        waitingStatus.text = t
        topStatus.text = t
        if (showStats) {
            val s = calls.session
            val st = calls.stats
            statsView.text = if (s != null && st != null) st.report(s.txDesc, NetInfo.wifi(this)) else "no media yet"
        }
    }

    override fun onResume() {
        super.onResume()
        calls.addListener(listener)
        ui.post(ticker)
        render()
    }

    override fun onPause() {
        super.onPause()
        calls.removeListener(listener)
        ui.removeCallbacks(ticker)
        ui.removeCallbacks(autoHide)
    }

    override fun onDestroy() {
        super.onDestroy()
        try { wifiLock?.release() } catch (_: Exception) {}
        calls.onRemoteVideoSize = null
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // While ringing, Back does nothing; during a call it leaves this screen and the call keeps going
        // (the "Ongoing call" notification brings it back).
        val c = calls.call
        if (c == null || c.state == State.ACTIVE) {
            @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    @Suppress("DEPRECATION")
    private fun onBackPressedCompat() = onBackPressed()

    companion object {
        private const val REQ_SHARE = 42
        private const val CTRL = 0x73343A42 // translucent graphite for control buttons over video
        private const val CALL_BG = 0xFF0E1114.toInt() // call screen stays dark in the light theme
    }
}
