package com.callingapp.call

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.callingapp.App
import com.callingapp.ui.CallActivity

/**
 * Foreground service for a running call. It keeps mic/camera allowed while the user is in other apps,
 * and Android only hands out a screen-capture MediaProjection to a foreground service of type mediaProjection.
 */
class CallService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = App.I
        val call = app.calls.call
        if (intent == null || call == null) { stopSelf(); return START_NOT_STICKY }
        val share = intent.getBooleanExtra(EXTRA_SHARE, false)
        val video = intent.getBooleanExtra(EXTRA_VIDEO, false)
        val name = app.repo.name(call.peer)

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Ongoing call", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 1, Intent(this, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(if (share) com.callingapp.R.drawable.ic_screen_share else com.callingapp.R.drawable.ic_call)
            .setContentTitle(name)
            .setContentText(if (share) "Sharing your screen" else if (video) "Ongoing video call" else "Ongoing voice call")
            .setContentIntent(open)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_CALL)
            .build()

        var types = 0
        if (Build.VERSION.SDK_INT >= 30) {
            types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (video && !share) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        if (share && Build.VERSION.SDK_INT >= 29) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, types) else startForeground(NOTIF_ID, n)
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            if (share) app.calls.stopScreenShare()
            return START_NOT_STICKY
        }

        if (share) {
            val code = intent.getIntExtra(EXTRA_CODE, 0)
            @Suppress("DEPRECATION")
            val data: Intent? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
            else intent.getParcelableExtra(EXTRA_DATA)
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val projection = try { data?.let { mpm.getMediaProjection(code, it) } } catch (e: Exception) { Log.e(TAG, "projection", e); null }
            if (projection != null) app.calls.onProjection(projection) else app.calls.stopScreenShare()
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val TAG = "CallService"
        private const val CHANNEL = "ongoing_call"
        private const val NOTIF_ID = 777
        private const val EXTRA_SHARE = "share"
        private const val EXTRA_VIDEO = "video"
        private const val EXTRA_CODE = "code"
        private const val EXTRA_DATA = "data"

        fun update(ctx: Context, call: CallManager.Call, share: Boolean, resultCode: Int = 0, data: Intent? = null) {
            val i = Intent(ctx, CallService::class.java)
                .putExtra(EXTRA_SHARE, share)
                .putExtra(EXTRA_VIDEO, call.video)
                .putExtra(EXTRA_CODE, resultCode)
            if (data != null) i.putExtra(EXTRA_DATA, data)
            try { ctx.startForegroundService(i) } catch (e: Exception) { Log.e(TAG, "start service", e) }
        }

        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, CallService::class.java)) }
    }
}
