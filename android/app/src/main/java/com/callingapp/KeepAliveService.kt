package com.callingapp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.callingapp.ui.LoginActivity

/**
 * "Stay connected": keeps the live connection to the server open while the app is closed, so messages
 * and calls arrive whenever the phone has internet, like a messenger should. Android cuts a background
 * app's network after a minute; a foreground service (with its small silent notification) is allowed
 * to keep it. Push (Firebase) does the same job without the notification once the server has it set up.
 */
class KeepAliveService : Service() {

    private var net: ConnectivityManager.NetworkCallback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = App.I
        if (!app.repo.loggedIn || !app.prefs.keepAlive) { stopSelf(); return START_NOT_STICKY }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Background connection", NotificationManager.IMPORTANCE_MIN).apply {
            description = "Keeps Lucid connected so messages and calls arrive while the app is closed"
            setShowBadge(false)
        })
        val open = PendingIntent.getActivity(this, 2, Intent(this, LoginActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_chat)
            .setContentTitle("Lucid is online")
            .setContentText("Ready for messages and calls")
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(ID, n)
        } catch (e: Exception) {
            Log.w("KeepAlive", "can't stay in the foreground: ${e.message}")
            stopSelf(); return START_NOT_STICKY
        }
        app.repo.start()
        app.repo.kick()
        if (net == null) {
            // reconnect the moment the phone gets internet back (Wi-Fi <-> mobile data, airplane mode off)
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { App.I.repo.kick() }
            }
            try { getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(cb); net = cb } catch (_: Exception) {}
        }
        return START_STICKY
    }

    override fun onDestroy() {
        net?.let { try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } catch (_: Exception) {} }
        net = null
        super.onDestroy()
    }

    /** Starts the service again after the phone restarts or the app is updated. */
    class Boot : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) = start(ctx)
    }

    companion object {
        private const val CHANNEL = "keepalive"
        private const val ID = 7001

        /** Start (or stop) according to the "Stay connected" setting. Safe to call any time. */
        fun start(ctx: Context) {
            val app = App.I
            val i = Intent(ctx, KeepAliveService::class.java)
            if (!app.repo.loggedIn || !app.prefs.keepAlive) { ctx.stopService(i); return }
            try { ctx.startForegroundService(i) } catch (e: Exception) {
                Log.w("KeepAlive", "start refused (app in background?): ${e.message}")
            }
        }

        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, KeepAliveService::class.java))
    }
}
