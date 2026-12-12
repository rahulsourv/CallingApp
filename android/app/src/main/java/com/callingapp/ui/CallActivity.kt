package com.callingapp.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ActivityInfo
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
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.VelocityTracker
import android.view.View
import android.view.ViewGroup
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
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Call screen. Remote video fills the screen; my camera sits in a small tile that can be
 *  - tapped to swap (me big, them small), and pinched to zoom when the back camera is on,
 *  - dragged to either side, or flung past the edge to hide it (a tab at the edge brings it back).
 * While the peer shares their screen the layout turns Discord-like: the stream on top, fitted,
 * and a strip below with their LIVE card and my camera, so nothing covers the shared screen.
 */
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
    private lateinit var rings: RingsView
    private lateinit var wave: WaveView
    private lateinit var waitTop: TextView
    private var sharePanel: View? = null     // "You're sharing your screen!" over everything
    private var builtVideoLayout = false     // controls built as the video sheet (vs the voice row)
    private var nightBg: Boolean? = null      // wave wallpaper (true) or black behind video (false)

    // video
    private var bigClip: FrameLayout? = null
    private var bigFrame: AspectFrame? = null
    private var bigView: SurfaceView? = null
    private var smallFrame: AspectFrame? = null
    private var smallView: SurfaceView? = null
    private var tile: FrameLayout? = null
    private var handle: FrameLayout? = null
    private var strip: LinearLayout? = null
    private var sharingChip: TextView? = null
    private var zoomChip: TextView? = null
    private var peerCover: View? = null      // peer turned their camera off
    private var tileCover: View? = null      // I turned my camera off
    private var peerCamBox: FrameLayout? = null
    private var peerCamFrame: AspectFrame? = null
    private var peerCamView: SurfaceView? = null
    private var fullScreen = false           // shared screen fills the phone (double-tap)
    private var surfacesReady = 0
    private var selfAspect = 9f / 16f
    private var remoteAspect = 9f / 16f
    private var userFit: Boolean? = null // set when the user double-taps the video to switch fit/fill

    private var swapped = false      // my camera on the big view
    private var hiddenSide = 0       // tile pushed off the left (-1) or right (1) edge
    private var shareLayout = false  // peer is sharing their screen: Discord-style layout
    private var tileX = -1f          // where the tile rests (translation inside the padded root)
    private var tileY = -1f
    private var dragging = false

    private var showStats = false
    private var firstBar = true
    private var controlsVisible = true
    private var builtFor: String? = null
    private var builtState: State? = null
    private var builtMuted = false
    private var builtSpeaker = false
    private var builtSharing = false
    private var builtCamera = true
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private var pip = false                  // shown as the small floating window (picture-in-picture)
    private var pipKey = ""                  // last params sent, so they are only pushed when something changes
    private val pipActions = object : android.content.BroadcastReceiver() {
        override fun onReceive(ctx: Context, i: Intent) {
            when (i.getStringExtra("a")) {
                "mute" -> calls.toggleMute()
                "end" -> calls.hangup()
            }
        }
    }

    private val listener = CallManager.Listener { render() }
    private val ticker = object : Runnable {
        override fun run() { renderStatus(); ui.postDelayed(this, 500) }
    }
    private val autoHide = Runnable { setControlsVisible(false) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        // let video use the whole screen, including the strip around the front camera (no black bar on top)
        if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (calls.call == null) { finish(); return }
        build()
        answerFromIntent(intent)
        val f = android.content.IntentFilter(PIP_ACTION)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(pipActions, f, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(pipActions, f)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        answerFromIntent(intent)
    }

    /** "Answer" was pressed on the incoming-call notification. */
    private fun answerFromIntent(i: Intent?) {
        val id = i?.getStringExtra(EXTRA_ANSWER) ?: return
        i.removeExtra(EXTRA_ANSWER)
        val c = calls.call ?: return
        if (c.id == id && c.state == State.INCOMING) calls.accept()
    }

    // ------------------------------------------------------------------ floating window (picture-in-picture)

    /** A video call that is live can shrink into the small floating window, like WhatsApp. */
    private fun pipAllowed(): Boolean {
        val c = calls.call ?: return false
        return c.video && c.state == State.ACTIVE && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    }

    private fun pipAction(key: String, icon: Int, title: String, req: Int): android.app.RemoteAction {
        val pi = android.app.PendingIntent.getBroadcast(this, req, Intent(PIP_ACTION).setPackage(packageName).putExtra("a", key),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        return android.app.RemoteAction(android.graphics.drawable.Icon.createWithResource(this, icon), title, title, pi)
    }

    private fun pipParams(): android.app.PictureInPictureParams {
        // window shape follows the other person's video (portrait phone video → tall window), within Android's limits
        val a = remoteAspect.coerceIn(0.42f, 2.38f)
        val b = android.app.PictureInPictureParams.Builder()
            .setAspectRatio(android.util.Rational((a * 1000).toInt(), 1000))
            .setActions(listOf(
                pipAction("mute", if (calls.muted) R.drawable.ic_mic_off else R.drawable.ic_mic, if (calls.muted) "Unmute" else "Mute", 1),
                pipAction("end", R.drawable.ic_call_end, "Hang up", 2)))
        bigClip?.let { v ->
            val r = android.graphics.Rect(); if (v.getGlobalVisibleRect(r)) b.setSourceRectHint(r)
        }
        if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(pipAllowed()).setSeamlessResizeEnabled(true)
        return b.build()
    }

    /** Keep the system up to date: Android 12+ then shrinks the call on its own when you swipe home. */
    private fun updatePip() {
        val key = "${pipAllowed()}|$remoteAspect|${calls.muted}"
        if (key == pipKey) return
        pipKey = key
        try { setPictureInPictureParams(pipParams()) } catch (_: Exception) {}
    }

    private fun enterPip(): Boolean {
        if (!pipAllowed() || pip) return false
        return try { enterPictureInPictureMode(pipParams()) } catch (_: Exception) { false }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Home pressed during a video call (Android 8–11; newer versions do it through setAutoEnterEnabled)
        if (Build.VERSION.SDK_INT < 31) enterPip()
    }

    override fun onPictureInPictureModeChanged(inPip: Boolean, cfg: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(inPip, cfg)
        pip = inPip
        if (inPip) {
            ui.removeCallbacks(autoHide)
            if (fullScreen) setFullScreen(false)
        } else {
            setControlsVisible(true)
        }
        if (bigClip != null) layoutShare()
        render()
    }

    /** In the small window only the other person's video shows: buttons, my tile and labels go away. */
    private fun applyPip() {
        if (!pip) return
        for (v in listOf<View?>(controls, topBar, statsView, tile, strip, sharingChip, zoomChip, handle, waitTop)) v?.visibility = View.GONE
    }

    // ------------------------------------------------------------------ layout

    private fun build() {
        val c = calls.call ?: return
        builtFor = c.id
        val name = app.repo.name(c.peer)
        root = FrameLayout(this).apply { setBackgroundColor(CALL_BG) }
        nightBg = null
        bigClip = null; bigFrame = null; bigView = null; smallFrame = null; smallView = null
        tile = null; handle = null; strip = null; sharingChip = null; zoomChip = null
        peerCover = null; tileCover = null; peerCamBox = null; peerCamFrame = null; peerCamView = null; fullScreen = false
        swapped = false; hiddenSide = 0; shareLayout = false; tileX = -1f; tileY = -1f; surfacesReady = 0

        if (c.video) buildVideo(name, c.peer) else calls.attachSurfaces(null, null)

        // Voice / ringing screen: chevron and connection line at the top, big name and timer,
        // the cream avatar inside breathing rings, and a gold waveform.
        waiting = vbox().apply { gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, dp(6), 0, 0) }
        val waitHead = FrameLayout(this)
        waitHead.addView(backChevron(Color.WHITE) { onBackPressedCompat() }, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.START or Gravity.CENTER_VERTICAL).apply { leftMargin = dp(10) })
        waitTop = label("", 15.5f, 0xFFC4CCDA.toInt(), weight = 500, lines = 1)
        waitHead.addView(waitTop, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
        waiting.addView(waitHead, LinearLayout.LayoutParams(MATCH, dp(52)))
        waiting.addView(label(name, 34f, Color.WHITE, lines = 1).apply { typeface = sfDisplay(); gravity = Gravity.CENTER; setPadding(dp(24), dp(22), dp(24), 0) },
            LinearLayout.LayoutParams(MATCH, WRAP))
        waitingStatus = label("", 26f, 0xFFB9C1CF.toInt()).apply { fontFeatureSettings = "tnum"; gravity = Gravity.CENTER }
        waiting.addView(waitingStatus, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        waiting.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        rings = RingsView(this)
        val face = avatar(name, c.peer, 168).apply {
            setTextColor(C.onCream); textSize = 56f
            background = android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFFFBF5E4.toInt(), 0xFFDCCFA9.toInt())).apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setStroke(dp(6), 0x40FFFFFF) }
        }
        rings.setCenter(face, 168)
        waiting.addView(rings, LinearLayout.LayoutParams(dp(300), dp(300)))
        wave = WaveView(this)
        waiting.addView(wave, LinearLayout.LayoutParams(dp(120), dp(40)).apply { topMargin = dp(18) })
        waiting.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        waiting.addView(View(this), LinearLayout.LayoutParams(1, dp(CONTROLS_H + 40)))
        root.addView(waiting, FrameLayout.LayoutParams(MATCH, MATCH))
        waiting.post { waiting.staggerChildren(each = 80, y = 24f) }

        // Top bar over video: minimise · name + timer/path · stats.
        topBar = FrameLayout(this).apply {
            setPadding(dp(12), dp(8), dp(16), dp(48))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xA6000000.toInt(), 0x40000000, 0))
        }
        topBar.addView(backChevron(Color.WHITE) { onBackPressedCompat() },
            FrameLayout.LayoutParams(dp(44), dp(44), Gravity.START or Gravity.TOP))
        val titles = vbox().apply { gravity = Gravity.CENTER_HORIZONTAL }
        titles.addView(label(name, 20f, Color.WHITE, weight = 600, lines = 1).apply { setShadowLayer(8f, 0f, 1f, 0x80000000.toInt()) }, LinearLayout.LayoutParams(WRAP, WRAP))
        topStatus = label("", 14f, Color.WHITE, weight = 500).apply { fontFeatureSettings = "tnum"; setShadowLayer(8f, 0f, 1f, 0x80000000.toInt()) }
        titles.addView(topStatus, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(2) })
        topBar.addView(titles, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = dp(2) })
        statsBtn = roundButton(R.drawable.ic_stats, CTRL, size = 44) { toggleStats() }
        topBar.addView(statsBtn, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.END or Gravity.TOP))
        root.addView(topBar, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))

        statsView = label("", 10f, Color.WHITE).apply {
            typeface = Typeface.MONOSPACE
            background = rounded(0xB3000000.toInt(), dp(8).toFloat())
            setPadding(dp(10), dp(8), dp(10), dp(8))
            visibility = View.GONE
        }
        root.addView(statsView, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START).apply { setMargins(dp(12), dp(76), dp(12), 0) })

        controls = vbox().apply {
            clipChildren = false; clipToPadding = false
            gravity = Gravity.CENTER_HORIZONTAL
        }
        if (c.video) buildSharePanel()
        root.addView(controls, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
        controls.addOnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob -> if (b - t != ob - ot) controls.post { fitToControls() } }

        if (c.video) buildVideoOverlays()

        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                if (!canZoom()) return false
                calls.setZoom(calls.zoom * d.scaleFactor)
                renderZoom()
                return true
            }
        })
        root.setOnTouchListener { _, e ->
            scale.onTouchEvent(e)
            scale.isInProgress || e.pointerCount > 1 // pinch: no tap
        }
        root.setOnClickListener { onVideoTap() }
        var lastInner = 0L
        var lastPad = ""
        root.clipToPadding = false
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            // first layout, rotation, or system bars shown/hidden (they change the padding)
            val pad = "${root.paddingLeft},${root.paddingTop},${root.paddingRight},${root.paddingBottom}"
            if (pad != lastPad) { lastPad = pad; root.post { bleedAll() } }
            val inner = innerW().toLong() shl 32 or innerH().toLong()
            if (inner != lastInner) { lastInner = inner; placeTile(false) }
        }
        applyInsets(root, light = false)
        setContentView(root)
        builtState = null
        render()
    }

    private fun buildVideo(name: String, peer: Long) {
        // Both views can show either stream; tapping the tile swaps which one feeds which.
        // Both get the camera's size so the camera may use either of them.
        val rec = calls.probe.recommended
        val lw = rec?.width ?: 1280
        val lh = rec?.height ?: 720
        selfAspect = lh.toFloat() / lw
        calls.remoteVideoSize?.let { (w, h) -> remoteAspect = w.toFloat() / h }

        val clip = FrameLayout(this).apply { clipChildren = true }
        val bf = AspectFrame(this).apply { fill = true }
        val big = SurfaceView(this).apply { holder.setFixedSize(lw, lh) }
        bf.addView(big, FrameLayout.LayoutParams(MATCH, MATCH))
        clip.addView(bf, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
        root.addView(clip, FrameLayout.LayoutParams(MATCH, MATCH))
        bigClip = clip; bigFrame = bf; bigView = big

        val cover = vbox().apply {
            gravity = Gravity.CENTER
            wallpaper(dark = true)
            visibility = View.GONE
            addView(avatar(name, peer, 120))
            addView(label("Camera off", 16f, 0xFFB9C1CF.toInt()).apply { setPadding(0, dp(16), 0, 0) }, LinearLayout.LayoutParams(WRAP, WRAP))
        }
        root.addView(cover, FrameLayout.LayoutParams(MATCH, MATCH))
        peerCover = cover

        // my camera: just the picture with rounded corners, no frame around it
        val roundCorners = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, v.width, v.height, dp(16).toFloat())
        }
        val t = FrameLayout(this).apply { outlineProvider = roundCorners; clipToOutline = true }
        val sf = AspectFrame(this).apply { fill = true }
        val small = SurfaceView(this).apply { setZOrderMediaOverlay(true); holder.setFixedSize(lw, lh); outlineProvider = roundCorners; clipToOutline = true }
        sf.addView(small, FrameLayout.LayoutParams(MATCH, MATCH))
        t.addView(FrameLayout(this).apply { clipChildren = true; addView(sf, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER)) })
        val tc = FrameLayout(this).apply {
            background = rounded(0xFF1B2745.toInt(), dp(16).toFloat())
            visibility = View.GONE
            addView(ImageView(this@CallActivity).apply {
                setImageResource(R.drawable.ic_videocam_off)
                imageTintList = android.content.res.ColorStateList.valueOf(0xFFB9C1CF.toInt())
            }, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
        }
        t.addView(tc, FrameLayout.LayoutParams(MATCH, MATCH))
        tileCover = tc
        root.addView(t, FrameLayout.LayoutParams(dp(TILE_W), dp(TILE_H), Gravity.TOP or Gravity.START))
        tile = t; smallFrame = sf; smallView = small
        firstBar = true
        tileTouch(t)

        calls.onRemoteVideoSize = { w, h, _ -> remoteAspect = w.toFloat() / h; applyAspects(); render() }
        applyAspects()

        val cb = object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) { if (++surfacesReady == 2) attach() }
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) = Unit
            override fun surfaceDestroyed(h: SurfaceHolder) { if (surfacesReady-- == 2) calls.detachSurfaces() }
        }
        big.holder.addCallback(cb); small.holder.addCallback(cb)

        // Discord-style strip under a shared screen: their LIVE card (my camera tile docks beside it).
        val s = hbox().apply { setPadding(dp(14), 0, dp(14), 0); visibility = View.GONE }
        val card = hbox().apply {
            background = rounded(0x40101828, dp(18).toFloat())
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val box = FrameLayout(this).apply {
            background = rounded(0xFF1B2745.toInt(), dp(12).toFloat())
            clipToOutline = true
        }
        box.addView(avatar(name, peer, 44), FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))
        val pcf = AspectFrame(this).apply { fill = true }
        val pcv = SurfaceView(this).apply { setZOrderMediaOverlay(true) }
        pcf.addView(pcv, FrameLayout.LayoutParams(MATCH, MATCH))
        box.addView(FrameLayout(this).apply { clipChildren = true; addView(pcf, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER)) },
            FrameLayout.LayoutParams(MATCH, MATCH))
        pcv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) = calls.attachPeerCam(h.surface)
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) = Unit
            override fun surfaceDestroyed(h: SurfaceHolder) = calls.attachPeerCam(null)
        })
        card.addView(box, LinearLayout.LayoutParams(dp(58), dp(STRIP_TILE_H - 24)))
        peerCamBox = box; peerCamFrame = pcf; peerCamView = pcv
        calls.onPeerCamSize = { w, h -> pcf.aspect = w.toFloat() / h }
        val info = vbox().apply { setPadding(dp(12), 0, dp(6), 0) }
        info.addView(label(name, 16f, Color.WHITE, bold = true, lines = 1))
        val live = hbox().apply { setPadding(0, dp(6), 0, 0) }
        live.addView(label("LIVE", 11f, Color.WHITE, bold = true).apply {
            background = rounded(C.danger, dp(4).toFloat()); setPadding(dp(6), dp(1), dp(6), dp(1))
        })
        live.addView(label("  sharing their screen", 12.5f, 0xFFB8B8B8.toInt(), lines = 1))
        info.addView(live)
        card.addView(info, lp(0, WRAP, 1f))
        s.addView(card, LinearLayout.LayoutParams(0, dp(STRIP_TILE_H), 1f))
        s.addView(View(this), LinearLayout.LayoutParams(dp(STRIP_TILE_W + 10), 1))
        root.addView(s, FrameLayout.LayoutParams(MATCH, dp(STRIP_H), Gravity.BOTTOM).apply { bottomMargin = dp(CONTROLS_H) })
        strip = s
    }

    /** Views that must sit above the controls: the edge tab, the zoom chip, the "you're sharing" chip. */
    private fun buildVideoOverlays() {
        val h = FrameLayout(this).apply {
            visibility = View.GONE
            setOnClickListener { showTile() }
        }
        h.addView(ImageView(this).apply { setImageResource(R.drawable.ic_back); imageTintList = android.content.res.ColorStateList.valueOf(C.accent) },
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        root.addView(h, FrameLayout.LayoutParams(dp(30), dp(76), Gravity.TOP or Gravity.START))
        handle = h

        zoomChip = label("1×", 14f, Color.WHITE, bold = true).apply {
            gravity = Gravity.CENTER
            glassBg(20, dark = true, elevationDp = 6)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            visibility = View.GONE
            setOnClickListener {
                // like the phone camera app: tap to jump between 1x and 2x
                calls.setZoom(if (calls.zoom < 1.5f) minOf(2f, calls.maxZoom) else 1f)
                renderZoom(); bumpAutoHide()
            }
        }
        root.addView(zoomChip, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(CONTROLS_H + 10) })
    }

    /** While I share my screen: a calm night page instead of the video, with a Stop sharing button. */
    private fun buildSharePanel() {
        val p = vbox().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            wallpaper(dark = true)
            visibility = View.GONE
            isClickable = true
        }
        val head = FrameLayout(this)
        head.addView(backChevron(Color.WHITE) { onBackPressedCompat() }, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.START or Gravity.CENTER_VERTICAL).apply { leftMargin = dp(10) })
        val who = hbox().apply { gravity = Gravity.CENTER_VERTICAL }
        who.addView(icon(R.drawable.ic_screen_share, Color.WHITE, 22))
        who.addView(label(app.repo.name(calls.call?.peer ?: 0), 20f, Color.WHITE, weight = 600, lines = 1).apply { setPadding(dp(10), 0, 0, 0) })
        head.addView(who, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
        p.addView(head, LinearLayout.LayoutParams(MATCH, dp(56)).apply { topMargin = dp(6) })
        p.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        // illustration: a glowing screen in a soft disc
        val art = FrameLayout(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                gradientType = android.graphics.drawable.GradientDrawable.RADIAL_GRADIENT
                gradientRadius = dp(120).toFloat()
                colors = intArrayOf(0x405B8BD6, 0x005B8BD6)
            }
        }
        art.addView(FrameLayout(this).apply {
            background = rounded(0x26FFFFFF, dp(36).toFloat())
            addView(icon(R.drawable.ic_screen_share, C.cream, 72), FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER))
            breathe(1.04f, 2400)
        }, FrameLayout.LayoutParams(dp(150), dp(150), Gravity.CENTER))
        p.addView(art, LinearLayout.LayoutParams(dp(240), dp(240)))
        p.addView(label("You\u2019re sharing your screen!", 25f, C.cream, weight = 600).apply { gravity = Gravity.CENTER; setPadding(dp(24), dp(18), dp(24), 0) },
            LinearLayout.LayoutParams(MATCH, WRAP))
        p.addView(label("You can switch to other apps for your friends to see.", 16.5f, 0xFFD9DEE8.toInt()).apply {
            gravity = Gravity.CENTER; setPadding(dp(28), dp(10), dp(28), 0); setLineSpacing(0f, 1.15f)
        }, LinearLayout.LayoutParams(MATCH, WRAP))
        p.addView(label("Stop sharing", 19f, C.onCream, weight = 600).apply {
            gravity = Gravity.CENTER
            glassBg(30, tint = C.cream, elevationDp = 4)
            setPadding(dp(40), dp(16), dp(40), dp(16))
            setOnClickListener { calls.stopScreenShare() }
        }, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(40) })
        p.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        p.addView(View(this), LinearLayout.LayoutParams(1, dp(CONTROLS_H + 30)))
        root.addView(p, FrameLayout.LayoutParams(MATCH, MATCH))
        sharePanel = p
    }

    private fun attach() {
        val big = bigView ?: return
        val small = smallView ?: return
        if (surfacesReady < 2) return
        if (swapped) calls.attachSurfaces(big.holder.surface, small.holder.surface)
        else calls.attachSurfaces(small.holder.surface, big.holder.surface)
    }

    private fun applyAspects() {
        val bf = bigFrame ?: return
        val sf = smallFrame ?: return
        bf.aspect = if (swapped) selfAspect else remoteAspect
        sf.aspect = if (swapped) remoteAspect else selfAspect
        bf.fill = if (swapped) true else !(userFit ?: calls.remoteIsScreen)
        sf.fill = !(swapped && calls.remoteIsScreen)
    }

    private fun swap() {
        swapped = !swapped
        if (!swapped && calls.zoom > 1f) renderZoom()
        applyAspects()
        attach()
        render()
    }

    private fun canZoom() = swapped && calls.rearCamera && calls.call?.state == State.ACTIVE && calls.maxZoom > 1f

    private fun renderZoom() {
        val z = zoomChip ?: return
        z.visibility = if (canZoom()) View.VISIBLE else View.GONE
        z.text = String.format(Locale.US, if (calls.zoom < 10f) "%.1f×" else "%.0f×", calls.zoom).replace(".0×", "×")
    }

    private var lastTap = 0L
    private fun onVideoTap() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTap < 300 && (fullScreen || shareLayout)) { // double tap: shared screen full screen <-> back
            setFullScreen(!fullScreen)
            lastTap = 0
            return
        }
        if (fullScreen) { lastTap = now; return }
        if (now - lastTap < 300 && bigFrame != null && !swapped) { // double tap: fit <-> fill
            userFit = !(userFit ?: calls.remoteIsScreen)
            applyAspects()
            lastTap = 0
            setControlsVisible(true)
            return
        }
        lastTap = now
        val c = calls.call ?: return
        if (c.video && c.state == State.ACTIVE) setControlsVisible(!controlsVisible)
    }

    // ------------------------------------------------------------------ self-view tile

    private fun innerW() = root.width - root.paddingLeft - root.paddingRight
    private fun innerH() = root.height - root.paddingTop - root.paddingBottom

    private fun tileTouch(v: View) {
        var dx = 0f; var dy = 0f; var downX = 0f; var downY = 0f; var moved = false
        var vt: VelocityTracker? = null
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel(); dragging = true
                    dx = v.translationX - e.rawX; dy = v.translationY - e.rawY; downX = e.rawX; downY = e.rawY; moved = false
                    vt = VelocityTracker.obtain().also { it.addMovement(e) }
                }
                MotionEvent.ACTION_MOVE -> {
                    vt?.addMovement(e)
                    if (shareLayout) return@setOnTouchListener true
                    if (!moved && hypot(e.rawX - downX, e.rawY - downY) > dp(8)) moved = true
                    if (moved) { v.translationX = e.rawX + dx; v.translationY = e.rawY + dy }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    vt?.addMovement(e); vt?.computeCurrentVelocity(1000)
                    val vx = vt?.xVelocity ?: 0f
                    vt?.recycle(); vt = null
                    dragging = false
                    if (e.actionMasked == MotionEvent.ACTION_UP && !moved) onTileTap()
                    else if (moved) settleTile(v, vx)
                }
            }
            true
        }
    }

    private fun onTileTap() {
        if (shareLayout || calls.sharing || calls.call?.state != State.ACTIVE) return
        swap()
    }

    /** After a drag: past an edge (or flung at it) hides the tile, otherwise it snaps to the nearer side. */
    private fun settleTile(v: View, vx: Float) {
        val w = v.width
        val x = v.translationX
        val fling = dp(1800)
        when {
            x < -w * 0.3f || (vx < -fling && x < innerW() / 2f) -> { tileY = clampY(v.translationY); hideTile(-1) }
            x + w > innerW() + w * 0.3f || (vx > fling && x + w > innerW() / 2f) -> { tileY = clampY(v.translationY); hideTile(1) }
            else -> {
                tileX = if (x + w / 2f < innerW() / 2f) dp(EDGE).toFloat() else (innerW() - w - dp(EDGE)).toFloat()
                tileY = clampY(v.translationY)
                placeTile(true)
            }
        }
    }

    private fun clampY(y: Float): Float {
        val h = tile?.height ?: dp(TILE_H)
        val bars = controlsVisible && calls.remoteVideoSize != null
        val top = dp(if (bars) 62 else EDGE).toFloat()
        val bottom = (innerH() - h - if (bars || calls.remoteVideoSize == null) ctrlH() else dp(EDGE)).toFloat()
        return y.coerceIn(top, maxOf(top, bottom))
    }

    private fun hideTile(side: Int) {
        hiddenSide = side
        tileX = if (side < 0) dp(EDGE).toFloat() else (innerW() - (tile?.width ?: 0) - dp(EDGE)).toFloat()
        placeTile(true)
    }

    private fun showTile() {
        hiddenSide = 0
        placeTile(true)
        bumpAutoHide()
    }

    /** Put the tile (and the edge tab) where the current state says. */
    private fun placeTile(animate: Boolean) {
        val t = tile ?: return
        if (root.width == 0 || dragging) return
        val iw = innerW(); val ih = innerH()
        val wantW = dp(if (shareLayout) STRIP_TILE_W else TILE_W)
        val wantH = dp(if (shareLayout) STRIP_TILE_H else TILE_H)
        val lp = t.layoutParams as FrameLayout.LayoutParams
        if (lp.width != wantW || lp.height != wantH) {
            lp.width = wantW; lp.height = wantH; t.layoutParams = lp
        }
        if (tileX < 0) { tileX = (iw - dp(TILE_W) - dp(EDGE)).toFloat(); tileY = dp(72).toFloat() }
        var x: Float; var y: Float
        when {
            fullScreen -> { x = (iw + dp(40)).toFloat(); y = tileY }
            shareLayout -> { x = (iw - wantW - dp(14)).toFloat(); y = (ih - ctrlH() - dp(STRIP_H) + (dp(STRIP_H) - wantH) / 2).toFloat() }
            hiddenSide < 0 -> { x = -(wantW + dp(40)).toFloat(); y = tileY }
            hiddenSide > 0 -> { x = (iw + dp(40)).toFloat(); y = tileY }
            else -> { x = minOf(tileX, (iw - wantW - dp(EDGE)).toFloat()); y = clampY(tileY) }
        }
        if (animate) t.animate().translationX(x).translationY(y).setDuration(220).start()
        else { t.animate().cancel(); t.translationX = x; t.translationY = y }

        val h = handle ?: return
        val showHandle = hiddenSide != 0 && !shareLayout && !fullScreen
        h.visibility = if (showHandle) View.VISIBLE else View.GONE
        if (showHandle) {
            val left = hiddenSide < 0
            h.background = GradientDrawable().apply {
                setColor(0xE6151515.toInt()); setStroke(dp(1), 0x33FFD21F)
                val r = dp(16).toFloat()
                cornerRadii = if (left) floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f) else floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
            }
            (h.getChildAt(0) as ImageView).rotation = if (left) 180f else 0f
            h.translationX = if (left) 0f else (iw - dp(30)).toFloat()
            h.translationY = y + (wantH - dp(76)) / 2f
        }
    }

    /** Peer started/stopped sharing their screen: stream on top, a strip with their card and my camera below. */
    private fun setShareLayout(on: Boolean) {
        if (on == shareLayout) return
        shareLayout = on
        if (on && swapped) { swapped = false; attach() }
        if (!on && fullScreen) { setFullScreen(false); return }
        layoutShare()
    }

    /** Height the controls take at the bottom (measured once laid out). */
    private fun ctrlH() = if (::controls.isInitialized && controls.height > 0) controls.height else dp(CONTROLS_H)

    /** The controls changed height (voice row <-> video sheet): move what sits above them. */
    private fun fitToControls() {
        strip?.let { v -> (v.layoutParams as FrameLayout.LayoutParams).let { it.bottomMargin = ctrlH(); v.layoutParams = it } }
        zoomChip?.let { v -> (v.layoutParams as FrameLayout.LayoutParams).let { it.bottomMargin = ctrlH() + dp(10); v.layoutParams = it } }
        if (shareLayout) layoutShare() else placeTile(false)
    }

    /**
     * Full-screen layers (video, camera-off cover, sharing page) reach under the status bar, navigation bar
     * and camera cutout: negative margins cancel the root's inset padding. Buttons stay inside it.
     */
    private fun bleed(v: View?) {
        v ?: return
        val lp = v.layoutParams as FrameLayout.LayoutParams
        lp.setMargins(-root.paddingLeft, -root.paddingTop, -root.paddingRight, -root.paddingBottom)
        v.layoutParams = lp
    }

    private fun bleedAll() {
        bleed(peerCover)
        sharePanel?.let { bleed(it); it.setPadding(root.paddingLeft, root.paddingTop, root.paddingRight, root.paddingBottom) }
        if (bigClip != null) layoutShare()
    }

    private fun layoutShare() {
        val docked = shareLayout && !fullScreen && !pip
        strip?.visibility = if (docked) View.VISIBLE else View.GONE
        bigClip?.let { c ->
            if (docked) {
                val lp = c.layoutParams as FrameLayout.LayoutParams
                lp.setMargins(0, dp(64), 0, ctrlH() + dp(STRIP_H))
                c.layoutParams = lp
            } else bleed(c)
        }
        applyAspects()
        placeTile(true)
    }

    /** Discord-style: the shared screen fills the phone (turn it sideways for a landscape screen). */
    private fun setFullScreen(on: Boolean) {
        if (on == fullScreen) return
        fullScreen = on
        requestedOrientation = if (on) ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.let { ic ->
            if (on) {
                ic.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                ic.hide(android.view.WindowInsets.Type.systemBars())
            } else ic.show(android.view.WindowInsets.Type.systemBars())
        }
        setControlsVisible(!on)
        layoutShare()
        if (on) Toast.makeText(this, "Double-tap to exit full screen", Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------------ controls

    /** Small glass circle used in the video top bar (stats). */
    private fun roundButton(res: Int, bg: Int, tint: Int = Color.WHITE, size: Int = 56, onClick: () -> Unit) = FrameLayout(this).apply {
        if (bg == CTRL) glassBg(size / 2, dark = true, elevationDp = 0) else glassBg(size / 2, tint = bg, elevationDp = 0)
        addView(ImageView(this@CallActivity).apply {
            setImageResource(res)
            imageTintList = android.content.res.ColorStateList.valueOf(tint)
        }, FrameLayout.LayoutParams(dp(size * 26 / 56), dp(size * 26 / 56), Gravity.CENTER))
        setOnClickListener { onClick(); bumpAutoHide() }
    }

    /**
     * Round control. on = toggled (speaker on, muted, camera off, sharing): cream with a navy icon.
     * Otherwise frosted glass with a white icon; [fill] overrides (red hang-up, green answer).
     */
    private fun ctrl(res: Int, desc: String, on: Boolean = false, fill: Int? = null, size: Int = 72, onClick: () -> Unit) = FrameLayout(this).apply {
        contentDescription = desc
        when {
            fill != null -> glassBg(size / 2, tint = fill, elevationDp = 2)
            on -> glassBg(size / 2, tint = C.cream, elevationDp = 2)
            else -> glassBg(size / 2, dark = true, tint = C.nightGlass, elevationDp = 0)
        }
        val ic = size * 30 / 72
        addView(icon(res, if (on && fill == null) C.onCream else Color.WHITE, ic), FrameLayout.LayoutParams(dp(ic), dp(ic), Gravity.CENTER))
        setOnClickListener { onClick(); bumpAutoHide() }
    }

    private fun row() = hbox().apply { gravity = Gravity.CENTER; clipChildren = false; clipToPadding = false }

    /**
     * One floating glass bar with round icon buttons and no text, used for every call state.
     * Over video the bar is a darker smoked glass so white icons stay readable on bright scenes.
     */
    private fun bar(items: List<View>, size: Int, overVideo: Boolean): LinearLayout {
        val r = row().apply {
            background = if (overVideo) SheetPill(this@CallActivity, 0x8C101828.toInt()) else SheetPill(this@CallActivity)
            val p = dp(10)
            setPadding(p, p, p, p)
        }
        val avail = resources.displayMetrics.widthPixels - dp(24) - dp(20)
        val gap = ((avail - items.size * dp(size)) / maxOf(1, items.size - 1)).coerceIn(dp(6), dp(if (overVideo) 14 else 22))
        for ((i, v) in items.withIndex()) r.addView(v, LinearLayout.LayoutParams(dp(size), dp(size)).apply { if (i > 0) leftMargin = gap })
        return r
    }

    private fun speakerBtn(size: Int) = ctrl(if (calls.speaker) R.drawable.ic_volume_up else R.drawable.ic_volume_down,
        if (calls.speaker) "Speaker on" else "Speaker off", calls.speaker, size = size) { calls.toggleSpeaker() }
    private fun cameraBtn(size: Int) = ctrl(if (calls.cameraOn) R.drawable.ic_videocam else R.drawable.ic_videocam_off,
        if (calls.cameraOn) "Turn camera off" else "Turn camera on", !calls.cameraOn, size = size) { calls.toggleCamera() }
    private fun muteBtn(size: Int) = ctrl(if (calls.muted) R.drawable.ic_mic_off else R.drawable.ic_mic,
        if (calls.muted) "Unmute" else "Mute", calls.muted, size = size) { calls.toggleMute() }
    private fun endBtn(size: Int) = ctrl(R.drawable.ic_call_end, "Hang up", fill = C.danger, size = size) { calls.hangup() }

    private fun buildControls() {
        controls.removeAllViews()
        val c = calls.call ?: return
        builtState = c.state; builtMuted = calls.muted; builtSpeaker = calls.speaker; builtSharing = calls.sharing; builtCamera = calls.cameraOn
        val videoLayout = c.video && c.state == State.ACTIVE && calls.remoteVideoSize != null && !calls.sharing
        builtVideoLayout = videoLayout
        controls.background = null
        controls.setPadding(dp(12), 0, dp(12), dp(24))
        when {
            c.state == State.INCOMING -> {
                val r = row().apply { setPadding(0, dp(8), 0, dp(20)) }
                r.addView(ctrl(R.drawable.ic_call_end, "Decline", fill = C.danger, size = 78) { calls.decline() }, LinearLayout.LayoutParams(dp(78), dp(78)))
                r.addView(View(this), lp(dp(120), 1))
                r.addView(ctrl(if (c.video) R.drawable.ic_videocam else R.drawable.ic_call, "Accept", fill = C.ok, size = 78) { calls.accept() }, LinearLayout.LayoutParams(dp(78), dp(78)))
                controls.addView(r)
                r.staggerChildren(each = 110, y = 50f)
                val accept = r.getChildAt(2)
                accept.postDelayed({ accept.breathe(1.08f, 1400) }, 700) // the answer button pulses
            }
            c.state == State.ENDED -> Unit
            videoLayout -> {
                val b = bar(listOf(
                    speakerBtn(52), cameraBtn(52),
                    ctrl(R.drawable.ic_flip_camera, "Flip camera", size = 52) { flipCamera() }.apply { alpha = if (calls.cameraOn) 1f else 0.4f },
                    muteBtn(52),
                    ctrl(R.drawable.ic_screen_share, "Share screen", size = 52) { toggleShare() },
                    endBtn(52),
                ), 52, overVideo = true)
                controls.addView(b, LinearLayout.LayoutParams(WRAP, WRAP))
                if (firstBar) { firstBar = false; b.from(y = 60f, alpha = 0f, duration = 700, ease = Ease.expoOut) }
            }
            calls.sharing -> {
                // under the "You're sharing" page (it has its own Stop sharing button)
                controls.addView(bar(listOf(cameraBtn(60), muteBtn(60), speakerBtn(60), endBtn(60)), 60, overVideo = false), LinearLayout.LayoutParams(WRAP, WRAP))
            }
            else -> {
                // voice call, or video before the picture arrives
                val items = mutableListOf<View>(speakerBtn(64))
                if (c.video) items += cameraBtn(64)
                items += muteBtn(64)
                items += endBtn(64)
                val b = bar(items, 64, overVideo = false)
                controls.addView(b, LinearLayout.LayoutParams(WRAP, WRAP))
                if (firstBar) { firstBar = false; b.staggerChildren(each = 70, y = 30f) }
            }
        }
    }

    private fun flipCamera() {
        val err = calls.flipCamera()
        if (err != null) Toast.makeText(this, err, Toast.LENGTH_SHORT).show()
        renderZoom()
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
            if (swapped) swap()
            calls.beginScreenShare(resultCode, data)
            Toast.makeText(this, "Sharing your screen. Switch to any app.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleStats() {
        showStats = !showStats
        statsView.visibility = if (showStats && controlsVisible) View.VISIBLE else View.GONE
        statsBtn?.let { b ->
            if (showStats) b.glassBg(22, tint = Color.WHITE, elevationDp = 6) else b.glassBg(22, dark = true, elevationDp = 6)
            (b.getChildAt(0) as ImageView).imageTintList = android.content.res.ColorStateList.valueOf(if (showStats) C.onAccent else Color.WHITE)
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
        placeTile(true)
        bumpAutoHide()
    }

    private fun bumpAutoHide() {
        ui.removeCallbacks(autoHide)
        val c = calls.call ?: return
        if (pip) return
        if (c.video && c.state == State.ACTIVE && calls.remoteVideoSize != null && controlsVisible && !showStats) ui.postDelayed(autoHide, 5000)
    }

    // ------------------------------------------------------------------ state

    private fun render() {
        val c = calls.call
        if (c == null) { finish(); return }
        if (c.id != builtFor) { build(); return }
        val videoLayout = c.video && c.state == State.ACTIVE && calls.remoteVideoSize != null && !calls.sharing
        if (c.state != builtState || calls.muted != builtMuted || calls.speaker != builtSpeaker || calls.sharing != builtSharing ||
            calls.cameraOn != builtCamera || videoLayout != builtVideoLayout) {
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
        if (nightBg != !haveRemoteVideo) {
            nightBg = !haveRemoteVideo
            if (haveRemoteVideo) root.setBackgroundColor(Color.BLACK) else root.wallpaper(dark = true)
        }
        rings.live = c.state == State.ACTIVE
        wave.active = c.state == State.ACTIVE && !calls.muted
        sharePanel?.visibility = if (calls.sharing && c.state == State.ACTIVE) View.VISIBLE else View.GONE
        if (c.video) {
            if (swapped && (calls.sharing || !calls.cameraOn || !calls.peerCameraOn)) swap()
            setShareLayout(haveRemoteVideo && calls.remoteIsScreen)
            peerCover?.visibility = if (haveRemoteVideo && !calls.peerCameraOn && !calls.remoteIsScreen) View.VISIBLE else View.GONE
            tileCover?.visibility = if (calls.cameraOn) View.GONE else View.VISIBLE
            peerCamView?.visibility = if (calls.peerCameraOn) View.VISIBLE else View.GONE
            // the tile is a media-overlay surface: it would sit on top of the sharing page, so hide it then
            tile?.visibility = if ((c.state == State.ACTIVE || c.state == State.CONNECTING) && !calls.sharing) View.VISIBLE else View.INVISIBLE
            placeTile(true)
            renderZoom()
        }
        renderStatus()
        bumpAutoHide()
        updatePip()
        applyPip()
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
        waitingStatus.text = if (c.state == State.ACTIVE) Fmt.duration(((SystemClock.elapsedRealtime() - c.connectedAt) / 1000).toInt()) else t
        val path = calls.session?.path ?: c.path
        waitTop.text = when (c.state) {
            State.ACTIVE -> if (path.startsWith("direct")) "Direct Wi-Fi connection" else if (path == "relay") "Connected via server" else path
            State.INCOMING, State.ENDED -> ""
            else -> if (c.video) "Video call" else "Voice call"
        }
        topStatus.text = t
        if (showStats) {
            val s = calls.session
            val st = calls.stats
            statsView.text = if (s != null && st != null) st.report(s.txDesc, NetInfo.wifi(this)) else "no media yet"
        }
    }

    // started/stopped (not resumed/paused): the floating window is paused but must keep updating
    override fun onStart() {
        super.onStart()
        calls.addListener(listener)
        ui.post(ticker)
        render()
    }

    override fun onStop() {
        super.onStop()
        calls.removeListener(listener)
        ui.removeCallbacks(ticker)
        ui.removeCallbacks(autoHide)
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(pipActions) } catch (_: Exception) {}
        try { wifiLock?.release() } catch (_: Exception) {}
        calls.onRemoteVideoSize = null
        calls.onPeerCamSize = null
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // While ringing, Back does nothing; during a call it leaves this screen and the call keeps going
        // (the "Ongoing call" notification brings it back).
        val c = calls.call
        if (fullScreen) { setFullScreen(false); return }
        if (enterPip()) return // Back during a video call also shrinks it to the floating window
        if (c == null || c.state == State.ACTIVE) {
            @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    @Suppress("DEPRECATION")
    private fun onBackPressedCompat() = onBackPressed()

    companion object {
        const val EXTRA_ANSWER = "answer"
        private const val REQ_SHARE = 42
        private const val PIP_ACTION = "com.callingapp.PIP_ACTION"
        private const val CTRL = 0x73303030 // translucent graphite for control buttons over video
        private val CALL_BG = C.night
        private const val TILE_W = 112
        private const val TILE_H = 199
        private const val STRIP_TILE_W = 72
        private const val STRIP_TILE_H = 128
        private const val STRIP_H = 140
        private const val CONTROLS_H = 150
        private const val EDGE = 10
    }
}
