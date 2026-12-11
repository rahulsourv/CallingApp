package com.callingapp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.callingapp.call.CallManager
import com.callingapp.R
import com.callingapp.data.Msg
import com.callingapp.ui.CallActivity
import com.callingapp.ui.ChatActivity
import com.callingapp.ui.Fmt

/** Message + incoming-call notifications, from the live connection or from push. */
class Notifier(private val ctx: Context) {
    private val nm = ctx.getSystemService(NotificationManager::class.java)

    init {
        nm.createNotificationChannel(NotificationChannel(CH_MSG, "Messages", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_CALL, "Calls", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null)
        })
    }

    private val lines = HashMap<Long, ArrayDeque<String>>() // conv -> latest lines shown
    private val shown = LinkedHashSet<Long>()                // server message ids already notified

    /** A message arrived over the live connection (app running, chat not open). */
    fun message(m: Msg) {
        val app = App.I
        val conv = app.db.conv(app.repo.me, m.conv) ?: return
        val who = app.repo.name(m.from)
        val title = if (conv.isGroup) "$who @ ${app.repo.title(conv)}" else who
        val body = if (m.kind == "call") Fmt.callText(m.text, false) else m.text
        post(m.conv, m.id, title, body, if (conv.isGroup) "$who: $body" else body)
    }

    /** A message arrived by push (app in the background or closed). */
    fun pushed(conv: Long, id: Long, title: String, body: String) {
        val app = App.I
        if (app.repo.foreground && app.repo.activeConv == conv) return
        val group = title.contains(" @ ")
        post(conv, id, title, body, if (group) "${title.substringBefore(" @ ")}: $body" else body)
    }

    @Synchronized
    private fun post(conv: Long, id: Long, title: String, body: String, line: String) {
        if (id != 0L) {
            if (!shown.add(id)) return // the push and the live connection both delivered it
            if (shown.size > 500) shown.remove(shown.first())
        }
        val q = lines.getOrPut(conv) { ArrayDeque() }
        q.addLast(line)
        while (q.size > 6) q.removeFirst()
        val chatTitle = title.substringAfter(" @ ")
        val pi = PendingIntent.getActivity(ctx, conv.toInt(),
            Intent(ctx, ChatActivity::class.java).putExtra("conv", conv).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val style = Notification.InboxStyle().setBigContentTitle(chatTitle)
        q.forEach { style.addLine(it) }
        if (q.size > 1) style.setSummaryText("${q.size} new messages")
        val n = Notification.Builder(ctx, CH_MSG)
            .setSmallIcon(R.drawable.ic_chat)
            .setColor(0xFFFFD21F.toInt())
            .setContentTitle(if (q.size > 1) chatTitle else title)
            .setContentText(if (q.size > 1) line else body)
            .setStyle(style)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setNumber(q.size)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        try { nm.notify(conv.toInt(), n) } catch (_: SecurityException) {}
    }

    /** The chat was opened: drop its notification. */
    @Synchronized
    fun clear(conv: Long) {
        lines.remove(conv)
        nm.cancel(conv.toInt())
    }

    fun incomingCall(call: CallManager.Call, name: String) {
        if (call.outgoing) return
        val pi = PendingIntent.getActivity(ctx, 9999,
            Intent(ctx, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(ctx, CH_CALL)
            .setSmallIcon(R.drawable.ic_call)
            .setColor(0xFFFFD21F.toInt())
            .setContentTitle(name)
            .setContentText(if (call.video) "Incoming video call" else "Incoming voice call")
            .setCategory(Notification.CATEGORY_CALL)
            .setFullScreenIntent(pi, true)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        try { nm.notify(CALL_ID, n) } catch (_: SecurityException) {}
    }

    fun cancelCall() = nm.cancel(CALL_ID)

    companion object {
        private const val CH_MSG = "messages"
        private const val CH_CALL = "calls"
        private const val CALL_ID = 424242
    }
}
