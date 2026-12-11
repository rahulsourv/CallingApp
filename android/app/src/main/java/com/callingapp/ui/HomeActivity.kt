package com.callingapp.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import com.callingapp.App
import com.callingapp.R
import com.callingapp.data.Conv
import com.callingapp.data.Msg
import com.callingapp.data.MsgStatus
import com.callingapp.data.Repo

/** Main screen: Chats, Calls and Profile tabs under a floating bottom bar. */
class HomeActivity : Activity() {

    private enum class Tab(val title: String, val icon: Int) { CHATS("Chats", R.drawable.ic_chat), CALLS("Calls", R.drawable.ic_call), PROFILE("Profile", R.drawable.ic_person) }
    private enum class Filter(val title: String) { ALL("All"), UNREAD("Unread"), GROUPS("Groups") }

    private val callBanner by lazy { CallBanner(this) }
    private val app = App.I
    private val repo get() = app.repo
    private var tab = Tab.CHATS
    private var filter = Filter.ALL
    private var query = ""
    private var allConvs = listOf<Conv>()
    private var convs = listOf<Conv>()
    private var calls = listOf<Msg>()

    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var meAvatar: FrameLayout
    private lateinit var chatsView: View
    private lateinit var callsView: View
    private lateinit var profileView: FrameLayout
    private lateinit var chatAdapter: BaseAdapter
    private lateinit var callAdapter: BaseAdapter
    private lateinit var chipRow: LinearLayout
    private lateinit var empty: TextView
    private lateinit var callsEmpty: TextView
    private lateinit var nav: LinearLayout
    private val listener = Repo.Listener { _, _ -> refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!repo.loggedIn || repo.needsProfile) { startActivity(Intent(this, LoginActivity::class.java)); finish(); return }

        val root = FrameLayout(this).apply { setBackgroundColor(C.bg) }
        val col = vbox()

        // top bar: my avatar · title · actions
        val top = FrameLayout(this).apply { setPadding(dp(16), dp(10), dp(16), dp(8)) }
        meAvatar = FrameLayout(this).apply { setOnClickListener { select(Tab.PROFILE) } }
        top.addView(meAvatar, FrameLayout.LayoutParams(dp(42), dp(42), Gravity.START or Gravity.CENTER_VERTICAL))
        val titles = vbox().apply { gravity = Gravity.CENTER }
        title = label("Chats", 19f, bold = true)
        status = label("", 12f, C.sub).apply { visibility = View.GONE }
        titles.addView(title, LinearLayout.LayoutParams(WRAP, WRAP).apply { gravity = Gravity.CENTER_HORIZONTAL })
        titles.addView(status, LinearLayout.LayoutParams(WRAP, WRAP).apply { gravity = Gravity.CENTER_HORIZONTAL })
        top.addView(titles, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
        val actions = hbox()
        actions.addView(roundButton(R.drawable.ic_group, iconDp = 20) { startActivity(Intent(this, NewChatActivity::class.java).putExtra("group", true)) })
        actions.addAction(roundButton(R.drawable.ic_add, fill = C.accent, tint = Color.WHITE, iconDp = 22) { startActivity(Intent(this, NewChatActivity::class.java)) })
        top.addView(actions, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.END or Gravity.CENTER_VERTICAL))
        col.addView(top)
        col.addView(callBanner.view, lp(MATCH, WRAP))

        val content = FrameLayout(this)
        chatsView = buildChats(); callsView = buildCalls(); profileView = FrameLayout(this)
        content.addView(chatsView); content.addView(callsView); content.addView(profileView)
        col.addView(content, lp(MATCH, 0, 1f))
        root.addView(col)

        nav = hbox().apply {
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xF21A1D22.toInt()); cornerRadius = dp(32).toFloat(); setStroke(dp(1), C.stroke)
            }
            elevation = dp(10).toFloat()
        }
        root.addView(nav, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(14) })

        applyInsets(root)
        setContentView(root)
        select(Tab.CHATS)
        askPermissions()
    }

    // ---------------------------------------------------------------- chats tab

    private fun buildChats(): View {
        val v = vbox()
        val search = hbox().apply {
            background = rounded(C.surface, dp(22).toFloat())
            setPadding(dp(14), 0, dp(10), 0)
        }
        search.addView(icon(R.drawable.ic_search, C.sub, 20))
        val field = EditText(this).apply {
            hint = "Search"; setHintTextColor(C.sub); setTextColor(C.text); textSize = 16f
            background = null; isSingleLine = true; setPadding(dp(10), dp(11), dp(4), dp(11))
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(e: Editable?) { query = e.toString().trim(); applyFilter() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            })
        }
        search.addView(field, lp(0, WRAP, 1f))
        v.addView(search, LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(dp(16), dp(4), dp(16), dp(10)) })

        chipRow = hbox().apply { setPadding(dp(16), 0, dp(16), dp(8)) }
        v.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chipRow) })

        val list = ListView(this).apply {
            divider = null; selector = ripple(null)
            clipToPadding = false; setPadding(dp(8), 0, dp(8), dp(100))
        }
        chatAdapter = object : BaseAdapter() {
            override fun getCount() = convs.size
            override fun getItem(p: Int) = convs[p]
            override fun getItemId(p: Int) = convs[p].id
            override fun getView(p: Int, convertView: View?, parent: ViewGroup?) = chatRow(convs[p])
        }
        list.adapter = chatAdapter
        list.setOnItemClickListener { _, _, p, _ -> startActivity(Intent(this, ChatActivity::class.java).putExtra("conv", convs[p].id)) }
        val frame = FrameLayout(this)
        frame.addView(list)
        empty = label("", 15f, C.sub).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.25f) }
        frame.addView(empty, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER).apply { bottomMargin = dp(60) })
        v.addView(frame, lp(MATCH, 0, 1f))
        return v
    }

    private fun renderChips() {
        chipRow.removeAllViews()
        val unread = allConvs.count { it.unread > 0 }
        for (f in Filter.entries) {
            val text = if (f == Filter.UNREAD && unread > 0) "${f.title}  $unread" else f.title
            chipRow.addView(chip(text, f == filter) { filter = f; renderChips(); applyFilter() },
                LinearLayout.LayoutParams(WRAP, WRAP).apply { rightMargin = dp(8) })
        }
    }

    private fun applyFilter() {
        convs = allConvs.filter { c ->
            when (filter) { Filter.ALL -> true; Filter.UNREAD -> c.unread > 0; Filter.GROUPS -> c.isGroup } &&
                (query.isEmpty() || repo.title(c).contains(query, ignoreCase = true))
        }
        chatAdapter.notifyDataSetChanged()
        empty.text = when {
            allConvs.isEmpty() -> "No chats yet\nTap + to start one"
            convs.isEmpty() -> "Nothing here"
            else -> ""
        }
        empty.visibility = if (convs.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun chatRow(c: Conv): View {
        val name = repo.title(c)
        val row = hbox().apply { setPadding(dp(10), dp(10), dp(10), dp(10)) }
        row.addView(avatar(name, if (c.isGroup) c.id else c.peer(repo.me), 54))
        val mid = vbox().apply { setPadding(dp(14), 0, 0, 0) }
        val top = hbox()
        top.addView(label(name, 16.5f, bold = true, lines = 1), lp(0, WRAP, 1f))
        if (c.lastTs > 0) top.addView(label(Fmt.listTime(c.lastTs), 12f, if (c.unread > 0) C.accentHi else C.sub))
        mid.addView(top)

        val bottom = hbox().apply { gravity = Gravity.TOP }
        val preview = SpannableStringBuilder()
        val typing = repo.typingText(c.id)
        val last = app.db.messages(c.id, 1).lastOrNull()
        if (typing != null) {
            preview.append(typing)
            preview.setSpan(ForegroundColorSpan(C.accentHi), 0, preview.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        } else if (c.lastText != null) {
            if (c.lastFrom == repo.me) {
                val st = last?.let { repo.statusFor(c, it) } ?: MsgStatus.SENT
                preview.append(ticks(st, dp(16))).append(" ")
            } else if (c.isGroup) preview.append(repo.name(c.lastFrom).substringBefore(' ')).append(": ")
            if (last?.kind == "call") {
                preview.append(iconSpan(if (c.lastText.startsWith("voice")) R.drawable.ic_call else R.drawable.ic_videocam, C.sub, dp(15))).append(" ")
                preview.append(Fmt.callText(c.lastText, c.lastFrom == repo.me))
            } else preview.append(c.lastText.replace('\n', ' '))
        }
        bottom.addView(label(preview, 14.5f, C.sub, lines = 2), lp(0, WRAP, 1f))
        if (c.unread > 0) bottom.addView(badge(c.unread), LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(10); topMargin = dp(2) })
        mid.addView(bottom, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(3) })
        row.addView(mid, lp(0, WRAP, 1f))
        return row
    }

    // ---------------------------------------------------------------- calls tab

    private fun buildCalls(): View {
        val frame = FrameLayout(this)
        val list = ListView(this).apply {
            divider = null; selector = ripple(null)
            clipToPadding = false; setPadding(dp(8), dp(4), dp(8), dp(100))
        }
        callAdapter = object : BaseAdapter() {
            override fun getCount() = calls.size
            override fun getItem(p: Int) = calls[p]
            override fun getItemId(p: Int) = calls[p].localId
            override fun getView(p: Int, convertView: View?, parent: ViewGroup?) = callRow(calls[p])
        }
        list.adapter = callAdapter
        list.setOnItemClickListener { _, _, p, _ -> startActivity(Intent(this, ChatActivity::class.java).putExtra("conv", calls[p].conv)) }
        frame.addView(list)
        callsEmpty = label("No calls yet\nCall someone from a chat", 15f, C.sub).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.25f) }
        frame.addView(callsEmpty, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER).apply { bottomMargin = dp(60) })
        return frame
    }

    private fun callRow(m: Msg): View {
        val conv = allConvs.firstOrNull { it.id == m.conv }
        val mine = m.from == repo.me
        val peer = conv?.let { if (it.isGroup) 0L else it.peer(repo.me) } ?: if (mine) 0L else m.from
        val name = conv?.let { repo.title(it) } ?: repo.name(m.from)
        val ok = m.text.contains("|ok|")
        val video = !m.text.startsWith("voice")
        val row = hbox().apply { setPadding(dp(10), dp(10), dp(10), dp(10)) }
        row.addView(avatar(name, if (peer != 0L) peer else m.conv, 50))
        val mid = vbox().apply { setPadding(dp(14), 0, dp(8), 0) }
        mid.addView(label(name, 16.5f, if (ok || mine) C.text else C.danger, bold = true, lines = 1))
        val sub = SpannableStringBuilder()
        sub.append(iconSpan(if (mine) R.drawable.ic_call_made else R.drawable.ic_call_missed, if (ok) C.ok else C.danger, dp(15))).append(" ")
        sub.append(if (ok) "${if (video) "Video" else "Voice"} · ${Fmt.callSub(m.text)}" else Fmt.callSub(m.text))
        sub.append("  ·  ").append(Fmt.listTime(m.ts))
        mid.addView(label(sub, 13.5f, C.sub, lines = 1), LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(3) })
        row.addView(mid, lp(0, WRAP, 1f))
        if (peer != 0L) row.addView(roundButton(if (video) R.drawable.ic_videocam else R.drawable.ic_call, sizeDp = 42, tint = C.accentHi) {
            app.calls.startCall(peer, video)
        })
        return row
    }

    // ---------------------------------------------------------------- profile tab

    private fun renderProfile() {
        profileView.removeAllViews()
        val col = vbox().apply { gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(16), dp(24), dp(16), dp(110)) }
        val name = app.prefs.displayName
        col.addView(avatar(name, repo.me, 104), LinearLayout.LayoutParams(dp(104), dp(104)))
        col.addView(label(name, 22f, bold = true), LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(14) })
        col.addView(label(app.prefs.username, 15f, C.sub), LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(4) })

        val card = vbox().apply { background = rounded(C.surface, dp(20).toFloat()) }
        fun item(res: Int, text: String, sub: String?, tint: Int = C.text, onClick: (() -> Unit)?) {
            val r = hbox().apply {
                setPadding(dp(16), dp(14), dp(16), dp(14))
                if (onClick != null) { background = ripple(null); setOnClickListener { onClick() } }
            }
            val ic = FrameLayout(this).apply { background = circle(C.surface2) }
            ic.addView(icon(res, tint, 20), FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            r.addView(ic, LinearLayout.LayoutParams(dp(40), dp(40)))
            val t = vbox().apply { setPadding(dp(14), 0, 0, 0) }
            t.addView(label(text, 16f, tint))
            if (sub != null) t.addView(label(sub, 13f, C.sub, lines = 1))
            r.addView(t, lp(0, WRAP, 1f))
            card.addView(r)
        }
        item(R.drawable.ic_edit, "Edit name", null) { startActivity(Intent(this, LoginActivity::class.java).putExtra("editName", true)) }
        item(R.drawable.ic_stats, "Quality lab", "Test camera, codec and network") { startActivity(Intent(this, LabActivity::class.java)) }
        item(R.drawable.ic_more, "Server", app.prefs.server, onClick = null)
        item(R.drawable.ic_logout, "Log out", null, C.danger) {
            repo.logout(); startActivity(Intent(this, LoginActivity::class.java)); finish()
        }
        col.addView(card, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(28) })
        profileView.addView(ScrollView(this).apply { addView(col) })
    }

    // ---------------------------------------------------------------- shell

    private fun select(t: Tab) {
        tab = t
        title.text = t.title
        chatsView.visibility = if (t == Tab.CHATS) View.VISIBLE else View.GONE
        callsView.visibility = if (t == Tab.CALLS) View.VISIBLE else View.GONE
        profileView.visibility = if (t == Tab.PROFILE) View.VISIBLE else View.GONE
        if (t == Tab.PROFILE) renderProfile()
        renderNav()
    }

    private fun renderNav() {
        nav.removeAllViews()
        val unread = allConvs.sumOf { it.unread }
        for (t in Tab.entries) {
            val on = t == tab
            val item = FrameLayout(this).apply {
                background = ripple(if (on) rounded(C.surface2, dp(26).toFloat()) else null)
                setOnClickListener { select(t) }
            }
            val inner = vbox().apply { gravity = Gravity.CENTER; setPadding(dp(20), dp(7), dp(20), dp(6)) }
            inner.addView(icon(t.icon, if (on) C.text else C.sub, 22), LinearLayout.LayoutParams(dp(22), dp(22)).apply { gravity = Gravity.CENTER_HORIZONTAL })
            inner.addView(label(t.title, 11f, if (on) C.text else C.sub), LinearLayout.LayoutParams(WRAP, WRAP).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(2) })
            item.addView(inner)
            if (t == Tab.CHATS && unread > 0) {
                item.addView(badge(unread).apply { textSize = 10f; minWidth = dp(18); minHeight = dp(18) },
                    FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END).apply { topMargin = dp(2); rightMargin = dp(10) })
            }
            nav.addView(item)
        }
    }

    private fun askPermissions() {
        val want = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) want += Manifest.permission.POST_NOTIFICATIONS
        val missing = want.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onResume() {
        super.onResume()
        callBanner.resume()
        repo.addListener(listener)
        refresh()
        if (tab == Tab.PROFILE) renderProfile()
    }

    override fun onPause() {
        super.onPause()
        callBanner.pause()
        repo.removeListener(listener)
    }

    private fun refresh() {
        allConvs = app.db.convs(repo.me)
        calls = app.db.calls()
        meAvatar.removeAllViews()
        meAvatar.addView(avatar(app.prefs.displayName, repo.me, 42))
        renderChips()
        applyFilter()
        callAdapter.notifyDataSetChanged()
        callsEmpty.visibility = if (calls.isEmpty()) View.VISIBLE else View.GONE
        renderNav()
        status.setSub(when (repo.conn) {
            Repo.Conn.ONLINE -> null
            Repo.Conn.CONNECTING -> "connecting…"
            Repo.Conn.OFFLINE -> "waiting for network…"
        })
    }
}
