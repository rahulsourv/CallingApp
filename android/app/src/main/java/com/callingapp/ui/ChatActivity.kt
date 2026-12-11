package com.callingapp.ui

import android.app.Activity
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import com.callingapp.App
import com.callingapp.data.Conv
import com.callingapp.data.Msg
import com.callingapp.data.MsgStatus
import com.callingapp.data.Repo

/** One conversation: bubbles with ticks, typing indicator, presence, and call buttons. */
class ChatActivity : Activity() {

    private sealed class Item {
        data class Day(val text: String) : Item()
        data class M(val m: Msg) : Item()
    }

    private val callBanner by lazy { CallBanner(this) }
    private val app = App.I
    private val repo get() = app.repo
    private var convId = 0L
    private var conv: Conv? = null
    private var items = listOf<Item>()
    private var animateFrom = Int.MAX_VALUE // rows at or after this index fly in (new messages)
    private var loadedOnce = false
    private var readFloor = 0L
    private var deliveredFloor = 0L
    private lateinit var adapter: BaseAdapter
    private lateinit var list: ListView
    private lateinit var title: TextView
    private lateinit var subtitle: TextView

    private val listener = Repo.Listener { kind, c ->
        when (kind) {
            "presence", "conn", "users" -> updateHeader()
            "typing" -> if (c == convId) updateHeader()
            "read" -> Unit // my own read marker: nothing visible changes here
            else -> if (c == 0L || c == convId) refresh()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        convId = intent.getLongExtra("conv", 0)
        conv = app.db.conv(repo.me, convId)
        val c = conv ?: run { finish(); return }

        val col = android.widget.FrameLayout(this).apply { setBackgroundColor(C.chatBg) }
        val name = repo.title(c)
        val (bar, t, s) = headerBar(name, null, back = true, avatarFor = name to (if (c.isGroup) c.id else c.peer(repo.me)))
        title = t; subtitle = s
        if (!c.isGroup) {
            bar.addAction(roundButton(com.callingapp.R.drawable.ic_videocam) { app.calls.startCall(c.peer(repo.me), video = true) })
            bar.addAction(roundButton(com.callingapp.R.drawable.ic_call, iconDp = 19) { app.calls.startCall(c.peer(repo.me), video = false) })
        }
        bar.background = null
        val top = vbox()

        list = ListView(this).apply {
            divider = null
            transcriptMode = AbsListView.TRANSCRIPT_MODE_NORMAL
            isStackFromBottom = true
            setPadding(dp(10), dp(4), dp(10), dp(8))
            clipToPadding = false
            selector = android.graphics.drawable.ColorDrawable(0)
            staggerLayout(dy = 30f)
            layoutAnimation.delay = 0.04f
        }
        adapter = object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(p: Int) = items[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, convertView: View?, parent: ViewGroup?): View = when (val it = items[p]) {
                is Item.Day -> dayChip(it.text)
                is Item.M -> bubble(it.m).also { v ->
                    // a new message springs up: back.out, from the side it belongs to
                    if (p >= animateFrom) v.from(y = 40f, x = if (it.m.from == repo.me) 24f else -24f, scale = 0.86f, duration = 620, ease = Ease.backOut)
                }
            }
        }
        list.adapter = adapter
        col.addView(list, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        // header floats over the messages as a glass bar: messages blur through it while scrolling
        val head = GlassView(this).apply { source = list; elevation = 0f; addView(bar) }
        top.addView(head, lp(MATCH, WRAP))
        top.addView(callBanner.view, lp(MATCH, WRAP))

        // input bar
        val inputRow = hbox().apply { setPadding(dp(12), dp(6), dp(12), dp(12)); clipChildren = false; clipToPadding = false }
        val input = EditText(this).apply {
            hint = "Type a message…"
            setTextColor(C.text); setHintTextColor(C.sub)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            background = null
            setPadding(dp(20), dp(13), dp(20), dp(13))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 5
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(e: Editable?) { if (!e.isNullOrEmpty()) repo.sendTyping(convId) }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        })
        val send = android.widget.FrameLayout(this).apply {
            glassBg(25, tint = C.accent, elevationDp = 4)
            addView(icon(com.callingapp.R.drawable.ic_send, C.onAccent, 22),
                android.widget.FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER).apply { leftMargin = dp(3) })
            setOnClickListener {
                val text = input.text.toString().trim()
                if (text.isNotEmpty()) {
                    repo.sendMessage(convId, text)
                    input.setText("")
                }
            }
        }
        val pill = GlassView(this).apply { source = list; radius = dp(25).toFloat(); elevation = dp(4).toFloat(); addView(input) }
        inputRow.addView(pill, lp(0, WRAP, 1f))
        inputRow.addView(send, LinearLayout.LayoutParams(dp(50), dp(50)).apply { leftMargin = dp(8) })
        col.addView(top, android.widget.FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))
        col.addView(inputRow, android.widget.FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
        // keep the newest message clear of the floating bars
        val pad = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val t = top.height + dp(4); val b = inputRow.height + dp(4)
            if (list.paddingTop != t || list.paddingBottom != b) list.post { list.setPadding(dp(10), t, dp(10), b) }
        }
        top.addOnLayoutChangeListener(pad); inputRow.addOnLayoutChangeListener(pad)

        applyInsets(col)
        setContentView(col)
        top.from(y = -30f, alpha = 0f, duration = 700, ease = Ease.expoOut)
        inputRow.from(y = 40f, alpha = 0f, duration = 800, delay = 120, ease = Ease.expoOut)
    }

    override fun onResume() {
        super.onResume()
        callBanner.resume()
        repo.activeConv = convId
        repo.addListener(listener)
        refresh()
        updateHeader()
        repo.markRead(convId)
        app.notifier.let { (getSystemService(android.app.NotificationManager::class.java)).cancel(convId.toInt()) }
    }

    override fun onPause() {
        super.onPause()
        callBanner.pause()
        if (repo.activeConv == convId) repo.activeConv = 0
        repo.removeListener(listener)
    }

    private fun refresh() {
        val c = app.db.conv(repo.me, convId) ?: return
        conv = c
        val others = c.members.filter { it != repo.me }
        readFloor = app.db.receiptFloor(convId, others, "read")
        deliveredFloor = app.db.receiptFloor(convId, others, "delivered")
        val msgs = app.db.messages(convId)
        val out = ArrayList<Item>(msgs.size + 8)
        var lastTs = 0L
        for (m in msgs) {
            if (lastTs == 0L || !Fmt.isSameDay(lastTs, m.ts)) out += Item.Day(Fmt.day(m.ts))
            lastTs = m.ts
            out += Item.M(m)
        }
        animateFrom = if (loadedOnce && out.size > items.size) items.size else Int.MAX_VALUE
        loadedOnce = true
        items = out
        adapter.notifyDataSetChanged()
        list.post { animateFrom = Int.MAX_VALUE }
    }

    private fun updateHeader() {
        val c = conv ?: return
        title.text = repo.title(c)
        val typing = repo.typingText(convId)
        subtitle.setSub(when {
            typing != null -> if (c.isGroup) typing else "typing…"
            repo.conn != Repo.Conn.ONLINE -> "connecting…"
            c.isGroup -> c.members.joinToString(", ") { if (it == repo.me) "You" else repo.name(it) }
            else -> repo.presenceText(c.peer(repo.me)).ifEmpty { null }
        })
    }

    private fun dayChip(text: String): View {
        val wrap = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(0, dp(14), 0, dp(8)) }
        wrap.addView(label(text, 12.5f, C.icon, bold = true).apply { setPadding(dp(12), dp(5), dp(12), dp(5)); glassBg(12, elevationDp = 1) })
        return wrap
    }

    private fun status(m: Msg): Int = when {
        m.from != repo.me || m.status == MsgStatus.PENDING -> m.status
        m.id in 1..readFloor -> MsgStatus.READ
        m.id in 1..deliveredFloor -> MsgStatus.DELIVERED
        else -> MsgStatus.SENT
    }

    private fun bubble(m: Msg): View {
        val mine = m.from == repo.me
        val c = conv!!
        if (m.kind == "call") {
            val wrap = android.widget.FrameLayout(this).apply { setPadding(if (mine) dp(56) else 0, dp(3), if (mine) 0 else dp(56), dp(3)) }
            val ok = m.text.contains("|ok|")
            val video = !m.text.startsWith("voice")
            val chip = hbox().apply {
                background = ripple(bubbleShape(if (mine) C.bubbleOut else C.bubbleIn, mine, dp(18).toFloat(), dp(4).toFloat()))
                setPadding(dp(12), dp(10), dp(16), dp(10))
                elevation = dp(1).toFloat()
                if (!c.isGroup) setOnClickListener { app.calls.startCall(c.peer(repo.me), video) }
            }
            val circleBg = android.widget.FrameLayout(this).apply { background = circle(if (mine) 0x26000000 else C.surface) }
            circleBg.addView(icon(if (video) com.callingapp.R.drawable.ic_videocam else com.callingapp.R.drawable.ic_call, if (mine) C.onAccent else C.accentHi, 20),
                android.widget.FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            chip.addView(circleBg, LinearLayout.LayoutParams(dp(40), dp(40)))
            val txt = vbox().apply { setPadding(dp(12), 0, dp(4), 0) }
            txt.addView(label(Fmt.callText(m.text, mine), 15.5f, if (mine) C.onAccent else C.text, bold = true), LinearLayout.LayoutParams(WRAP, WRAP))
            val sub = SpannableStringBuilder()
            sub.append(iconSpan(if (mine) com.callingapp.R.drawable.ic_call_made else com.callingapp.R.drawable.ic_call_missed,
                if (!ok) C.danger else if (mine) C.onAccent else C.accentHi, dp(14))).append(" ")
            sub.append(Fmt.callSub(m.text) + "  " + Fmt.time(m.ts))
            txt.addView(label(sub, 12.5f, if (mine) 0x99000000.toInt() else C.sub), LinearLayout.LayoutParams(WRAP, WRAP))
            chip.addView(txt, LinearLayout.LayoutParams(WRAP, WRAP))
            wrap.addView(chip, android.widget.FrameLayout.LayoutParams(WRAP, WRAP, if (mine) Gravity.END else Gravity.START))
            return wrap
        }
        val row = android.widget.FrameLayout(this).apply {
            setPadding(if (mine) dp(56) else 0, dp(3), if (mine) 0 else dp(56), dp(3))
        }
        val b = vbox().apply {
            background = bubbleShape(if (mine) C.bubbleOut else C.bubbleIn, mine, dp(18).toFloat(), dp(4).toFloat())
            setPadding(dp(14), dp(8), dp(12), dp(6))
            elevation = dp(1).toFloat()
        }
        if (c.isGroup && !mine) b.addView(label(repo.name(m.from), 13f, C.avatar(m.from), bold = true), LinearLayout.LayoutParams(WRAP, WRAP))
        b.addView(label(m.text, 16f, if (mine) C.onAccent else C.text).apply { maxWidth = (resources.displayMetrics.widthPixels * 0.74).toInt() }, LinearLayout.LayoutParams(WRAP, WRAP))
        val meta = SpannableStringBuilder(Fmt.time(m.ts))
        meta.setSpan(ForegroundColorSpan(if (mine) 0x99000000.toInt() else C.sub), 0, meta.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (mine) {
            val st = status(m)
            meta.append("  ").append(ticks(st, dp(16), onAccent = true))
        }
        b.addView(label(meta, 11.5f).apply { gravity = Gravity.END }, LinearLayout.LayoutParams(WRAP, WRAP).apply { gravity = Gravity.END })
        row.addView(b, android.widget.FrameLayout.LayoutParams(WRAP, WRAP, if (mine) Gravity.END else Gravity.START))
        b.setOnLongClickListener {
            (getSystemService(android.content.ClipboardManager::class.java))
                .setPrimaryClip(android.content.ClipData.newPlainText("message", m.text))
            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show(); true
        }
        return row
    }
}
