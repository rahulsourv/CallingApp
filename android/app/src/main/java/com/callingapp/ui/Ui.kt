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

/** Colours: a dark, WhatsApp-like palette. */
object C {
    const val bg = 0xFF0B141A.toInt()
    const val panel = 0xFF1F2C34.toInt()
    const val header = 0xFF1F2C34.toInt()
    const val accent = 0xFF00A884.toInt()
    const val text = 0xFFE9EDEF.toInt()
    const val sub = 0xFF8696A0.toInt()
    const val bubbleOut = 0xFF005C4B.toInt()
    const val bubbleIn = 0xFF1F2C34.toInt()
    const val tickBlue = 0xFF53BDEB.toInt()
    const val divider = 0xFF222D34.toInt()
    const val danger = 0xFFF15C6D.toInt()
    const val chip = 0xFF182229.toInt()
    private val avatarColors = intArrayOf(0xFF6BCBEF.toInt(), 0xFFE542A3.toInt(), 0xFF91AB01.toInt(), 0xFFFFA97A.toInt(),
        0xFF1F7AEC.toInt(), 0xFFDFB610.toInt(), 0xFF029D00.toInt(), 0xFF8B7ADD.toInt(), 0xFFFE7C7F.toInt(), 0xFF00A0B2.toInt())
    fun avatar(id: Long) = avatarColors[(id % avatarColors.size).toInt().let { if (it < 0) -it else it }]
}

fun Context.dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

fun rounded(color: Int, radius: Float) = GradientDrawable().apply { setColor(color); cornerRadius = radius }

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

/** Inline icon for text (message ticks, call log arrows). */
fun Context.iconSpan(res: Int, tint: Int, sizePx: Int): CharSequence {
    val d = getDrawable(res)!!.mutate()
    d.setTint(tint)
    d.setBounds(0, 0, sizePx, sizePx)
    return SpannableString(" ").apply { setSpan(ImageSpan(d, ImageSpan.ALIGN_BASELINE), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
}

fun Context.ticks(status: Int, sizePx: Int): CharSequence = when (status) {
    MsgStatus.PENDING -> iconSpan(R.drawable.ic_clock, C.sub, sizePx)
    MsgStatus.SENT -> iconSpan(R.drawable.ic_check, C.sub, sizePx)
    MsgStatus.DELIVERED -> iconSpan(R.drawable.ic_done_all, C.sub, sizePx)
    else -> iconSpan(R.drawable.ic_done_all, C.tickBlue, sizePx)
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
    background = rounded(C.panel, dp(10).toFloat())
    setPadding(dp(14), dp(12), dp(14), dp(12))
    isSingleLine = true
}

/** Header bar like WhatsApp's. */
fun Activity.headerBar(title: String, subtitle: String? = null, back: Boolean = false, avatarFor: Pair<String, Long>? = null): Triple<LinearLayout, TextView, TextView> {
    val bar = hbox().apply { setBackgroundColor(C.header); setPadding(dp(4), dp(6), dp(4), dp(6)); minimumHeight = dp(60) }
    if (back) bar.addView(iconButton(R.drawable.ic_back) { finish() })
    else bar.addView(View(this), lp(dp(12), 1))
    if (avatarFor != null) {
        bar.addView(avatar(avatarFor.first, avatarFor.second, 38).also { (it.layoutParams as LinearLayout.LayoutParams).rightMargin = dp(10) })
    }
    val titles = vbox()
    val t = label(title, 19f, bold = true, lines = 1)
    val s = label(subtitle ?: "", 13f, C.sub, lines = 1).apply { visibility = if (subtitle.isNullOrEmpty()) View.GONE else View.VISIBLE }
    titles.addView(t); titles.addView(s)
    bar.addView(titles, lp(0, WRAP, 1f))
    return Triple(bar, t, s)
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
