package com.brahmadeo.supertonic.tts.service

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import com.brahmadeo.supertonic.tts.music.BackgroundMusic
import com.brahmadeo.supertonic.tts.utils.SilentKeepAlive

/** What the guard holds at a moment of a reading (see [ReadingGuard]). */
internal enum class GuardState { READING, PAUSED, OVER;
    companion object {
        /** The wake lock outlives a request by this much: a phrase queued by the reader is longer than one synthesis. */
        const val AWAKE_MS = 90_000L
        /** After a pause the service stays: in the background a new one may be forbidden to start. It costs nothing. */
        const val KEEP_MS = 10 * 60_000L
        fun of(sinceRequestMs: Long, sounding: Boolean) = when {
            sinceRequestMs < AWAKE_MS || (sounding && sinceRequestMs < KEEP_MS) -> READING
            sinceRequestMs < KEEP_MS -> PAUSED
            else -> OVER
        }
    }
}

/** Reading by another app (Moon+, KOReader, Readest…): the engine has only that app's importance, and with the reader in
 * the background a phone short of memory slows both down, freezes or closes them. While text keeps coming Skaz holds a
 * foreground service of its own (the same «быстрое чтение» notification) and a wake lock, so that synthesis does not
 * stall between phrases with the screen off; on firmwares that freeze any app that is not playing — the silent track too.
 * Everything ends by itself after the reading. */
object ReadingGuard {
    const val KEY = "reading_guard"
    private const val TAG = "ReadingGuard"
    private const val READER_KEY = "last_reader_package"
    private const val TICK_MS = 30_000L
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var lastRequest = 0L
    @Volatile private var lastUid = -1
    @Volatile internal var service: ReadingGuardService? = null
    private var app: Context? = null
    private var wake: PowerManager.WakeLock? = null
    private var silent = false
    private var ticking = false
    private var awake = false
    private var retryAt = 0L

    private fun prefs(context: Context) = context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE)
    fun enabled(context: Context) = prefs(context).getBoolean(KEY, true)

    /** A reader's synthesis request: once per phrase, from the synthesis thread. */
    fun reading(context: Context, uid: Int) {
        if (!enabled(context)) return
        lastRequest = SystemClock.elapsedRealtime()
        val ctx = context.applicationContext
        if (uid != lastUid && uid != ctx.applicationInfo.uid) {
            lastUid = uid
            val name = runCatching { ctx.packageManager.getPackagesForUid(uid)?.firstOrNull() }.getOrNull()
            if (name != null && name != prefs(ctx).getString(READER_KEY, null)) prefs(ctx).edit().putString(READER_KEY, name).apply()
        }
        main.post {
            app = ctx
            if (!awake || service == null) hold(ctx)
            if (!ticking) { ticking = true; main.postDelayed(tick, TICK_MS) }
        }
    }

    private fun hold(ctx: Context) {
        awake = true
        val now = SystemClock.elapsedRealtime()
        runCatching {
            val lock = wake ?: ctx.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Skaz:Reading").apply { setReferenceCounted(false) }.also { wake = it }
            lock.acquire(GuardState.AWAKE_MS + TICK_MS)
        }.onFailure { Log.w(TAG, "wake lock: ${it.message}") }
        if (!silent && SilentKeepAlive.needed()) { silent = true; SilentKeepAlive.start() }
        if (service == null && now >= retryAt) {
            // Not startForegroundService: where the system refuses the foreground, nothing must crash.
            retryAt = now + 60_000L
            runCatching { ctx.startService(Intent(ctx, ReadingGuardService::class.java)) }
                .onFailure { Log.i(TAG, "service not allowed now: ${it.javaClass.simpleName}") }
        }
    }

    private fun letGo() {
        awake = false
        runCatching { wake?.takeIf { it.isHeld }?.release() }
        if (silent) { silent = false; SilentKeepAlive.stop() }
    }

    private val tick = object : Runnable {
        override fun run() {
            val ctx = app ?: return
            val state = if (!enabled(ctx)) GuardState.OVER else
                GuardState.of(SystemClock.elapsedRealtime() - lastRequest, BackgroundMusic.quietMs() == 0L)
            when (state) {
                GuardState.READING -> hold(ctx)
                GuardState.PAUSED -> letGo()
                GuardState.OVER -> { letGo(); service?.finish(); ticking = false; retryAt = 0L; return }
            }
            main.postDelayed(this, TICK_MS)
        }
    }

    // ── What the settings screen shows ──────────────────────────────────────

    fun unrestricted(context: Context, name: String) =
        runCatching { context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(name) }.getOrDefault(true)

    /** The app that read through Skaz last: package and name; null when none is known or it is gone. */
    fun reader(context: Context): Pair<String, String>? {
        val name = prefs(context).getString(READER_KEY, null) ?: return null
        return runCatching {
            val pm = context.packageManager
            name to pm.getApplicationLabel(pm.getApplicationInfo(name, 0)).toString()
        }.getOrNull()
    }

    /** How many times in a week the system closed Skaz by itself; -1 — this Android does not tell. */
    fun closedBySystem(context: Context): Int {
        if (Build.VERSION.SDK_INT < 30) return -1
        val week = System.currentTimeMillis() - 7 * 24 * 3600_000L
        val reasons = setOf(ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_SIGNALED,
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE, ApplicationExitInfo.REASON_OTHER, 14 /* REASON_FREEZER */)
        return runCatching {
            context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 0)
                .count { it.timestamp > week && it.processName == context.packageName && it.reason in reasons }
        }.getOrDefault(-1)
    }
}

class ReadingGuardService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ServiceCompat.startForeground(this, ReadingControls.NOTIFICATION, ReadingControls.notification(this),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
            ReadingGuard.service = this
        } catch (e: Exception) {
            // Android 12+: started too far in the background. The next phrase after a minute tries again.
            Log.i("ReadingGuard", "foreground not allowed now: ${e.javaClass.simpleName}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** The reading is over: the notification with the controls stays, as before. */
    fun finish() {
        ReadingGuard.service = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    override fun onDestroy() {
        if (ReadingGuard.service === this) ReadingGuard.service = null
        super.onDestroy()
    }
}
