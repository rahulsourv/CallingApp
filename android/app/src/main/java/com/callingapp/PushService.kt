package com.callingapp

import android.os.SystemClock
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Wakes the app when the server pushes (app in the background or closed):
 *  - "msg":  show the notification straight from the push, and sync in the background;
 *  - "call": connect, so the server can hand over the waiting call invite (that rings full screen).
 */
class PushService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        App.I.repo.registerPush(token)
    }

    override fun onMessageReceived(m: RemoteMessage) {
        val app = App.I
        if (!app.repo.loggedIn) return
        val d = m.data
        when (d["t"]) {
            "msg" -> {
                val conv = d["conv"]?.toLongOrNull() ?: return
                app.notifier.pushed(conv, d["id"]?.toLongOrNull() ?: 0L, d["title"] ?: "New message", d["body"] ?: "")
                app.repo.kick()
            }
            "call" -> {
                app.repo.kick()
                // This runs on a worker thread and keeps the process awake: wait for the invite to arrive.
                val until = SystemClock.elapsedRealtime() + 15_000
                while (app.calls.call == null && SystemClock.elapsedRealtime() < until) Thread.sleep(200)
            }
        }
    }
}
