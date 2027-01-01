package com.brahmadeo.supertonic.tts.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log

/** Keeps Skaz awake while the user is on ChatGPT's sign-in page: the browser answers to a port the app listens on. */
class SignInService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("signin", "Вход в аккаунт", NotificationManager.IMPORTANCE_LOW))
        val note = Notification.Builder(this, "signin").setSmallIcon(android.R.drawable.ic_lock_lock).setContentTitle("Ждём вход в ChatGPT").setOngoing(true).build()
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(5421, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE) else startForeground(5421, note)
        } catch (e: RuntimeException) { Log.w("SignInService", "cannot start", e); stopSelf() }
        return START_NOT_STICKY
    }

    // About three minutes. After that the answer waits until the user comes back to Skaz.
    override fun onTimeout(startId: Int) = stopSelf()

    companion object {
        fun during(context: Context, on: Boolean) {
            val intent = Intent(context, SignInService::class.java)
            if (!on) { context.stopService(intent); return }
            try { context.startForegroundService(intent) } catch (e: RuntimeException) { Log.w("SignInService", "not now", e) }
        }
    }
}
