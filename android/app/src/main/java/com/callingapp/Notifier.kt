package com.callingapp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.app.Person
import android.app.RemoteInput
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

    private class Line(val who: String?, val text: String, val at: Long) // who == null: me
    private val lines = HashMap<Long, ArrayDeque<Line>>()   // conv -> latest lines shown
    private val titles = HashMap<Long, Pair<String, Boolean>>() // conv -> chat title, is group
    private val shown = LinkedHashSet<Long>()                // server message ids already notified

    /** A message arrived over the live connection (app running, chat not open). */
    fun message(m: Msg) {
        val app = App.I
        val conv = app.db.conv(app.repo.me, m.conv) ?: return
        val who = app.repo.name(m.from)
        val title = if (conv.isGroup) "$who @ ${app.repo.title(conv)}" else who
        val body = if (m.kind == "call") Fmt.callText(m.text, false) else m.text
        post(m.conv, m.id, who, if (conv.isGroup) app.repo.title(conv) else who, conv.isGroup, body)
    }

    /** A message arrived by push (app in the background or closed). */
    fun pushed(conv: Long, id: Long, title: String, body: String) {
        val app = App.I
        if (app.repo.foreground && app.repo.activeConv == conv) return
        val group = title.contains(" @ ")
        post(conv, id, title.substringBefore(" @ "), title.substringAfter(" @ "), group, body)
    }

    @Synchronized
    private fun post(conv: Long, id: Long, who: String, chatTitle: String, group: Boolean, body: String) {
        if (id != 0L) {
            if (!shown.add(id)) return // the push and the live connection both delivered it
            if (shown.size > 500) shown.remove(shown.first())
        }
        val q = lines.getOrPut(conv) { ArrayDeque() }
        q.addLast(Line(who, body, System.currentTimeMillis()))
        while (q.size > 8) q.removeFirst()
        titles[conv] = chatTitle to group
        show(conv, alert = true)
    }

    /** WhatsApp-style chat notification: the conversation, a Reply box and Mark as read. */
    private fun show(conv: Long, alert: Boolean) {
        val q = lines[conv] ?: return
        val (chatTitle, group) = titles[conv] ?: return
        val pi = PendingIntent.getActivity(ctx, conv.toInt(),
            Intent(ctx, ChatActivity::class.java).putExtra("conv", conv).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val me = Person.Builder().setName("You").build()
        val style = Notification.MessagingStyle(me).setConversationTitle(if (group) chatTitle else null).setGroupConversation(group)
        q.forEach { l -> style.addMessage(l.text, l.at, if (l.who == null) null else Person.Builder().setName(l.who).build()) }

        val reply = Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(ctx, R.drawable.ic_send), "Reply",
            actionIntent(ACT_REPLY, conv, true))
            .addRemoteInput(RemoteInput.Builder(KEY_REPLY).setLabel("Reply to $chatTitle").build())
            .setAllowGeneratedReplies(true)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .build()
        val read = Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(ctx, R.drawable.ic_done_all), "Mark as read",
            actionIntent(ACT_READ, conv, false))
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .build()
        val n = Notification.Builder(ctx, CH_MSG)
            .setSmallIcon(R.drawable.ic_chat)
            .setColor(0xFF1F4FD8.toInt())
            .setStyle(style)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setNumber(q.count { it.who != null })
            .setShowWhen(true)
            .setOnlyAlertOnce(!alert)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .addAction(reply)
            .addAction(read)
            .build()
        try { nm.notify(conv.toInt(), n) } catch (_: SecurityException) {}
    }

    private fun actionIntent(action: String, conv: Long, mutable: Boolean): PendingIntent =
        PendingIntent.getBroadcast(ctx, (action.hashCode() * 31) xor conv.toInt(),
            Intent(ctx, Actions::class.java).setAction(action).putExtra("conv", conv),
            // the Reply action must be mutable so Android can attach the typed text
            (if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE) or PendingIntent.FLAG_UPDATE_CURRENT)

    /** Replied from the notification: send it, mark the chat read, show the reply in the notification. */
    @Synchronized
    fun replied(conv: Long, text: String) {
        val app = App.I
        app.repo.sendMessage(conv, text)
        app.repo.markRead(conv)
        val q = lines[conv]
        if (q == null) { nm.cancel(conv.toInt()); return }
        q.addLast(Line(null, text, System.currentTimeMillis()))
        while (q.size > 8) q.removeFirst()
        show(conv, alert = false)
    }

    /** Taps on notification buttons, handled without opening the app. */
    class Actions : BroadcastReceiver() {
        override fun onReceive(ctx: Context, i: Intent) {
            val app = App.I
            val conv = i.getLongExtra("conv", 0)
            when (i.action) {
                ACT_REPLY -> {
                    val text = RemoteInput.getResultsFromIntent(i)?.getCharSequence(KEY_REPLY)?.toString()?.trim()
                    if (!text.isNullOrEmpty() && conv != 0L) app.notifier.replied(conv, text)
                }
                ACT_READ -> { if (conv != 0L) { app.repo.markRead(conv); app.notifier.clear(conv) } }
                ACT_DECLINE -> { app.calls.decline(); app.notifier.cancelCall() }
            }
        }
    }

    /** The chat was opened: drop its notification. */
    @Synchronized
    fun clear(conv: Long) {
        lines.remove(conv); titles.remove(conv)
        nm.cancel(conv.toInt())
    }

    fun incomingCall(call: CallManager.Call, name: String) {
        if (call.outgoing) return
        val open = PendingIntent.getActivity(ctx, 9999,
            Intent(ctx, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        // Answer opens the call screen and picks up there (it needs the mic/camera in the foreground)
        val answer = PendingIntent.getActivity(ctx, 9998,
            Intent(ctx, CallActivity::class.java).putExtra(CallActivity.EXTRA_ANSWER, call.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val decline = PendingIntent.getBroadcast(ctx, 9997, Intent(ctx, Actions::class.java).setAction(ACT_DECLINE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = Notification.Builder(ctx, CH_CALL)
            .setSmallIcon(R.drawable.ic_call)
            .setColor(0xFF1F4FD8.toInt())
            .setContentTitle(name)
            .setContentText(if (call.video) "Incoming video call" else "Incoming voice call")
            .setCategory(Notification.CATEGORY_CALL)
            .setFullScreenIntent(open, true)
            .setContentIntent(open)
            .setOngoing(true)
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            // the phone's own call look: big red Decline and green Answer buttons
            b.setStyle(Notification.CallStyle.forIncomingCall(Person.Builder().setName(name).setImportant(true).build(), decline, answer)
                .setIsVideo(call.video))
        } else {
            b.addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(ctx, R.drawable.ic_call_end), "Decline", decline).build())
            b.addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(ctx, R.drawable.ic_call), "Answer", answer).build())
        }
        try { nm.notify(CALL_ID, b.build()) } catch (_: SecurityException) {}
    }

    fun cancelCall() = nm.cancel(CALL_ID)

    companion object {
        private const val CH_MSG = "messages"
        private const val CH_CALL = "calls"
        private const val CALL_ID = 424242
        private const val KEY_REPLY = "reply"
        private const val ACT_REPLY = "com.callingapp.REPLY"
        private const val ACT_READ = "com.callingapp.READ"
        private const val ACT_DECLINE = "com.callingapp.DECLINE"
    }
}
