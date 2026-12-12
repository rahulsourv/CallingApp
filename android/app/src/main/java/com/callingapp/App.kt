package com.callingapp

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.callingapp.call.CallManager
import com.callingapp.data.Db
import com.callingapp.data.Prefs
import com.callingapp.data.Repo

class App : Application() {

    lateinit var prefs: Prefs; private set
    lateinit var db: Db; private set
    lateinit var repo: Repo; private set
    lateinit var calls: CallManager; private set
    lateinit var notifier: Notifier; private set

    override fun onCreate() {
        super.onCreate()
        I = this
        prefs = Prefs(this)
        db = Db(this)
        notifier = Notifier(this)
        repo = Repo(prefs, db) { m -> notifier.message(m) }
        calls = CallManager(this, repo)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            var started = 0
            override fun onActivityStarted(a: Activity) {
                if (started++ == 0) { repo.foreground = true; repo.kick(); KeepAliveService.start(this@App) }
            }
            override fun onActivityStopped(a: Activity) {
                if (--started == 0) repo.foreground = false
            }
            override fun onActivityCreated(a: Activity, b: Bundle?) = com.callingapp.ui.C.resolve(a)
            override fun onActivityResumed(a: Activity) = Unit
            override fun onActivityPaused(a: Activity) = Unit
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) = Unit
            override fun onActivityDestroyed(a: Activity) = Unit
        })
        com.callingapp.ui.C.resolve(this)
        repo.start()
        if (repo.loggedIn) fetchPushToken()
    }

    /** Ask Firebase for this phone's push token (no-op when the app was built without Firebase). */
    fun fetchPushToken() {
        try {
            com.google.firebase.messaging.FirebaseMessaging.getInstance().token
                .addOnSuccessListener { if (it.isNotEmpty()) repo.registerPush(it) }
        } catch (e: Exception) {
            android.util.Log.i("App", "push unavailable: ${e.message}")
        }
    }

    /** On logout: drop this phone's token so the old account stops getting its notifications. */
    fun dropPushToken() {
        KeepAliveService.stop(this)
        try { com.google.firebase.messaging.FirebaseMessaging.getInstance().deleteToken() } catch (_: Exception) {}
    }

    companion object {
        lateinit var I: App; private set
    }
}
