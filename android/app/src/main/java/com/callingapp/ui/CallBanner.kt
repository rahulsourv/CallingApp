package com.callingapp.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.callingapp.App
import com.callingapp.R
import com.callingapp.call.CallManager

/** Green "Tap to return to call" bar (like WhatsApp) shown on chat screens while a call runs. */
class CallBanner(private val activity: Activity) {
    private val ui = Handler(Looper.getMainLooper())
    private val text: TextView = activity.label("", 14.5f, Color.WHITE, bold = true, lines = 1)
    val view: LinearLayout = activity.hbox().apply {
        gravity = Gravity.CENTER
        setBackgroundColor(C.accent)
        setPadding(activity.dp(12), activity.dp(8), activity.dp(12), activity.dp(8))
        addView(activity.icon(R.drawable.ic_call, Color.WHITE, 18))
        addView(text, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = activity.dp(8) })
        visibility = View.GONE
        setOnClickListener { activity.startActivity(Intent(activity, CallActivity::class.java)) }
    }
    private val listener = CallManager.Listener { update() }
    private val tick = object : Runnable { override fun run() { update(); ui.postDelayed(this, 1000) } }

    fun resume() { App.I.calls.addListener(listener); ui.post(tick) }
    fun pause() { App.I.calls.removeListener(listener); ui.removeCallbacks(tick) }

    private fun update() {
        val calls = App.I.calls
        val c = calls.call
        if (c == null || c.state == CallManager.State.ENDED || c.state == CallManager.State.IDLE) { view.visibility = View.GONE; return }
        val name = App.I.repo.name(c.peer)
        text.text = when (c.state) {
            CallManager.State.ACTIVE -> {
                val sec = ((SystemClock.elapsedRealtime() - c.connectedAt) / 1000).toInt()
                "Tap to return to call · $name · ${Fmt.duration(sec)}${if (calls.sharing) " · sharing screen" else ""}"
            }
            CallManager.State.INCOMING -> "Incoming call from $name · tap to answer"
            else -> "Calling $name… · tap to return"
        }
        view.visibility = View.VISIBLE
    }
}
