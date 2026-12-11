package com.callingapp.ui

import android.app.Activity
import android.content.Intent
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
        bigClip = null; bigFrame = null; bigView = null; smallFrame = null; smallView = null
        tile = null; handle = null; strip = null; sharingChip = null; zoomChip = null
        peerCover = null; tileCover = null; peerCamBox = null; peerCamFrame = null; peerCamView = null; fullScreen = false
        swapped = false; hiddenSide = 0; shareLayout = false; tileX = -1f; tileY = -1f; surfacesReady = 0

        if (c.video) buildVideo(name, c.peer) else calls.attachSurfaces(null, null)

        // Centered avatar + name + status: while ringing/connecting, and for voice calls.
        waiting = vbox().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(avatar(name, c.peer, 112).apply { background = ringCircle(C.avatar(c.peer), C.accent, dp(3)); breathe(1.05f, 2200) })
            addView(label(name, 28f, Color.WHITE, bold = true, lines = 1).apply { setPadding(0, dp(20), 0, dp(4)) }, LinearLayout.LayoutParams(WRAP, WRAP))
        }
        waitingStatus = label("", 16f, 0xFFB8B8B8.toInt())
        waiting.addView(waitingStatus, LinearLayout.LayoutParams(WRAP, WRAP))
        root.addView(waiting, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER).apply { bottomMargin = dp(120) })
        waiting.post { waiting.staggerChildren(each = 90, y = 24f) }

        // Top bar over video: minimise · name + timer/path · stats.
        topBar = FrameLayout(this).apply {
            setPadding(dp(16), dp(10), dp(16), dp(40))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x99000000.toInt(), 0))
        }
        topBar.addView(roundButton(R.drawable.ic_back, CTRL, size = 44) { onBackPressedCompat() },
            FrameLayout.LayoutParams(dp(44), dp(44), Gravity.START or Gravity.TOP))
        val titles = vbox().apply { gravity = Gravity.CENTER_HORIZONTAL }
        titles.addView(label(name, 17f, Color.WHITE, bold = true, lines = 1).apply { setShadowLayer(6f, 0f, 1f, Color.BLACK) }, LinearLayout.LayoutParams(WRAP, WRAP))
        topStatus = label("", 13f, 0xFFD5D5D5.toInt()).apply { setShadowLayer(6f, 0f, 1f, Color.BLACK) }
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
            gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(12), dp(40), dp(12), dp(28))
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0x8C000000.toInt(), 0))
        }
        root.addView(controls, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))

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
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            // first layout, rotation, or system bars shown/hidden (they change the padding)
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
            setBackgroundColor(CALL_BG)
            visibility = View.GONE
            addView(avatar(name, peer, 96))
            addView(label("Camera off", 15f, 0xFFB8B8B8.toInt()).apply { setPadding(0, dp(14), 0, 0) }, LinearLayout.LayoutParams(WRAP, WRAP))
        }
        root.addView(cover, FrameLayout.LayoutParams(MATCH, MATCH))
        peerCover = cover

        val t = FrameLayout(this).apply {
            background = rounded(0xFF151515.toInt(), dp(18).toFloat())
            setPadding(dp(2), dp(2), dp(2), dp(2))
            elevation = dp(8).toFloat()
        }
        val sf = AspectFrame(this).apply { fill = true }
        val small = SurfaceView(this).apply { setZOrderMediaOverlay(true); holder.setFixedSize(lw, lh) }
        sf.addView(small, FrameLayout.LayoutParams(MATCH, MATCH))
        t.addView(FrameLayout(this).apply { clipChildren = true; addView(sf, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER)) })
        val tc = FrameLayout(this).apply {
            setBackgroundColor(0xFF1C1C1C.toInt())
            visibility = View.GONE
            addView(ImageView(this@CallActivity).apply {
                setImageResource(R.drawable.ic_videocam_off)
                imageTintList = android.content.res.ColorStateList.valueOf(0xFF9A9A9A.toInt())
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
            background = rounded(0xFF151515.toInt(), dp(18).toFloat())
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val box = FrameLayout(this).apply {
            background = rounded(0xFF222222.toInt(), dp(12).toFloat())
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

        sharingChip = label("You're sharing your screen", 13.5f, C.onAccent, bold = true).apply {
            background = rounded(C.accent, dp(18).toFloat())
            setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
        }
        root.addView(sharingChip, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(84) })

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
        val bottom = (innerH() - h - dp(if (bars || calls.remoteVideoSize == null) CONTROLS_H else EDGE)).toFloat()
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
            shareLayout -> { x = (iw - wantW - dp(14)).toFloat(); y = (ih - dp(CONTROLS_H) - dp(STRIP_H) + (dp(STRIP_H) - wantH) / 2).toFloat() }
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

    private fun layoutShare() {
        val docked = shareLayout && !fullScreen
        strip?.visibility = if (docked) View.VISIBLE else View.GONE
        bigClip?.let { c ->
            val lp = c.layoutParams as FrameLayout.LayoutParams
            lp.topMargin = if (docked) dp(64) else 0
            lp.bottomMargin = if (docked) dp(CONTROLS_H + STRIP_H) else 0
            c.layoutParams = lp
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

    private fun roundButton(res: Int, bg: Int, tint: Int = Color.WHITE, size: Int = 56, onClick: () -> Unit) = FrameLayout(this).apply {
        if (bg == CTRL) glassBg(size / 2, dark = true, elevationDp = 0) else glassBg(size / 2, tint = bg, elevationDp = 0)
        addView(ImageView(this@CallActivity).apply {
            setImageResource(res)
            imageTintList = android.content.res.ColorStateList.valueOf(tint)
        }, FrameLayout.LayoutParams(dp(size * 26 / 56), dp(size * 26 / 56), Gravity.CENTER))
        setOnClickListener { onClick(); bumpAutoHide() }
    }


    private fun buildControls() {
        controls.removeAllViews()
        val c = calls.call ?: return
        builtState = c.state; builtMuted = calls.muted; builtSpeaker = calls.speaker; builtSharing = calls.sharing; builtCamera = calls.cameraOn
        when (c.state) {
            State.INCOMING -> {
                val row = hbox().apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, dp(24)); clipChildren = false; clipToPadding = false }
                row.addView(roundButton(R.drawable.ic_call_end, C.danger, size = 72) { calls.decline() }.apply { contentDescription = "Decline" }, LinearLayout.LayoutParams(dp(72), dp(72)))
                row.addView(View(this), lp(dp(96), 1))
                row.addView(roundButton(if (c.video) R.drawable.ic_videocam else R.drawable.ic_call, C.accent, C.onAccent, size = 72) { calls.accept() }.apply { contentDescription = "Accept" }, LinearLayout.LayoutParams(dp(72), dp(72)))
                controls.addView(row)
            }
            State.ENDED -> Unit
            else -> {
                // One liquid-glass pill like Apple's: icon + label segments; "on" segments get a brighter
                // glass lens. Hanging up stays a separate red button.
                val row = hbox().apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false }
                val pill = GlassView(this).apply { radius = dp(31).toFloat() }
                val segs = hbox().apply { setPadding(dp(5), dp(5), dp(5), dp(5)) }
                fun seg(res: Int, text: String, on: Boolean, onClick: () -> Unit) {
                    val v = vbox().apply {
                        gravity = Gravity.CENTER
                        contentDescription = text
                        if (on) background = rounded(0x33FFFFFF, dp(26).toFloat())
                        addView(ImageView(this@CallActivity).apply {
                            setImageResource(res)
                            imageTintList = android.content.res.ColorStateList.valueOf(if (on) C.accentHi else Color.WHITE)
                        }, LinearLayout.LayoutParams(dp(24), dp(24)))
                        setOnClickListener { onClick(); bumpAutoHide() }
                        pressScale(0.9f)
                    }
                    segs.addView(v, LinearLayout.LayoutParams(dp(54), dp(52)))
                }
                seg(if (calls.speaker) R.drawable.ic_volume_up else R.drawable.ic_volume_down, "Speaker", calls.speaker) { calls.toggleSpeaker() }
                if (c.video && !calls.sharing && calls.cameraOn) seg(R.drawable.ic_flip_camera, "Flip camera", false) { flipCamera() }
                if (c.video) seg(if (calls.cameraOn) R.drawable.ic_videocam else R.drawable.ic_videocam_off, if (calls.cameraOn) "Turn camera off" else "Turn camera on", !calls.cameraOn) { calls.toggleCamera() }
                if (c.video && c.state == State.ACTIVE) seg(R.drawable.ic_screen_share, if (calls.sharing) "Stop" else "Share", calls.sharing) { toggleShare() }
                seg(if (calls.muted) R.drawable.ic_mic_off else R.drawable.ic_mic, if (calls.muted) "Unmute" else "Mute", calls.muted) { calls.toggleMute() }
                pill.addView(segs)
                row.addView(pill, LinearLayout.LayoutParams(WRAP, WRAP))
                row.addView(roundButton(R.drawable.ic_call_end, C.danger, size = 62) { calls.hangup() }.apply { contentDescription = "Hang up" },
                    LinearLayout.LayoutParams(dp(62), dp(62)).apply { leftMargin = dp(10) })
                controls.addView(row, LinearLayout.LayoutParams(WRAP, WRAP))
                if (firstBar) { firstBar = false; stagger(listOf(pill, row.getChildAt(1)), each = 90, y = 40f, scale = 0.9f) }
            }
        }
        if (c.state == State.INCOMING && controls.childCount > 0) {
            val r = controls.getChildAt(0) as ViewGroup
            r.staggerChildren(each = 110, y = 50f)
            val accept = r.getChildAt(r.childCount - 1)
            accept.postDelayed({ accept.breathe(1.08f, 1400) }, 700) // the answer button pulses (yoyo)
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
        if (c.video && c.state == State.ACTIVE && calls.remoteVideoSize != null && controlsVisible && !showStats) ui.postDelayed(autoHide, 5000)
    }

    // ------------------------------------------------------------------ state

    private fun render() {
        val c = calls.call
        if (c == null) { finish(); return }
        if (c.id != builtFor) { build(); return }
        if (c.state != builtState || calls.muted != builtMuted || calls.speaker != builtSpeaker || calls.sharing != builtSharing || calls.cameraOn != builtCamera) {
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
        if (c.video) {
            if (swapped && (calls.sharing || !calls.cameraOn || !calls.peerCameraOn)) swap()
            setShareLayout(haveRemoteVideo && calls.remoteIsScreen)
            peerCover?.visibility = if (haveRemoteVideo && !calls.peerCameraOn && !calls.remoteIsScreen) View.VISIBLE else View.GONE
            tileCover?.visibility = if (calls.cameraOn) View.GONE else View.VISIBLE
            peerCamView?.visibility = if (calls.peerCameraOn) View.VISIBLE else View.GONE
            tile?.visibility = if (c.state == State.ACTIVE || c.state == State.CONNECTING) View.VISIBLE else View.INVISIBLE
            sharingChip?.visibility = if (calls.sharing) View.VISIBLE else View.GONE
            placeTile(true)
            renderZoom()
        }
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
        calls.onPeerCamSize = null
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // While ringing, Back does nothing; during a call it leaves this screen and the call keeps going
        // (the "Ongoing call" notification brings it back).
        val c = calls.call
        if (fullScreen) { setFullScreen(false); return }
        if (c == null || c.state == State.ACTIVE) {
            @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    @Suppress("DEPRECATION")
    private fun onBackPressedCompat() = onBackPressed()

    companion object {
        private const val REQ_SHARE = 42
        private const val CTRL = 0x73303030 // translucent graphite for control buttons over video
        private const val CALL_BG = 0xFF070707.toInt()
        private const val TILE_W = 112
        private const val TILE_H = 199
        private const val STRIP_TILE_W = 72
        private const val STRIP_TILE_H = 128
        private const val STRIP_H = 140
        private const val CONTROLS_H = 100
        private const val EDGE = 10
    }
}
