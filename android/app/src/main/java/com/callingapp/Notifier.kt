package com.callingapp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.callingapp.call.CallManager
import com.callingapp.data.Msg
import com.callingapp.ui.CallActivity
import com.callingapp.ui.ChatActivity
import com.callingapp.ui.Fmt

/** Message + incoming-call notifications (works while the app process is alive). */
class Notifier(private val ctx: Context) {
    private val nm = ctx.getSystemService(NotificationManager::class.java)

    init {
        nm.createNotificationChannel(NotificationChannel(CH_MSG, "Messages", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_CALL, "Calls", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null)
        })
    }

    fun message(m: Msg) {
        val app = App.I
        if (app.repo.foreground) return // the open app already shows it (chat list badge / open chat)
        val conv = app.db.conv(app.repo.me, m.conv) ?: return
        val who = app.repo.name(m.from)
        val title = if (conv.isGroup) "$who @ ${app.repo.title(conv)}" else who
        val body = if (m.kind == "call") Fmt.callText(m.text, false) else m.text
        val pi = PendingIntent.getActivity(ctx, m.conv.toInt(),
            Intent(ctx, ChatActivity::class.java).putExtra("conv", m.conv).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(ctx, CH_MSG)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        try { nm.notify(m.conv.toInt(), n) } catch (_: SecurityException) {}
    }

    fun incomingCall(call: CallManager.Call, name: String) {
        if (call.outgoing) return
        val pi = PendingIntent.getActivity(ctx, 9999,
            Intent(ctx, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(ctx, CH_CALL)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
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
