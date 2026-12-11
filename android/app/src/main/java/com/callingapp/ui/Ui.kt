package com.callingapp.ui

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.EditText
import android.widget.ImageView
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ImageSpan
import com.callingapp.R
import com.callingapp.data.MsgStatus
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Colours: black, yellow and white with a touch of red. Glass surfaces sit on top (see glass()). */
object C {
    const val isDark = true
    const val bg = 0xFF070707.toInt()          // screen background
    const val chatBg = 0xFF0C0C0C.toInt()      // behind chat bubbles
    const val surface = 0xFF181818.toInt()     // search pill, input, cards
    const val surface2 = 0xFF242424.toInt()    // pressed / secondary fills
    const val stroke = 0x24FFFFFF               // hairline borders
    const val panel = surface
    const val header = bg
    const val accent = 0xFFFFD21F.toInt()      // signal yellow: new chat, send, selected tab
    const val onAccent = 0xFF0A0A0A.toInt()    // text and icons on yellow
    const val accentHi = 0xFFFFD21F.toInt()    // yellow text and icons on black
    const val accentSoft = 0x33FFD21F           // selected chip / nav pill
    const val text = 0xFFFFFFFF.toInt()
    const val sub = 0xFF9C9C9C.toInt()
    const val icon = 0xFFDADADA.toInt()
    const val bubbleOut = accent
    const val bubbleIn = 0xFF1C1C1C.toInt()
    const val tickBlue = 0xFF0A0A0A.toInt()     // read ticks on a yellow bubble
    const val divider = 0xFF1E1E1E.toInt()
    const val danger = 0xFFE10600.toInt()      // the little red: hang up, missed, unread, LIVE
    const val ok = accent
    const val chip = surface
    const val ripple = 0x29FFFFFF
    private val avatarColors = intArrayOf(0xFF3A3A3A.toInt(), 0xFF5A4A12.toInt(), 0xFF4A1414.toInt(), 0xFF2E2E2E.toInt(),
        0xFF6B5A16.toInt(), 0xFF3D3D3D.toInt(), 0xFF5C1818.toInt(), 0xFF4B4B4B.toInt(), 0xFF7A6514.toInt(), 0xFF262626.toInt())
    fun avatar(id: Long) = avatarColors[(id % avatarColors.size).toInt().let { if (it < 0) -it else it }]
}

/**
 * Liquid-glass look for buttons and small surfaces: a translucent fill that is brighter at the top,
 * a bright inner rim (light catching the edge) and a faint outer hairline. Pair with elevation for
 * the soft floating shadow. dark = on video / dark backgrounds.
 */
fun glass(radius: Float, darkGlass: Boolean = false, tint: Int? = null): android.graphics.drawable.Drawable =
    LiquidGlass(radius, darkGlass || C.isDark, tint)

/**
 * Liquid glass, like Apple's: a see-through body, a specular rim that is bright where light hits
 * (top-left and bottom-right corners) and fades along the sides, a soft top shine and a faint
 * glow along the bottom edge where light bounces back inside the glass.
 */
class LiquidGlass(private val radius: Float, private val dark: Boolean, private val tint: Int?) : android.graphics.drawable.Drawable() {
    private val fill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val shine = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val glow = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val rim = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { style = android.graphics.Paint.Style.STROKE }
    private val edge = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { style = android.graphics.Paint.Style.STROKE; strokeWidth = 1f }
    private val r = android.graphics.RectF()

    override fun onBoundsChange(b: android.graphics.Rect) {
        val w = b.width().toFloat(); val h = b.height().toFloat()
        r.set(b)
        val clamp = android.graphics.Shader.TileMode.CLAMP
        fill.shader = android.graphics.LinearGradient(0f, b.top.toFloat(), 0f, b.bottom.toFloat(),
            if (tint != null) intArrayOf(lighten(tint, 0.28f), tint) else if (dark) intArrayOf(0x2EFFFFFF, 0x0FFFFFFF) else intArrayOf(0xFFFFFFFF.toInt(), 0xF0F6F8F9.toInt()),
            null, clamp)
        shine.shader = android.graphics.LinearGradient(0f, b.top.toFloat(), 0f, b.top + h * 0.5f,
            if (tint != null || dark) 0x38FFFFFF else 0x99FFFFFF.toInt(), 0x00FFFFFF, clamp)
        glow.shader = android.graphics.LinearGradient(0f, b.bottom.toFloat(), 0f, b.bottom - h * 0.35f,
            if (tint != null) 0x26FFFFFF else 0x14FFFFFF, 0x00FFFFFF, clamp)
        rim.strokeWidth = maxOf(1.5f, minOf(w, h) / 40f)
        val hi = if (tint != null) 0xA6FFFFFF.toInt() else if (dark) 0x8CFFFFFF.toInt() else 0xFFFFFFFF.toInt()
        val lo = if (tint != null) 0x26FFFFFF else if (dark) 0x14FFFFFF else 0x80FFFFFF.toInt()
        val mid = if (tint != null) 0x4DFFFFFF else if (dark) 0x40FFFFFF else 0xCCFFFFFF.toInt()
        rim.shader = android.graphics.LinearGradient(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(),
            intArrayOf(hi, lo, lo, mid), floatArrayOf(0f, 0.38f, 0.62f, 1f), clamp)
        edge.color = if (dark) 0x59000000 else 0x14000000
    }

    override fun draw(c: android.graphics.Canvas) {
        val rad = minOf(radius, r.height() / 2)
        c.drawRoundRect(r, rad, rad, fill)
        c.drawRoundRect(r, rad, rad, shine)
        c.drawRoundRect(r, rad, rad, glow)
        c.drawRoundRect(r, rad, rad, edge)
        val i = rim.strokeWidth / 2 + 0.5f
        c.drawRoundRect(r.left + i, r.top + i, r.right - i, r.bottom - i, rad - i, rad - i, rim)
    }

    override fun getOutline(o: android.graphics.Outline) = o.setRoundRect(bounds, minOf(radius, bounds.height() / 2f))
    override fun setAlpha(a: Int) = Unit
    override fun setColorFilter(cf: android.graphics.ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

private fun lighten(c: Int, f: Float): Int {
    val r = (Color.red(c) + (255 - Color.red(c)) * f).toInt()
    val g = (Color.green(c) + (255 - Color.green(c)) * f).toInt()
    val b = (Color.blue(c) + (255 - Color.blue(c)) * f).toInt()
    return Color.argb(Color.alpha(c), r, g, b)
}

/** Apply glass() as the view's background (with ripple and floating shadow). */
fun View.glassBg(radiusDp: Int, dark: Boolean = false, tint: Int? = null, elevationDp: Int = 4) {
    val d = context.resources.displayMetrics.density
    val mask = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = radiusDp * d }
    background = RippleDrawable(ColorStateList.valueOf(if (tint != null) 0x33000000 else 0x33FFFFFF), glass(radiusDp * d, dark, tint), mask)
    elevation = elevationDp * d
    pressScale()
}

fun Context.dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

fun rounded(color: Int, radius: Float) = GradientDrawable().apply { setColor(color); cornerRadius = radius }

/** Bubble: big radius everywhere except the corner that points at the sender. */
fun bubbleShape(color: Int, mine: Boolean, r: Float, tail: Float) = GradientDrawable().apply {
    setColor(color)
    cornerRadii = if (mine) floatArrayOf(r, r, r, r, tail, tail, r, r) else floatArrayOf(r, r, r, r, r, r, tail, tail)
}

fun ringCircle(fill: Int, ring: Int, width: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(fill); setStroke(width, ring) }

fun circle(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }

fun ripple(content: android.graphics.drawable.Drawable?) = RippleDrawable(ColorStateList.valueOf(C.ripple), content, null)

fun Context.label(s: CharSequence = "", sp: Float = 15f, color: Int = C.text, bold: Boolean = false, lines: Int = 0) = TextView(this).apply {
    text = s
    setTextColor(color)
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
    if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    if (lines > 0) { maxLines = lines; ellipsize = TextUtils.TruncateAt.END }
}

fun Context.vbox() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
fun Context.hbox() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

fun lp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)
const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

fun Context.avatar(name: String, id: Long, sizeDp: Int) = TextView(this).apply {
    val initials = name.split(' ', '_', '.').filter { it.isNotEmpty() }.take(2).joinToString("") { it.first().uppercase() }.ifEmpty { "?" }
    text = initials
    gravity = Gravity.CENTER
    setTextColor(Color.WHITE)
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeDp * 0.36f)
    typeface = Typeface.DEFAULT_BOLD
    background = circle(C.avatar(id))
    layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
}

fun Context.icon(res: Int, tint: Int = C.text, sizeDp: Int = 24) = ImageView(this).apply {
    setImageResource(res)
    imageTintList = ColorStateList.valueOf(tint)
    layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
}

/** Round, borderless icon button (header bars). */
fun Context.iconButton(res: Int, tint: Int = C.text, sizeDp: Int = 24, onClick: () -> Unit) = ImageView(this).apply {
    setImageResource(res)
    imageTintList = ColorStateList.valueOf(tint)
    scaleType = ImageView.ScaleType.CENTER_INSIDE
    val pad = dp(12)
    setPadding(pad, pad, pad, pad)
    background = RippleDrawable(ColorStateList.valueOf(C.ripple), null, circle(Color.WHITE))
    layoutParams = LinearLayout.LayoutParams(dp(sizeDp) + pad * 2, dp(sizeDp) + pad * 2)
    setOnClickListener { onClick() }
}

/** Round liquid-glass button (header actions). fill = tint the glass with a colour (e.g. green). */
fun Context.roundButton(res: Int, sizeDp: Int = 44, fill: Int? = null, tint: Int = C.icon, iconDp: Int = 20, dark: Boolean = false, onClick: () -> Unit) =
    android.widget.FrameLayout(this).apply {
        glassBg(sizeDp / 2, dark, fill, elevationDp = 3)
        addView(icon(res, tint, iconDp), android.widget.FrameLayout.LayoutParams(dp(iconDp), dp(iconDp), Gravity.CENTER))
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        setOnClickListener { onClick() }
    }

/** Filter chip ("All", "Unread", …): soft green when selected, glass otherwise. */
fun Context.chip(text: String, selected: Boolean, onClick: () -> Unit) = label(text, 14f, if (selected) C.accentHi else C.text, bold = selected).apply {
    setPadding(dp(16), dp(7), dp(16), dp(7))
    if (selected) { background = ripple(rounded(C.accentSoft, dp(18).toFloat())); elevation = 0f }
    else glassBg(18, elevationDp = 2)
    setOnClickListener { onClick() }
}

/** Unread counter bubble. */
fun Context.badge(n: Int) = label(if (n > 99) "99+" else n.toString(), 12f, Color.WHITE, bold = true).apply {
    gravity = Gravity.CENTER
    minWidth = dp(22); minHeight = dp(22)
    setPadding(dp(6), 0, dp(6), 0)
    background = rounded(C.danger, dp(11).toFloat())
}

/** Inline icon for text (message ticks, call log arrows). */
fun Context.iconSpan(res: Int, tint: Int, sizePx: Int): CharSequence {
    val d = getDrawable(res)!!.mutate()
    d.setTint(tint)
    d.setBounds(0, 0, sizePx, sizePx)
    return SpannableString(" ").apply { setSpan(ImageSpan(d, ImageSpan.ALIGN_BASELINE), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
}

/** Message status ticks. onAccent: drawn on a yellow (outgoing) bubble. */
fun Context.ticks(status: Int, sizePx: Int, onAccent: Boolean = false): CharSequence {
    val dim = if (onAccent) 0x8C000000.toInt() else C.sub
    return when (status) {
        MsgStatus.PENDING -> iconSpan(R.drawable.ic_clock, dim, sizePx)
        MsgStatus.SENT -> iconSpan(R.drawable.ic_check, dim, sizePx)
        MsgStatus.DELIVERED -> iconSpan(R.drawable.ic_done_all, dim, sizePx)
        else -> iconSpan(R.drawable.ic_done_all, if (onAccent) C.danger else C.accentHi, sizePx)
    }
}

fun Context.pillButton(text: String, color: Int = C.accent, onClick: () -> Unit) = label(text, 15.5f, if (color == C.accent) C.onAccent else C.text, bold = true).apply {
    gravity = Gravity.CENTER
    setPadding(dp(20), dp(14), dp(20), dp(14))
    glassBg(26, tint = color, elevationDp = 3)
    setOnClickListener { onClick() }
}

fun Context.field(hint: String, value: String = "", type: Int = android.text.InputType.TYPE_CLASS_TEXT) = EditText(this).apply {
    this.hint = hint
    setText(value)
    inputType = type
    setTextColor(C.text)
    setHintTextColor(C.sub)
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
    background = rounded(C.surface, dp(16).toFloat())
    setPadding(dp(16), dp(14), dp(16), dp(14))
    isSingleLine = true
}

/** Header: round back button, avatar, title + subtitle. Add round action buttons to the returned bar. */
fun Activity.headerBar(title: String, subtitle: String? = null, back: Boolean = false, avatarFor: Pair<String, Long>? = null): Triple<LinearLayout, TextView, TextView> {
    val bar = hbox().apply { setBackgroundColor(C.header); setPadding(dp(14), dp(8), dp(14), dp(8)); minimumHeight = dp(64) }
    if (back) bar.addView(roundButton(R.drawable.ic_back) { finish() }.also { (it.layoutParams as LinearLayout.LayoutParams).rightMargin = dp(10) })
    else bar.addView(View(this), lp(dp(4), 1))
    if (avatarFor != null) {
        bar.addView(avatar(avatarFor.first, avatarFor.second, 42).also { (it.layoutParams as LinearLayout.LayoutParams).rightMargin = dp(12) })
    }
    val titles = vbox()
    val t = label(title, 18.5f, bold = true, lines = 1)
    val s = label(subtitle ?: "", 13f, C.sub, lines = 1).apply { visibility = if (subtitle.isNullOrEmpty()) View.GONE else View.VISIBLE }
    titles.addView(t); titles.addView(s)
    bar.addView(titles, lp(0, WRAP, 1f))
    return Triple(bar, t, s)
}

/** Gap between round header buttons. */
fun LinearLayout.addAction(v: View) {
    (v.layoutParams as? LinearLayout.LayoutParams)?.leftMargin = context.let { (it.resources.displayMetrics.density * 8).toInt() }
    addView(v)
}

fun TextView.setSub(s: String?) {
    text = s ?: ""
    visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
}

/** Pad the root for status/navigation bars and the keyboard (Android 15+ is always edge-to-edge). */
fun Activity.applyInsets(root: View, light: Boolean = !C.isDark) {
    window.decorView.setBackgroundColor(if (light) C.bg else Color.BLACK)
    if (Build.VERSION.SDK_INT >= 30) {
        val flags = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (light) flags else 0, flags)
    }
    if (Build.VERSION.SDK_INT >= 30) {
        root.setOnApplyWindowInsetsListener { v, insets ->
            val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
            v.setPadding(i.left, i.top, i.right, i.bottom)
            WindowInsets.CONSUMED
        }
    } else {
        root.fitsSystemWindows = true
    }
}

object Fmt {
    private fun cal(ts: Long) = Calendar.getInstance().apply { timeInMillis = ts }
    private fun sameDay(a: Long, b: Long) = cal(a).let { x -> cal(b).let { y -> x[Calendar.YEAR] == y[Calendar.YEAR] && x[Calendar.DAY_OF_YEAR] == y[Calendar.DAY_OF_YEAR] } }

    fun time(ts: Long): String = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ts))

    fun listTime(ts: Long): String {
        val now = System.currentTimeMillis()
        return when {
            sameDay(ts, now) -> time(ts)
            sameDay(ts, now - 86_400_000) -> "Yesterday"
            else -> SimpleDateFormat("dd/MM/yy", Locale.getDefault()).format(Date(ts))
        }
    }

    fun day(ts: Long): String {
        val now = System.currentTimeMillis()
        return when {
            sameDay(ts, now) -> "Today"
            sameDay(ts, now - 86_400_000) -> "Yesterday"
            else -> SimpleDateFormat("d MMMM yyyy", Locale.getDefault()).format(Date(ts))
        }
    }

    fun isSameDay(a: Long, b: Long) = sameDay(a, b)

    fun lastSeen(ts: Long) = if (sameDay(ts, System.currentTimeMillis())) "today at ${time(ts)}" else "${listTime(ts)} at ${time(ts)}"

    fun duration(sec: Int) = if (sec >= 3600) "%d:%02d:%02d".format(sec / 3600, sec / 60 % 60, sec % 60) else "%d:%02d".format(sec / 60, sec % 60)

    /** Call-log message text "video|ok|83" -> "Video call" / "Missed voice call". */
    fun callText(text: String, mine: Boolean): String {
        val p = text.split('|')
        val kind = if (p.getOrNull(0) == "voice") "Voice call" else "Video call"
        return when (p.getOrNull(1)) {
            "ok" -> kind
            else -> if (mine) kind else "Missed ${kind.lowercase()}"
        }
    }

    /** Second line of a call log entry: duration or what happened. */
    fun callSub(text: String): String {
        val p = text.split('|')
        return when (p.getOrNull(1)) {
            "ok" -> duration(p.getOrNull(2)?.toIntOrNull() ?: 0)
            "declined" -> "Declined"
            "busy" -> "Busy"
            "unavailable" -> "Unavailable"
            "no_answer" -> "No answer"
            else -> "Not answered"
        }
    }
}
