package com.callingapp.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.Toast
import com.callingapp.App
import com.callingapp.data.Api
import com.callingapp.data.UserInfo
import kotlin.concurrent.thread

/** Find people on the server and start a chat, or pick several to make a group. */
class NewChatActivity : Activity() {

    private val app = App.I
    private var results = listOf<UserInfo>()
    private val picked = linkedMapOf<Long, UserInfo>()
    private var groupMode = false
    private lateinit var adapter: BaseAdapter
    private val ui = Handler(Looper.getMainLooper())
    private var searchSeq = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        groupMode = intent.getBooleanExtra("group", false)
        val col = vbox().apply { setBackgroundColor(C.bg) }
        val (bar, _, sub) = headerBar(if (groupMode) "New group" else "New chat", if (groupMode) "Select members" else "Search people", back = true)
        if (groupMode) bar.addAction(roundButton(com.callingapp.R.drawable.ic_check, fill = C.accent, tint = android.graphics.Color.WHITE) { nextGroup() })
        col.addView(bar)

        val search = field("Search name or phone number")
        col.addView(search, lp(MATCH, WRAP).apply { setMargins(dp(12), dp(10), dp(12), dp(6)) })

        if (!groupMode) {
            col.addView(hbox().apply {
                setPadding(dp(16), dp(10), dp(16), dp(10))
                background = ripple(null)
                addView(android.widget.FrameLayout(this@NewChatActivity).apply {
                    background = circle(C.accent)
                    addView(icon(com.callingapp.R.drawable.ic_group, android.graphics.Color.WHITE, 24), android.widget.FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
                }, lp(dp(46), dp(46)))
                addView(label("New group", 17f, bold = true).apply { setPadding(dp(14), 0, 0, 0) })
                setOnClickListener { startActivity(Intent(this@NewChatActivity, NewChatActivity::class.java).putExtra("group", true)); finish() }
            })
        }

        val list = ListView(this).apply { divider = null }
        adapter = object : BaseAdapter() {
            override fun getCount() = results.size
            override fun getItem(p: Int) = results[p]
            override fun getItemId(p: Int) = results[p].id
            override fun getView(p: Int, cv: View?, parent: ViewGroup?): View {
                val u = results[p]
                return hbox().apply {
                    setPadding(dp(16), dp(10), dp(16), dp(10))
                    addView(avatar(u.displayName, u.id, 46))
                    addView(vbox().apply {
                        setPadding(dp(14), 0, 0, 0)
                        addView(label(u.displayName, 17f, bold = true, lines = 1))
                        addView(label(if (u.username.startsWith("+") || '@' in u.username) u.username else "@" + u.username, 14f, C.sub, lines = 1))
                    }, lp(0, WRAP, 1f))
                    if (groupMode) addView(android.widget.FrameLayout(this@NewChatActivity).apply {
                        val on = picked.containsKey(u.id)
                        background = if (on) circle(C.accent) else android.graphics.drawable.GradientDrawable().apply {
                            shape = android.graphics.drawable.GradientDrawable.OVAL; setStroke(dp(2), C.sub) }
                        if (on) addView(icon(com.callingapp.R.drawable.ic_check, android.graphics.Color.WHITE, 16), android.widget.FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
                    }, lp(dp(24), dp(24)))
                }
            }
        }
        list.adapter = adapter
        list.setOnItemClickListener { _, _, p, _ ->
            val u = results[p]
            if (groupMode) {
                if (picked.remove(u.id) == null) picked[u.id] = u
                sub.setSub(if (picked.isEmpty()) "Select members" else "${picked.size} selected")
                adapter.notifyDataSetChanged()
            } else openDm(u)
        }
        col.addView(list, lp(MATCH, 0, 1f))

        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(e: Editable?) {
                ui.removeCallbacksAndMessages(null)
                ui.postDelayed({ runSearch(e.toString()) }, 250)
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        })
        applyInsets(col)
        setContentView(col)
        search.requestFocus()
        runSearch("")
    }

    private fun runSearch(q: String) {
        val my = ++searchSeq
        thread {
            try {
                val r = app.repo.api.searchUsers(q)
                runOnUiThread { if (my == searchSeq) { results = r; adapter.notifyDataSetChanged() } }
            } catch (e: Api.ApiError) {
                runOnUiThread { toast(e.message ?: "error") }
            }
        }
    }

    private fun openDm(u: UserInfo) {
        app.repo.users[u.id] = u
        app.db.putUser(u)
        app.repo.openDm(u.id) { conv ->
            if (conv == null) toast("Couldn't open chat (offline?)")
            else { startActivity(Intent(this, ChatActivity::class.java).putExtra("conv", conv)); finish() }
        }
    }

    private fun nextGroup() {
        if (picked.isEmpty()) { toast("Pick at least one person"); return }
        val name = field("Group name")
        AlertDialog.Builder(this)
            .setTitle("Group name")
            .setView(name)
            .setPositiveButton("Create") { _, _ ->
                val n = name.text.toString().trim().ifEmpty { picked.values.joinToString(", ") { it.displayName } }
                app.repo.createGroup(n, picked.keys.toList()) { conv ->
                    if (conv == null) toast("Couldn't create group (offline?)")
                    else { startActivity(Intent(this, ChatActivity::class.java).putExtra("conv", conv)); finish() }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
