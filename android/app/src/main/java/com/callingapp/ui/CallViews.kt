package com.callingapp.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Voice-call portrait: a cream avatar disc inside soft concentric rings (gold and blue on navy),
 * with a warm glow behind. The rings breathe outwards while the call is live.
 */
class RingsView(ctx: Context) : FrameLayout(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private var phase = 0f
    private var anim: ValueAnimator? = null

    init { setWillNotDraw(false); clipChildren = false }

    /** Put the avatar (any view) in the middle at [sizeDp]. */
    fun setCenter(v: View, sizeDp: Int) {
        removeAllViews()
        addView(v, LayoutParams((sizeDp * d).toInt(), (sizeDp * d).toInt(), Gravity.CENTER))
    }

    var live = false
        set(v) {
            if (field == v) return
            field = v
            anim?.cancel()
            if (v) anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 2600; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
                addUpdateListener { phase = it.animatedValue as Float; invalidate() }
                start()
            } else { phase = 0f; invalidate() }
        }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val r = minOf(w, h) / 2f
        glow.shader = RadialGradient(w / 2f, h / 2f, r, intArrayOf(0x66E3B95C, 0x26E3B95C, 0x00E3B95C), floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        val r = minOf(width, height) / 2f
        c.drawCircle(cx, cy, r, glow)
        val breathe = 1f + 0.025f * sin(phase * 2 * PI).toFloat()
        ring.strokeWidth = 1.2f * d; ring.color = 0x40A9C1E6
        c.drawCircle(cx, cy, r * 0.97f * breathe, ring)
        ring.strokeWidth = 2.2f * d; ring.color = C.sky
        c.drawCircle(cx, cy, r * 0.86f * breathe, ring)
        ring.strokeWidth = 2.2f * d; ring.color = C.gold
        c.drawCircle(cx, cy, r * 0.77f * (2f - breathe), ring)
        ring.strokeWidth = 10f * d; ring.color = 0x33F8F0DA
        c.drawCircle(cx, cy, r * 0.68f, ring)
        // an expanding ripple while live
        if (live) {
            val t = phase
            ring.strokeWidth = 1.5f * d
            ring.color = ((1f - t) * 0x55).toInt() shl 24 or 0xE3B95C
            c.drawCircle(cx, cy, r * (0.66f + 0.34f * t), ring)
        }
    }

    override fun onDetachedFromWindow() { anim?.cancel(); super.onDetachedFromWindow() }
}

/** Little gold voice waveform under the avatar; it moves while [active] and rests flat otherwise. */
class WaveView(ctx: Context) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = C.gold; strokeCap = Paint.Cap.ROUND }
    private var t = 0f
    private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1400; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
        addUpdateListener { t = it.animatedValue as Float; invalidate() }
    }
    private val shape = floatArrayOf(0.3f, 0.55f, 0.85f, 0.4f, 0.2f, 0.25f, 0.6f, 1f, 0.7f, 0.45f, 0.8f, 0.5f, 0.3f)

    var active = false
        set(v) { if (field != v) { field = v; if (v) anim.start() else { anim.cancel(); t = 0f; invalidate() } } }

    override fun onDraw(c: Canvas) {
        val n = shape.size
        val gap = 7f * d
        bar.strokeWidth = 3.2f * d
        val total = gap * (n - 1)
        val x0 = (width - total) / 2f
        val cy = height / 2f
        for (i in 0 until n) {
            val wob = if (active) 0.55f + 0.45f * abs(sin((t * 2 + i * 0.13f) * PI.toFloat())) else 0.35f
            val h = (height * 0.9f) * shape[i] * wob / 2f
            val x = x0 + i * gap
            c.drawLine(x, cy - maxOf(h, 1.5f * d), x, cy + maxOf(h, 1.5f * d), bar)
        }
    }

    override fun onDetachedFromWindow() { anim.cancel(); super.onDetachedFromWindow() }
}

/** Bottom sheet behind call controls: rounded top, translucent fill, hairline rim and a grab handle. */
class SheetDrawable(private val ctx: Context, private val fill: Int, private val rimColor: Int = 0x2EFFFFFF) : android.graphics.drawable.Drawable() {
    private val d = ctx.resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f; color = rimColor }
    private val handle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x59FFFFFF; strokeWidth = 4f * d; strokeCap = Paint.Cap.ROUND }

    override fun draw(c: Canvas) {
        val b = bounds
        val r = 32f * d
        c.drawRoundRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom + r, r, r, p)
        c.drawRoundRect(b.left + 0.5f, b.top + 0.5f, b.right - 0.5f, b.bottom + r, r, r, rim)
        val cx = b.exactCenterX()
        c.drawLine(cx - 18 * d, b.top + 12 * d, cx + 18 * d, b.top + 12 * d, handle)
    }

    override fun setAlpha(a: Int) = Unit
    override fun setColorFilter(cf: android.graphics.ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

/** Fully rounded frosted bar (controls while sharing the screen). */
class SheetPill(ctx: Context, fill: Int = 0x2EFFFFFF) : android.graphics.drawable.Drawable() {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f; color = 0x33FFFFFF }

    override fun draw(c: Canvas) {
        val b = bounds
        val r = b.height() / 2f
        c.drawRoundRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), r, r, p)
        c.drawRoundRect(b.left + 0.5f, b.top + 0.5f, b.right - 0.5f, b.bottom - 0.5f, r, r, rim)
    }

    override fun setAlpha(a: Int) = Unit
    override fun setColorFilter(cf: android.graphics.ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
