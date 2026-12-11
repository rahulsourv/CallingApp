package com.callingapp.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.TextView
import com.callingapp.App
import com.callingapp.data.Conv
import com.callingapp.data.MsgStatus
import com.callingapp.data.Repo

/** Chat list (the WhatsApp "Chats" tab). */
class HomeActivity : Activity() {

    private val callBanner by lazy { CallBanner(this) }
    private val app = App.I
    private val repo get() = app.repo
    private var convs = listOf<Conv>()
    private lateinit var adapter: BaseAdapter
    private lateinit var subtitle: TextView
    private lateinit var empty: TextView
    private val listener = Repo.Listener { _, _ -> refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!repo.loggedIn) { startActivity(Intent(this, LoginActivity::class.java)); finish(); return }

        val root = FrameLayout(this).apply { setBackgroundColor(C.bg) }
        val col = vbox()
        val (bar, _, sub) = headerBar("Callingapp", null)
        subtitle = sub
        lateinit var menuBtn: View
        menuBtn = iconButton(com.callingapp.R.drawable.ic_more) { showMenu(menuBtn) }
        bar.addView(menuBtn)
        col.addView(bar)
        col.addView(callBanner.view, lp(MATCH, WRAP))

        val list = ListView(this).apply {
            divider = null
            selector = ripple(null)
        }
        adapter = object : BaseAdapter() {
            override fun getCount() = convs.size
            override fun getItem(p: Int) = convs[p]
            override fun getItemId(p: Int) = convs[p].id
            override fun getView(p: Int, convertView: View?, parent: ViewGroup?) = row(convs[p])
        }
        list.adapter = adapter
        list.setOnItemClickListener { _, _, p, _ -> openChat(convs[p].id) }
        col.addView(list, lp(MATCH, 0, 1f))
        root.addView(col)

        empty = label("No chats yet.\nTap + to message someone.", 15f, C.sub).apply { gravity = Gravity.CENTER }
        root.addView(empty, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))

        val fab = FrameLayout(this).apply {
            background = ripple(rounded(C.accent, dp(16).toFloat()))
            elevation = dp(6).toFloat()
            addView(icon(com.callingapp.R.drawable.ic_chat, android.graphics.Color.BLACK, 24), FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
            setOnClickListener { startActivity(Intent(this@HomeActivity, NewChatActivity::class.java)) }
        }
        root.addView(fab, FrameLayout.LayoutParams(dp(58), dp(58), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(18), dp(22)) })

        applyInsets(root)
        setContentView(root)
        askPermissions()
    }

    private fun showMenu(anchor: View) {
        val m = PopupMenu(this, anchor)
        m.menu.add("New group")
        m.menu.add("Quality lab")
        m.menu.add("Server: ${app.prefs.server}")
        m.menu.add("Log out (@${app.prefs.username})")
        m.setOnMenuItemClickListener { item ->
            val t = item.title.toString()
            when {
                t == "New group" -> startActivity(Intent(this, NewChatActivity::class.java).putExtra("group", true))
                t == "Quality lab" -> startActivity(Intent(this, LabActivity::class.java))
                t.startsWith("Log out") -> { repo.logout(); startActivity(Intent(this, LoginActivity::class.java)); finish() }
            }
            true
        }
        m.show()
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
    }

    override fun onPause() {
        super.onPause()
        callBanner.pause()
        repo.removeListener(listener)
    }

    private fun refresh() {
        convs = app.db.convs(repo.me)
        adapter.notifyDataSetChanged()
        empty.visibility = if (convs.isEmpty()) View.VISIBLE else View.GONE
        subtitle.setSub(when (repo.conn) {
            Repo.Conn.ONLINE -> null
            Repo.Conn.CONNECTING -> "connecting…"
            Repo.Conn.OFFLINE -> "waiting for network…"
        })
    }

    private fun openChat(conv: Long) = startActivity(Intent(this, ChatActivity::class.java).putExtra("conv", conv))

    private fun row(c: Conv): View {
        val title = repo.title(c)
        val row = hbox().apply { setPadding(dp(16), dp(10), dp(16), dp(10)) }
        row.addView(avatar(title, if (c.isGroup) c.id else c.peer(repo.me), 50))
        val mid = vbox().apply { setPadding(dp(14), 0, dp(8), 0) }
        val top = hbox()
        top.addView(label(title, 17f, bold = true, lines = 1), lp(0, WRAP, 1f))
        if (c.lastTs > 0) top.addView(label(Fmt.listTime(c.lastTs), 12f, if (c.unread > 0) C.accent else C.sub))
        mid.addView(top)

        val bottom = hbox()
        val preview = SpannableStringBuilder()
        val typing = repo.typingText(c.id)
        if (typing != null) {
            preview.append(typing)
            preview.setSpan(ForegroundColorSpan(C.accent), 0, preview.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        } else if (c.lastText != null) {
            if (c.lastFrom == repo.me) {
                val msgs = app.db.messages(c.id, 1)
                val st = msgs.lastOrNull()?.let { repo.statusFor(c, it) } ?: MsgStatus.SENT
                preview.append(ticks(st, dp(17))).append(" ")
            } else if (c.isGroup) preview.append(repo.name(c.lastFrom).substringBefore(' ')).append(": ")
            val lastMsg = app.db.messages(c.id, 1).lastOrNull()
            preview.append(if (lastMsg?.kind == "call") Fmt.callText(c.lastText, c.lastFrom == repo.me) else c.lastText.replace('\n', ' '))
        }
        bottom.addView(label(preview, 14.5f, C.sub, lines = 1), lp(0, WRAP, 1f))
        if (c.unread > 0) {
            bottom.addView(label(c.unread.toString(), 12f, C.bg, bold = true).apply {
                gravity = Gravity.CENTER
                minWidth = dp(22)
                setPadding(dp(6), dp(1), dp(6), dp(1))
                background = rounded(C.accent, dp(11).toFloat())
            })
        }
        mid.addView(bottom, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(2) })
        row.addView(mid, lp(0, WRAP, 1f))
        return row
    }

}
