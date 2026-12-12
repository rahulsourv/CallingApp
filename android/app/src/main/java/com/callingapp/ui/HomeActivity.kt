package com.callingapp.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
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
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import com.callingapp.App
import com.callingapp.R
import com.callingapp.data.Conv
import com.callingapp.data.Msg
import com.callingapp.data.MsgStatus
import com.callingapp.data.Repo

/**
 * Main screen on the wave wallpaper: a large "Chats" title, frosted search and filter chips,
 * airy rows with hairline dividers, and a frosted tab bar along the bottom (Calls · Chats · Settings).
 */
class HomeActivity : Activity() {

    private enum class Tab(val title: String, val icon: Int) {
        CALLS("Calls", R.drawable.ic_phone_outline), CHATS("Chats", R.drawable.ic_chats_outline), PROFILE("Settings", R.drawable.ic_settings_outline)
    }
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
    private lateinit var chatsView: View
    private lateinit var callsView: View
    private lateinit var profileView: FrameLayout
    private lateinit var chatAdapter: BaseAdapter
    private lateinit var callAdapter: BaseAdapter
    private lateinit var chipRow: LinearLayout
    private lateinit var empty: TextView
    private lateinit var callsEmpty: TextView
    private lateinit var nav: LinearLayout
    private lateinit var topBar: ViewGroup
    private lateinit var glassNav: View
    private lateinit var newChat: View
    private lateinit var groupBtn: View
    private val listener = Repo.Listener { _, _ -> refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!repo.loggedIn || repo.needsProfile) { startActivity(Intent(this, LoginActivity::class.java)); finish(); return }
        App.I.fetchPushToken()

        val root = FrameLayout(this).apply { wallpaper() }
        val col = vbox()

        // top row: ••• menu on the left, new group + blue "+" on the right
        val top = hbox().apply { setPadding(dp(8), dp(6), dp(16), 0) }
        val more = iconButton(R.drawable.ic_dots, C.navy, 26) {}.apply { contentDescription = "More" }
        more.setOnClickListener { showMenu(more) }
        top.addView(more)
        top.addView(View(this), lp(0, 1, 1f))
        groupBtn = iconButton(R.drawable.ic_group, C.navy, 26) { startActivity(Intent(this, NewChatActivity::class.java).putExtra("group", true)) }
            .apply { contentDescription = "New group" }
        top.addView(groupBtn)
        newChat = FrameLayout(this).apply {
            glassBg(23, tint = C.accent, elevationDp = 3)
            contentDescription = "New chat"
            addView(icon(R.drawable.ic_add, C.onAccent, 26), FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
            setOnClickListener { startActivity(Intent(this@HomeActivity, NewChatActivity::class.java)) }
        }
        top.addView(newChat, LinearLayout.LayoutParams(dp(46), dp(46)).apply { leftMargin = dp(10) })
        col.addView(top)
        topBar = top

        title = bigTitle("Chats", 38f)
        status = label("", 13.5f, C.sub).apply { visibility = View.GONE }
        col.addView(title, lp(MATCH, WRAP).apply { setMargins(dp(20), dp(10), dp(20), 0) })
        col.addView(status, lp(MATCH, WRAP).apply { setMargins(dp(21), 0, dp(20), 0) })
        col.addView(callBanner.view, lp(MATCH, WRAP).apply { topMargin = dp(8) })

        val content = FrameLayout(this)
        chatsView = buildChats(); callsView = buildCalls(); profileView = FrameLayout(this)
        content.addView(chatsView); content.addView(callsView); content.addView(profileView)
        col.addView(content, lp(MATCH, 0, 1f))
        root.addView(col)

        // frosted tab bar along the bottom: blurs whatever scrolls underneath it
        nav = hbox().apply { setPadding(dp(8), dp(8), dp(8), dp(6)) }
        glassNav = GlassView(this).apply { source = col; backdrop = 0; radius = 0f; elevation = 0f; addView(nav, FrameLayout.LayoutParams(MATCH, WRAP)) }
        root.addView(glassNav, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))

        applyInsets(root)
        setContentView(root)
        select(intent.getStringExtra("tab")?.let { t -> Tab.entries.firstOrNull { it.name == t } } ?: Tab.CHATS)
        intent.removeExtra("tab")
        askPermissions()
        intro()
    }

    /** Opening timeline: top row and title drop in, search and chips rise, then the tab bar slides up. */
    private fun intro() {
        window.decorView.post {
            stagger((0 until topBar.childCount).map { topBar.getChildAt(it) }, each = 60, y = -12f)
            title.from(y = 18f, alpha = 0f, duration = 700, delay = 80, ease = Ease.expoOut)
            val chats = chatsView as ViewGroup
            stagger((0 until chats.childCount - 1).map { chats.getChildAt(it) }, each = 80, y = 20f, delay = 140)
            chipRow.staggerChildren(each = 60, y = 14f, delay = 240)
            glassNav.from(y = 50f, alpha = 0f, duration = 800, delay = 260, ease = Ease.expoOut)
            newChat.popIn(delay = 420)
        }
    }

    private fun showMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, "New group")
            menu.add(0, 2, 1, "Quality lab")
            menu.add(0, 3, 2, "Settings")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> startActivity(Intent(this@HomeActivity, NewChatActivity::class.java).putExtra("group", true))
                    2 -> startActivity(Intent(this@HomeActivity, LabActivity::class.java))
                    3 -> select(Tab.PROFILE)
                }
                true
            }
            show()
        }
    }

    // ---------------------------------------------------------------- chats tab

    private fun buildChats(): View {
        val v = vbox()
        val search = hbox().apply {
            background = glass(dp(14).toFloat())
            setPadding(dp(14), 0, dp(10), 0)
        }
        search.addView(icon(R.drawable.ic_search, C.sub, 22))
        val field = EditText(this).apply {
            hint = "Search"; setHintTextColor(C.sub); setTextColor(C.text); textSize = 18f; typeface = sf(400)
            background = null; isSingleLine = true; setPadding(dp(10), dp(11), dp(4), dp(11))
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(e: Editable?) { query = e.toString().trim(); applyFilter() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            })
        }
        search.addView(field, lp(0, WRAP, 1f))
        v.addView(search, LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(dp(18), dp(14), dp(18), dp(12)) })

        chipRow = hbox().apply { setPadding(dp(18), dp(2), dp(18), dp(6)); clipToPadding = false }
        v.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chipRow) })

        val list = ListView(this).apply {
            divider = null; selector = ripple(null)
            clipToPadding = false; setPadding(0, dp(4), 0, dp(96))
            staggerLayout(dy = 34f)
        }
        chatAdapter = object : BaseAdapter() {
            override fun getCount() = convs.size
            override fun getItem(p: Int) = convs[p]
            override fun getItemId(p: Int) = convs[p].id
            override fun getView(p: Int, convertView: View?, parent: ViewGroup?) = chatRow(convs[p], p == convs.size - 1)
        }
        list.adapter = chatAdapter
        list.setOnItemClickListener { _, _, p, _ -> startActivity(Intent(this, ChatActivity::class.java).putExtra("conv", convs[p].id)) }
        val frame = FrameLayout(this)
        frame.addView(list)
        empty = label("", 16f, C.sub).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.25f) }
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
                LinearLayout.LayoutParams(WRAP, WRAP).apply { rightMargin = dp(10) })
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

    /** Row shell: avatar on the left, text block on the right with a hairline under the text only. */
    private fun row(avatarView: View, last: Boolean, fill: LinearLayout.() -> Unit): View {
        val row = hbox().apply { setPadding(dp(18), 0, 0, 0) }
        row.addView(avatarView, LinearLayout.LayoutParams(dp(60), dp(60)).apply { topMargin = dp(12); bottomMargin = dp(12) })
        val right = vbox()
        val body = vbox().apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(18), 0); fill() }
        right.addView(body, lp(MATCH, 0, 1f))
        if (!last) right.addView(View(this).apply { setBackgroundColor(C.divider) }, LinearLayout.LayoutParams(MATCH, 1).apply { leftMargin = dp(14) })
        row.addView(right, LinearLayout.LayoutParams(0, dp(84), 1f))
        return row
    }

    private fun chatRow(c: Conv, last: Boolean): View {
        val name = repo.title(c)
        return row(avatar(name, if (c.isGroup) c.id else c.peer(repo.me), 60), last) {
            val top = hbox()
            top.addView(label(name, 18f, C.text, weight = 600, lines = 1), lp(0, WRAP, 1f))
            if (c.lastTs > 0) top.addView(label(Fmt.listTime(c.lastTs), 15f, if (c.unread > 0) C.badgeBlue else C.sub).apply { setPadding(dp(8), 0, 0, 0) })
            addView(top)

            val bottom = hbox()
            val preview = SpannableStringBuilder()
            val typing = repo.typingText(c.id)
            val lastMsg = app.db.messages(c.id, 1).lastOrNull()
            if (typing != null) {
                preview.append(typing)
                preview.setSpan(ForegroundColorSpan(C.accentHi), 0, preview.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            } else if (c.lastText != null) {
                if (c.lastFrom == repo.me) {
                    val st = lastMsg?.let { repo.statusFor(c, it) } ?: MsgStatus.SENT
                    preview.append(ticks(st, dp(17))).append(" ")
                } else if (c.isGroup) preview.append(repo.name(c.lastFrom).substringBefore(' ')).append(": ")
                if (lastMsg?.kind == "call") {
                    preview.append(iconSpan(if (c.lastText.startsWith("voice")) R.drawable.ic_call else R.drawable.ic_videocam, C.sub, dp(16))).append(" ")
                    preview.append(Fmt.callText(c.lastText, c.lastFrom == repo.me))
                } else preview.append(c.lastText.replace('\n', ' '))
            }
            bottom.addView(label(preview, 16f, C.sub, lines = 1), lp(0, WRAP, 1f))
            if (c.unread > 0) bottom.addView(badge(c.unread), LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(10) })
            addView(bottom, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(3) })
        }
    }

    // ---------------------------------------------------------------- calls tab

    private fun buildCalls(): View {
        val frame = FrameLayout(this)
        val list = ListView(this).apply {
            divider = null; selector = ripple(null)
            clipToPadding = false; setPadding(0, dp(8), 0, dp(96))
        }
        callAdapter = object : BaseAdapter() {
            override fun getCount() = calls.size
            override fun getItem(p: Int) = calls[p]
            override fun getItemId(p: Int) = calls[p].localId
            override fun getView(p: Int, convertView: View?, parent: ViewGroup?) = callRow(calls[p], p == calls.size - 1)
        }
        list.adapter = callAdapter
        list.setOnItemClickListener { _, _, p, _ -> startActivity(Intent(this, ChatActivity::class.java).putExtra("conv", calls[p].conv)) }
        frame.addView(list)
        callsEmpty = label("No calls yet\nCall someone from a chat", 16f, C.sub).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.25f) }
        frame.addView(callsEmpty, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER).apply { bottomMargin = dp(60) })
        return frame
    }

    private fun callRow(m: Msg, last: Boolean): View {
        val conv = allConvs.firstOrNull { it.id == m.conv }
        val mine = m.from == repo.me
        val peer = conv?.let { if (it.isGroup) 0L else it.peer(repo.me) } ?: if (mine) 0L else m.from
        val name = conv?.let { repo.title(it) } ?: repo.name(m.from)
        val ok = m.text.contains("|ok|")
        val video = !m.text.startsWith("voice")
        return row(avatar(name, if (peer != 0L) peer else m.conv, 60), last) {
            val line = hbox()
            val text = vbox()
            text.addView(label(name, 18f, if (ok || mine) C.text else C.danger, weight = 600, lines = 1))
            val sub = SpannableStringBuilder()
            sub.append(iconSpan(if (mine) R.drawable.ic_call_made else R.drawable.ic_call_missed, if (ok) C.sub else C.danger, dp(15))).append(" ")
            sub.append(if (ok) "${if (video) "Video" else "Voice"} · ${Fmt.callSub(m.text)}" else Fmt.callSub(m.text))
            sub.append("  ·  ").append(Fmt.listTime(m.ts))
            text.addView(label(sub, 15f, C.sub, lines = 1), LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(3) })
            line.addView(text, lp(0, WRAP, 1f))
            if (peer != 0L) line.addView(iconButton(if (video) R.drawable.ic_video_outline else R.drawable.ic_phone_outline, C.accentHi, 24) {
                app.calls.startCall(peer, video)
            }.apply { contentDescription = if (video) "Video call" else "Voice call" })
            addView(line)
        }
    }

    // ---------------------------------------------------------------- settings tab

    private fun renderProfile() {
        profileView.removeAllViews()
        val col = vbox().apply { setPadding(dp(18), dp(14), dp(18), dp(110)) }
        val name = app.prefs.displayName

        // me: frosted card with avatar, name and number; tap to edit
        val me = hbox().apply {
            background = ripple(glass(dp(20).toFloat()))
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setOnClickListener { startActivity(Intent(this@HomeActivity, LoginActivity::class.java).putExtra("editName", true)) }
        }
        me.addView(avatar(name, repo.me, 64))
        val who = vbox().apply { setPadding(dp(16), 0, dp(8), 0) }
        who.addView(label(name, 21f, C.text, weight = 600, lines = 1))
        who.addView(label(app.prefs.username, 15.5f, C.sub, lines = 1), LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(2) })
        me.addView(who, lp(0, WRAP, 1f))
        me.addView(icon(R.drawable.ic_chevron_right, C.iconOff, 20))
        col.addView(me)

        // appearance + background connection
        val prefsCard = vbox().apply { background = glass(dp(20).toFloat()) }
        col.addView(prefsCard, lp(MATCH, WRAP).apply { topMargin = dp(22) })
        val themeRow = hbox().apply { setPadding(dp(16), dp(14), dp(14), dp(14)) }
        themeRow.addView(iconTile(R.drawable.ic_settings, false))
        themeRow.addView(label("Theme", 17f, C.text).apply { setPadding(dp(14), 0, 0, 0) }, lp(0, WRAP, 1f))
        val seg = hbox().apply { background = rounded(if (C.isDark) 0x1FFFFFFF else 0x1414254A, dp(12).toFloat()); setPadding(dp(3), dp(3), dp(3), dp(3)) }
        for ((key, text) in listOf("system" to "Auto", "light" to "Light", "dark" to "Dark")) {
            val on = app.prefs.theme == key
            seg.addView(label(text, 14.5f, if (on) C.onAccent else C.text, weight = if (on) 600 else 500).apply {
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(7), dp(12), dp(7))
                if (on) background = rounded(C.accent, dp(10).toFloat())
                contentDescription = "$text theme"
                setOnClickListener {
                    if (app.prefs.theme == key) return@setOnClickListener
                    app.prefs.theme = key
                    C.resolve(this@HomeActivity)
                    intent.putExtra("tab", Tab.PROFILE.name)
                    recreate()
                }
            })
        }
        themeRow.addView(seg)
        prefsCard.addView(themeRow)
        prefsCard.addView(View(this).apply { setBackgroundColor(C.divider) }, LinearLayout.LayoutParams(MATCH, 1).apply { leftMargin = dp(60) })
        val keepRow = hbox().apply { setPadding(dp(16), dp(14), dp(14), dp(14)) }
        keepRow.addView(iconTile(R.drawable.ic_chat, false))
        val kt = vbox().apply { setPadding(dp(14), 0, dp(8), 0) }
        kt.addView(label("Stay connected", 17f, C.text))
        kt.addView(label("Get messages and calls while Lucid is closed", 14f, C.sub), LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(1) })
        keepRow.addView(kt, lp(0, WRAP, 1f))
        keepRow.addView(android.widget.Switch(this).apply {
            isChecked = app.prefs.keepAlive
            thumbTintList = android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(C.accent, 0xFFF4F4F6.toInt()))
            trackTintList = android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(C.accent, 0x5978808F))
            contentDescription = "Stay connected"
            setOnCheckedChangeListener { _, on ->
                app.prefs.keepAlive = on
                if (on) com.callingapp.KeepAliveService.start(this@HomeActivity) else com.callingapp.KeepAliveService.stop(this@HomeActivity)
            }
        })
        prefsCard.addView(keepRow)

        // grouped settings in one frosted card, hairlines between rows
        val group = vbox().apply { background = glass(dp(20).toFloat()) }
        col.addView(group, lp(MATCH, WRAP).apply { topMargin = dp(22) })
        fun item(res: Int, text: String, sub: String?, tint: Int = C.text, onClick: (() -> Unit)?) {
            if (group.childCount > 0) group.addView(View(this).apply { setBackgroundColor(C.divider) }, LinearLayout.LayoutParams(MATCH, 1).apply { leftMargin = dp(58) })
            val r = hbox().apply {
                setPadding(dp(16), dp(14), dp(16), dp(14))
                if (onClick != null) { background = ripple(null); setOnClickListener { onClick() } }
            }
            r.addView(iconTile(res, tint == C.danger))
            val t = vbox().apply { setPadding(dp(14), 0, 0, 0) }
            t.addView(label(text, 17f, tint))
            if (sub != null) t.addView(label(sub, 14f, C.sub, lines = 1), LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(1) })
            r.addView(t, lp(0, WRAP, 1f))
            if (onClick != null && tint != C.danger) r.addView(icon(R.drawable.ic_chevron_right, C.iconOff, 18))
            group.addView(r)
        }
        item(R.drawable.ic_person, "Profile", "Name, phone number") { startActivity(Intent(this, LoginActivity::class.java).putExtra("editName", true)) }
        item(R.drawable.ic_stats, "Quality lab", "Camera, codec and network test") { startActivity(Intent(this, LabActivity::class.java)) }
        item(R.drawable.ic_more, "Server", app.prefs.server, onClick = null)
        item(R.drawable.ic_group, "Invite a friend", "Share the app") {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, "Let's talk on Lucid: https://github.com/rahulsourv/CallingApp/releases"), "Invite a friend"))
        }
        item(R.drawable.ic_logout, "Log out", null, C.danger) {
            App.I.dropPushToken(); repo.logout(); startActivity(Intent(this, LoginActivity::class.java)); finish()
        }
        col.addView(label("Lucid ${versionName()}", 13f, C.sub).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(24) })
        profileView.addView(ScrollView(this).apply { addView(col) })
    }

    /** Small rounded square with a tinted icon, at the start of a settings row. */
    private fun iconTile(res: Int, danger: Boolean) = FrameLayout(this).apply {
        background = rounded(if (danger) 0x1FE5484D else C.accentSoft, dp(9).toFloat())
        addView(icon(res, if (danger) C.danger else C.accentHi, 18), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
        layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
    }

    private fun versionName() = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (_: Exception) { "" }

    // ---------------------------------------------------------------- shell

    private fun select(t: Tab) {
        val changed = ::chatsView.isInitialized && tab != t && nav.childCount > 0
        tab = t
        title.text = t.title
        newChat.visibility = if (t == Tab.CHATS) View.VISIBLE else View.INVISIBLE
        groupBtn.visibility = if (t == Tab.CHATS) View.VISIBLE else View.INVISIBLE
        chatsView.visibility = if (t == Tab.CHATS) View.VISIBLE else View.GONE
        callsView.visibility = if (t == Tab.CALLS) View.VISIBLE else View.GONE
        profileView.visibility = if (t == Tab.PROFILE) View.VISIBLE else View.GONE
        if (t == Tab.PROFILE) renderProfile()
        renderNav()
        if (changed) {
            val v = when (t) { Tab.CHATS -> chatsView; Tab.CALLS -> callsView; Tab.PROFILE -> profileView }
            v.from(y = 26f, alpha = 0f, duration = 560, ease = Ease.power3Out)
            title.from(x = -10f, alpha = 0f, duration = 480, ease = Ease.power3Out)
            if (t == Tab.CHATS) newChat.popIn(delay = 120)
        }
    }

    private fun renderNav() {
        nav.removeAllViews()
        val unread = allConvs.sumOf { it.unread }
        for (t in Tab.entries) {
            val on = t == tab
            val tint = if (on) C.navy else C.iconOff
            val item = vbox().apply {
                gravity = Gravity.CENTER_HORIZONTAL
                contentDescription = t.title
                setOnClickListener { if (tab != t) select(t) }
                pressScale(0.9f)
            }
            val iconBox = FrameLayout(this)
            iconBox.addView(icon(t.icon, tint, 28), FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
            if (t == Tab.CHATS && unread > 0) {
                iconBox.addView(badge(unread).apply { textSize = 10.5f; minWidth = dp(18); minHeight = dp(18); setPadding(dp(5), 0, dp(5), 0) },
                    FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END))
            }
            item.addView(iconBox, LinearLayout.LayoutParams(dp(48), dp(32)))
            item.addView(label(t.title, 12f, tint, weight = if (on) 600 else 500), LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(2) })
            nav.addView(item, lp(0, WRAP, 1f))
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
