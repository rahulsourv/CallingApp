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

/** Colours: "Midnight": near-black base, graphite surfaces, steel-blue accent. */
object C {
    const val bg = 0xFF060709.toInt()          // screen background
    const val surface = 0xFF15181C.toInt()     // cards, search, input, incoming bubbles
    const val surface2 = 0xFF22262C.toInt()    // round buttons, chips
    const val stroke = 0x1FFFFFFF               // hairline around round buttons
    const val panel = surface
    const val header = bg
    const val accent = 0xFF1F6E99.toInt()      // outgoing bubbles, primary buttons
    const val accentHi = 0xFF4FA3D6.toInt()    // accent text/icons on dark
    const val text = 0xFFF1F3F6.toInt()
    const val sub = 0xFF8B929C.toInt()
    const val bubbleOut = accent
    const val bubbleIn = 0xFF1C1F24.toInt()
    const val tickBlue = 0xFF9FD8FF.toInt()
    const val divider = 0xFF1A1D21.toInt()
    const val danger = 0xFFD62F45.toInt()
    const val ok = 0xFF3DBE7A.toInt()
    const val chip = surface2
    private val avatarColors = intArrayOf(0xFF3E7CB1.toInt(), 0xFF8E5BC4.toInt(), 0xFF3C9D8F.toInt(), 0xFFC97B4A.toInt(),
        0xFF5068C9.toInt(), 0xFFB5874A.toInt(), 0xFF4C9A5B.toInt(), 0xFF9A5E8C.toInt(), 0xFFC25A62.toInt(), 0xFF2F8FA8.toInt())
    fun avatar(id: Long) = avatarColors[(id % avatarColors.size).toInt().let { if (it < 0) -it else it }]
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

fun ripple(content: android.graphics.drawable.Drawable?) = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), content, null)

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
    background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, circle(Color.WHITE))
    layoutParams = LinearLayout.LayoutParams(dp(sizeDp) + pad * 2, dp(sizeDp) + pad * 2)
    setOnClickListener { onClick() }
}

/** Filled round button with a hairline ring (header actions, call controls). */
fun Context.roundButton(res: Int, sizeDp: Int = 44, fill: Int = C.surface2, tint: Int = C.text, iconDp: Int = 20, onClick: () -> Unit) =
    android.widget.FrameLayout(this).apply {
        background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), ringCircle(fill, C.stroke, dp(1)), null)
        addView(icon(res, tint, iconDp), android.widget.FrameLayout.LayoutParams(dp(iconDp), dp(iconDp), Gravity.CENTER))
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        setOnClickListener { onClick() }
    }

/** Filter chip ("All", "Unread", …). */
fun Context.chip(text: String, selected: Boolean, onClick: () -> Unit) = label(text, 14f, if (selected) android.graphics.Color.WHITE else C.text).apply {
    setPadding(dp(16), dp(7), dp(16), dp(7))
    background = ripple(rounded(if (selected) C.accent else C.surface2, dp(18).toFloat()))
    setOnClickListener { onClick() }
}

/** Unread counter bubble. */
fun Context.badge(n: Int) = label(if (n > 99) "99+" else n.toString(), 12f, android.graphics.Color.WHITE, bold = true).apply {
    gravity = Gravity.CENTER
    minWidth = dp(22); minHeight = dp(22)
    setPadding(dp(6), 0, dp(6), 0)
    background = rounded(C.accent, dp(11).toFloat())
}

/** Inline icon for text (message ticks, call log arrows). */
fun Context.iconSpan(res: Int, tint: Int, sizePx: Int): CharSequence {
    val d = getDrawable(res)!!.mutate()
    d.setTint(tint)
    d.setBounds(0, 0, sizePx, sizePx)
    return SpannableString(" ").apply { setSpan(ImageSpan(d, ImageSpan.ALIGN_BASELINE), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
}

/** Message status ticks. onAccent: drawn on a blue (outgoing) bubble. */
fun Context.ticks(status: Int, sizePx: Int, onAccent: Boolean = false): CharSequence {
    val dim = if (onAccent) 0x99FFFFFF.toInt() else C.sub
    return when (status) {
        MsgStatus.PENDING -> iconSpan(R.drawable.ic_clock, dim, sizePx)
        MsgStatus.SENT -> iconSpan(R.drawable.ic_check, dim, sizePx)
        MsgStatus.DELIVERED -> iconSpan(R.drawable.ic_done_all, dim, sizePx)
        else -> iconSpan(R.drawable.ic_done_all, if (onAccent) C.tickBlue else C.accentHi, sizePx)
    }
}

fun Context.pillButton(text: String, color: Int = C.accent, onClick: () -> Unit) = label(text, 15f, Color.WHITE, bold = true).apply {
    gravity = Gravity.CENTER
    setPadding(dp(20), dp(12), dp(20), dp(12))
    background = ripple(rounded(color, dp(24).toFloat()))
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
    val t = label(title, 18f, bold = true, lines = 1)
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
fun Activity.applyInsets(root: View) {
    window.decorView.setBackgroundColor(C.bg)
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
