package com.callingapp.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.FrameLayout

/**
 * Liquid-glass panel: shows a live, blurred copy of [source] (the content scrolling underneath),
 * then a milky tint, a top shine and a bright rim, like Apple's glass bars.
 *
 * The blur is GPU-only (Android 12+): every frame the source view's display list is re-recorded
 * into our own RenderNode, which carries a blur RenderEffect. No bitmaps are copied, so scrolling
 * stays smooth. On older phones it falls back to a frosted, mostly opaque fill.
 */
class GlassView(ctx: Context, private val dark: Boolean = false) : FrameLayout(ctx) {

    /** The view behind this panel. Must not contain this panel. */
    var source: View? = null
    /** Solid colour behind the blurred copy (the source may have a transparent background). */
    var backdrop = if (dark) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
    var radius = 0f
        set(v) { field = v; clip.reset(); clip.addRoundRect(box, v, v, Path.Direction.CW); invalidateOutline(); invalidate() }

    private val blurOn = Build.VERSION.SDK_INT >= 31
    private val node: RenderNode? = if (blurOn) RenderNode("glass").apply {
        val r = 22f * ctx.resources.displayMetrics.density
        setRenderEffect(RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP))
    } else null

    private val clip = Path()
    private val box = RectF()
    private val tint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shine = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val here = IntArray(2)
    private val there = IntArray(2)

    private val recorder = ViewTreeObserver.OnPreDrawListener { record(); true }
    // Lists move their children without invalidating us: redraw on scroll so the blur follows.
    private val scrolled = ViewTreeObserver.OnScrollChangedListener { invalidate() }

    init {
        setWillNotDraw(false)
        val d = ctx.resources.displayMetrics.density
        rim.strokeWidth = 1.5f * d
        edge.strokeWidth = 1f
        edge.color = if (dark) 0x40000000 else 0x1A000000
        tint.color = when {
            dark && blurOn -> 0x5914171C
            dark -> 0xE014171C.toInt()
            blurOn -> 0xA6FFFFFF.toInt()
            else -> 0xF2FFFFFF.toInt()
        }
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, radius)
        }
        clipToOutline = true
        elevation = 10 * d
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnPreDrawListener(recorder)
        viewTreeObserver.addOnScrollChangedListener(scrolled)
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnPreDrawListener(recorder)
        viewTreeObserver.removeOnScrollChangedListener(scrolled)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        box.set(0f, 0f, w.toFloat(), h.toFloat())
        clip.reset(); clip.addRoundRect(box, radius, radius, Path.Direction.CW)
        val hi = if (dark) 0x33FFFFFF else 0x8CFFFFFF.toInt()
        shine.shader = LinearGradient(0f, 0f, 0f, h * 0.55f, hi, 0x00FFFFFF, Shader.TileMode.CLAMP)
        rim.shader = LinearGradient(0f, 0f, 0f, h.toFloat(),
            if (dark) 0x66FFFFFF else 0xFFFFFFFF.toInt(), if (dark) 0x14FFFFFF else 0x66FFFFFF, Shader.TileMode.CLAMP)
    }

    /** Copy what's behind us (as a display list, not pixels) into the blurred node. */
    private fun record() {
        val n = node ?: return
        val src = source ?: return
        if (width == 0 || height == 0 || !isShown) return
        getLocationInWindow(here); src.getLocationInWindow(there)
        n.setPosition(0, 0, width, height)
        val c = n.beginRecording(width, height)
        try {
            c.translate((there[0] - here[0]).toFloat(), (there[1] - here[1]).toFloat())
            src.draw(c)
        } finally {
            n.endRecording()
        }
    }

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        canvas.clipPath(clip)
        canvas.drawColor(backdrop)
        if (node != null && canvas.isHardwareAccelerated && source != null) canvas.drawRenderNode(node)
        canvas.drawRect(box, tint)
        canvas.drawRect(box, shine)
        canvas.restore()
        if (radius == 0f) { // full-width bar: just a hairline under it
            canvas.drawLine(0f, height - 0.5f, width.toFloat(), height - 0.5f, edge); return
        }
        val i = rim.strokeWidth / 2
        canvas.drawRoundRect(box.left + i, box.top + i, box.right - i, box.bottom - i, radius - i, radius - i, rim)
        canvas.drawRoundRect(box, radius, radius, edge)
    }
}
