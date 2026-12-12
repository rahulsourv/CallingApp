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

/**
 * Colours: soft sky blue and warm sand waves behind frosted white glass, deep navy text and a
 * strong blue for actions. Calls switch to the night version: navy with cream controls.
 */
object C {
    /** Dark theme on? Set from the Settings choice (System / Light / Dark) before each screen is built. */
    @Volatile var isDark = false
        private set

    /** Pick light or dark from the saved choice; "system" follows the phone's dark mode. */
    fun resolve(ctx: Context) {
        isDark = when (com.callingapp.App.I.prefs.theme) {
            "dark" -> true
            "light" -> false
            else -> (ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
        }
    }

    private fun pick(light: Int, dark: Int) = if (isDark) dark else light

    val bg get() = pick(0xFFE6EFF7.toInt(), 0xFF0B1530.toInt())        // fallback behind the wave wallpaper
    val chatBg get() = pick(0xFFFDF8EA.toInt(), 0xFF0E1A33.toInt())    // behind chat bubbles
    val surface get() = pick(0xB3FFFFFF.toInt(), 0x24FFFFFF)            // search pill, input, cards
    val surface2 get() = pick(0xD9FFFFFF.toInt(), 0x38FFFFFF)           // pressed / secondary fills
    const val stroke = 0x26FFFFFF                                       // hairline borders
    val panel get() = surface
    const val header = 0x00000000
    val accent get() = pick(0xFF1F4FD8.toInt(), 0xFF4A7CF0.toInt())   // action blue: Next, send, +
    const val onAccent = 0xFFFFFFFF.toInt()                             // text and icons on blue
    val accentHi get() = pick(0xFF1F4FD8.toInt(), 0xFF8DB2FF.toInt())  // blue text and icons
    val accentSoft get() = pick(0xFFCFE2F7.toInt(), 0x404A7CF0)        // selected chip
    val navy get() = pick(0xFF14254A.toInt(), 0xFFF2F5FB.toInt())      // titles, selected tab
    val text get() = pick(0xFF0E1526.toInt(), 0xFFEEF2F9.toInt())
    val sub get() = pick(0xFF6A7183.toInt(), 0xFF98A2B6.toInt())
    val icon get() = pick(0xFF1E3A6E.toInt(), 0xFFDCE4F2.toInt())
    val iconOff get() = pick(0xFF8A93A6.toInt(), 0xFF7D879C.toInt())   // unselected tab
    val bubbleOut get() = pick(0xFFD3E5FB.toInt(), 0xFF2A4A8C.toInt()) // my messages
    val bubbleIn get() = pick(0xFFFFFFFF.toInt(), 0xFF1B2745.toInt())
    val onBubble get() = text
    val tickBlue get() = pick(0xFF2E6FE0.toInt(), 0xFF8DB8FF.toInt())  // read ticks
    val badgeBlue get() = pick(0xFF2457C5.toInt(), 0xFF3F6FE6.toInt())
    val divider get() = pick(0x1F14254A, 0x1FFFFFFF)
    const val danger = 0xFFE5484D.toInt()                               // hang up, missed calls
    const val ok = 0xFF34C759.toInt()                                   // answer
    val chip get() = surface
    val ripple get() = pick(0x1A1F4FD8, 0x24FFFFFF)

    // night palette for call screens
    const val night = 0xFF0D1A36.toInt()
    const val nightGlass = 0x33FFFFFF
    const val cream = 0xFFF8F0DA.toInt()
    const val onCream = 0xFF14254A.toInt()
    const val gold = 0xFFE3B95C.toInt()
    const val sky = 0xFF5B8BD6.toInt()

    private val avatarColors = intArrayOf(0xFF7FA6DB.toInt(), 0xFFE2BC6E.toInt(), 0xFF6E93CC.toInt(), 0xFFD4AA62.toInt(),
        0xFF96B6DE.toInt(), 0xFFC79E5E.toInt(), 0xFF5E86C2.toInt(), 0xFFE6C88C.toInt(), 0xFF89A9D2.toInt(), 0xFFB99459.toInt())
    fun avatar(id: Long) = avatarColors[(id % avatarColors.size).toInt().let { if (it < 0) -it else it }]
}

/** SF Pro in four weights (400 regular … 700 bold) plus the display cut for big titles. */
fun Context.sf(weight: Int = 400): Typeface = resources.getFont(when {
    weight >= 700 -> R.font.sf_text_bold
    weight >= 600 -> R.font.sf_text_semibold
    weight >= 500 -> R.font.sf_text_medium
    else -> R.font.sf_text_regular
})

fun Context.sfDisplay(): Typeface = resources.getFont(R.font.sf_display_bold)

/** Wave wallpaper behind a screen: light for the app, dark for calls. */
fun View.wallpaper(dark: Boolean = C.isDark) {
    background = WallpaperDrawable(context, if (dark) R.drawable.bg_waves_dark else R.drawable.bg_waves_light)
}

/** Chat doodles: cream in light mode; in dark mode the same doodles turned into a deep-navy pattern. */
fun Context.chatWallpaper(): android.graphics.drawable.Drawable = WallpaperDrawable(this, R.drawable.bg_chat_doodle).apply {
    if (C.isDark) colorFilter = android.graphics.ColorMatrixColorFilter(floatArrayOf(
        -1f, 0f, 0f, 0f, 267f,
        0f, -1f, 0f, 0f, 274f,
        0f, 0f, -1f, 0f, 285f,
        0f, 0f, 0f, 1f, 0f))
}

/** Draws a picture centre-cropped to the view (BitmapDrawable would stretch it). */
class WallpaperDrawable(ctx: Context, res: Int) : android.graphics.drawable.Drawable() {
    private val bmp = cache.getOrPut(res) { android.graphics.BitmapFactory.decodeResource(ctx.resources, res) }
    companion object { private val cache = HashMap<Int, android.graphics.Bitmap>() } // shared by every screen
    private val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
    private val m = android.graphics.Matrix()

    override fun onBoundsChange(b: android.graphics.Rect) {
        val s = maxOf(b.width() / bmp.width.toFloat(), b.height() / bmp.height.toFloat())
        m.setScale(s, s)
        m.postTranslate(b.left + (b.width() - bmp.width * s) / 2f, b.top + (b.height() - bmp.height * s) / 2f)
    }

    override fun draw(c: android.graphics.Canvas) = c.drawBitmap(bmp, m, paint)
    override fun setAlpha(a: Int) { paint.alpha = a }
    override fun setColorFilter(cf: android.graphics.ColorFilter?) { paint.colorFilter = cf }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = android.graphics.PixelFormat.OPAQUE
}

/**
 * Liquid-glass look for buttons and small surfaces: a translucent fill that is brighter at the top,
 * a bright inner rim (light catching the edge) and a faint outer hairline. Pair with elevation for
 * the soft floating shadow. dark = on video / dark backgrounds.
 */
fun glass(radius: Float, darkGlass: Boolean = false, tint: Int? = null): android.graphics.drawable.Drawable =
    LiquidGlass(radius, darkGlass || C.isDark, tint)

/**
 * Frosted surface: a soft translucent fill and one fine hairline edge. No bright rims or shine,
 * so it stays calm on the black theme. Tinted (yellow / red) buttons are flat colour.
 */
class LiquidGlass(private val radius: Float, private val dark: Boolean, private val tint: Int?) : android.graphics.drawable.Drawable() {
    private val fill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val edge = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { style = android.graphics.Paint.Style.STROKE }
    private val r = android.graphics.RectF()

    override fun onBoundsChange(b: android.graphics.Rect) {
        r.set(b)
        fill.shader = null
        fill.color = tint ?: if (dark) 0xB3101C3A.toInt() else 0xB8FFFFFF.toInt() // smoked navy / frosted white
        edge.strokeWidth = 1f
        edge.color = if (tint != null) 0x00000000 else if (dark) 0x1FFFFFFF else 0x99FFFFFF.toInt()
    }

    override fun draw(c: android.graphics.Canvas) {
        val rad = minOf(radius, r.height() / 2)
        c.drawRoundRect(r, rad, rad, fill)
        if (edge.color != 0) c.drawRoundRect(r.left + 0.5f, r.top + 0.5f, r.right - 0.5f, r.bottom - 0.5f, rad, rad, edge)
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
    background = RippleDrawable(ColorStateList.valueOf(if (tint != null || !dark) 0x22000000 else 0x33FFFFFF), glass(radiusDp * d, dark, tint), mask)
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

fun Context.label(s: CharSequence = "", sp: Float = 15f, color: Int = C.text, bold: Boolean = false, lines: Int = 0,
                  weight: Int = if (bold) 600 else 400) = TextView(this).apply {
    text = s
    setTextColor(color)
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
    typeface = sf(weight)
    if (lines > 0) { maxLines = lines; ellipsize = TextUtils.TruncateAt.END }
}

/** Big bold title ("Chats", "Enter your phone number"). */
fun Context.bigTitle(s: String, sp: Float = 34f, color: Int = C.navy) = label(s, sp, color).apply {
    typeface = sfDisplay(); letterSpacing = -0.01f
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
    typeface = sf(600)
    val base = C.avatar(id)
    background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(lighten(base, 0.25f), base)).apply {
        shape = GradientDrawable.OVAL
        if (sizeDp >= 40) setStroke(dp(2), 0xD9FFFFFF.toInt()) // soft white ring, like a photo frame
    }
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

/** Filter chip ("All", "Unread", …): pale blue when selected, frosted glass otherwise. */
fun Context.chip(text: String, selected: Boolean, onClick: () -> Unit) = label(text, 16f, if (selected) C.navy else C.sub, weight = 500).apply {
    setPadding(dp(18), dp(8), dp(18), dp(8))
    if (selected) { background = ripple(rounded(C.accentSoft, dp(20).toFloat())); elevation = 0f }
    else glassBg(20, elevationDp = 0)
    setOnClickListener { onClick() }
}

/** Unread counter bubble. */
fun Context.badge(n: Int) = label(if (n > 99) "99+" else n.toString(), 13f, Color.WHITE, bold = true).apply {
    gravity = Gravity.CENTER
    minWidth = dp(24); minHeight = dp(24)
    setPadding(dp(7), 0, dp(7), 0)
    background = rounded(C.badgeBlue, dp(12).toFloat())
}

/** Inline icon for text (message ticks, call log arrows). */
fun Context.iconSpan(res: Int, tint: Int, sizePx: Int): CharSequence {
    val d = getDrawable(res)!!.mutate()
    d.setTint(tint)
    d.setBounds(0, 0, sizePx, sizePx)
    return SpannableString(" ").apply { setSpan(ImageSpan(d, ImageSpan.ALIGN_BASELINE), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
}

/** Message status ticks (grey, blue once read). */
fun Context.ticks(status: Int, sizePx: Int, @Suppress("UNUSED_PARAMETER") onAccent: Boolean = false): CharSequence = when (status) {
    MsgStatus.PENDING -> iconSpan(R.drawable.ic_clock, C.sub, sizePx)
    MsgStatus.SENT -> iconSpan(R.drawable.ic_check, C.sub, sizePx)
    MsgStatus.DELIVERED -> iconSpan(R.drawable.ic_done_all, C.sub, sizePx)
    else -> iconSpan(R.drawable.ic_done_all, C.tickBlue, sizePx)
}

/** Big rounded action button ("Next"): solid blue by default, frosted glass for secondary ones. */
fun Context.pillButton(text: String, color: Int = C.accent, onClick: () -> Unit) =
    label(text, 18f, if (color == C.accent || color == C.danger) C.onAccent else C.navy, weight = 600).apply {
        gravity = Gravity.CENTER
        setPadding(dp(20), dp(16), dp(20), dp(16))
        if (color == C.surface2 || color == C.surface) glassBg(22, elevationDp = 0) else glassBg(22, tint = color, elevationDp = 2)
        setOnClickListener { onClick() }
    }

fun Context.field(hint: String, value: String = "", type: Int = android.text.InputType.TYPE_CLASS_TEXT) = EditText(this).apply {
    this.hint = hint
    setText(value)
    inputType = type
    setTextColor(C.text)
    setHintTextColor(C.sub)
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
    typeface = sf(400)
    background = glass(dp(18).toFloat())
    setPadding(dp(20), dp(17), dp(20), dp(17))
    isSingleLine = true
}

/** Plain chevron back button (no circle), navy on light screens. */
fun Context.backChevron(tint: Int = C.navy, onClick: () -> Unit) = ImageView(this).apply {
    setImageResource(R.drawable.ic_chevron_left)
    imageTintList = ColorStateList.valueOf(tint)
    scaleType = ImageView.ScaleType.FIT_CENTER
    setPadding(dp(8), dp(8), dp(8), dp(8))
    background = RippleDrawable(ColorStateList.valueOf(C.ripple), null, circle(Color.WHITE))
    layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
    contentDescription = "Back"
    setOnClickListener { onClick() }
}

/** Header: chevron back, avatar, title + subtitle. Add plain icon actions to the returned bar. */
fun Activity.headerBar(title: String, subtitle: String? = null, back: Boolean = false, avatarFor: Pair<String, Long>? = null): Triple<LinearLayout, TextView, TextView> {
    val bar = hbox().apply { setBackgroundColor(C.header); setPadding(dp(8), dp(6), dp(12), dp(8)); minimumHeight = dp(64) }
    if (back) bar.addView(backChevron { finish() }.also { (it.layoutParams as LinearLayout.LayoutParams).rightMargin = dp(8) })
    else bar.addView(View(this), lp(dp(8), 1))
    if (avatarFor != null) {
        bar.addView(avatar(avatarFor.first, avatarFor.second, 44).also { (it.layoutParams as LinearLayout.LayoutParams).rightMargin = dp(12) })
    }
    val titles = vbox()
    val t = label(title, 19f, C.navy, weight = 600, lines = 1)
    val s = label(subtitle ?: "", 14f, C.sub, lines = 1).apply { visibility = if (subtitle.isNullOrEmpty()) View.GONE else View.VISIBLE }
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
