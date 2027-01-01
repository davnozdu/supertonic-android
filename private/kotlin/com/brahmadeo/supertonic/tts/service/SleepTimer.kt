package com.brahmadeo.supertonic.tts.service

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.brahmadeo.supertonic.tts.R
import com.brahmadeo.supertonic.tts.SleepTimerActivity
import com.brahmadeo.supertonic.tts.books.smart.SleepJournal
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Calendar
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * One sleep timer + Smart Pause for the built-in player and Android TTS clients (KOReader, Moon+, Readest).
 *
 * - Manual timer (minutes or end of text/queue).
 * - Smart Pause («Умная пауза»): when reading continues with the screen off and no user interaction or phone
 *   motion for [smartPauseMinutes] (default 60 min), gently fades out over 30 s and pauses so a book never
 *   runs through the night. Zero sensors or receivers stay registered when playback is idle.
 * - Soft 30 s fade-out + shake/interaction to extend (+15 min for manual timer, fresh window for Smart Pause).
 */
object SleepTimer {
    private const val TAG = "SleepTimer"
    private const val ID = 5314
    private const val SMART_ALARM_ID = 5315
    internal const val ACTION_SMART_ALARM = "com.brahmadeo.supertonic.tts.SMART_SLEEP_ALARM"
    private const val PREFS = "sleep_timer"
    private const val FADE_DURATION_MS = 30_000L
    private const val FADE_TICK_MS = 500L
    private const val WAKE_FADE_IN_MS = 1_800L
    private const val WAKE_BREAK_MS = 30 * 60_000L
    private const val EXTEND_MINUTES = 15
    private const val ACTION_LULLABY_STOP = "com.urbandroid.sleep.alarmclock.LULLABY_STOP"

    const val KEY_SMART_PAUSE = "smart_pause_enabled"
    const val KEY_SMART_PAUSE_MIN = "smart_pause_minutes"
    const val KEY_SMART_PAUSE_NIGHT = "smart_pause_night_only"
    const val KEY_SMART_SLEEP = "smart_sleep_enabled"
    const val KEY_COZY_MODE = "cozy_evening_mode"
    const val KEY_FADE = "fade_enabled"
    const val KEY_SHAKE_EXTEND = "shake_extend_enabled"
    const val KEY_SLEEP_BUFFER_MIN = "sleep_buffer_minutes"
    private const val KEY_LAST_AUTO_PAUSE = "last_auto_pause_at"
    /** Wall time of the last sign of wakefulness before that Smart Pause: the morning start must not overwrite it. */
    private const val KEY_AUTO_PAUSE_ACTIVITY = "last_auto_pause_activity_at"
    /** A reader (Moon+, Readest) never says it was paused: silent this long, its reading is over. */
    private const val IDLE_AFTER_SILENCE_MS = 20_000L
    /** The same when the reader's playback cannot be observed (unknown SDK): only its requests are seen. */
    private const val IDLE_UNTRACKED_MS = 10 * 60_000L
    /** A gap in reading shorter than this is the same unattended reading: its Smart Pause window goes on. */
    private const val SAME_READING_MS = 2 * 60_000L
    /** The voice fades to silence, the background only to this level: the «cocoon» goes on from it without a jump. */
    private const val BACKGROUND_FADE_FLOOR = 0.35f

    const val DEFAULT_SMART_PAUSE_MIN = 60
    const val DEFAULT_SLEEP_BUFFER_MIN = 5

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val bg by lazy { Executors.newSingleThreadExecutor { Thread(it, "SleepTimerBg").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } } }
    private var context: Context? = null

    // Manual timer state
    private var deadline = 0L
    private var bootWall = 0L
    private val state = MutableStateFlow("Выключен")
    val status = state.asStateFlow()
    @Volatile var blocked = false; private set
    @Volatile var finishAtEnd = false; private set

    // Smart Pause, Smart Sleep wind-down & fade state (in RAM only; cleared whenever reading stops)
    @Volatile private var fadeGainValue = 1f
    @Volatile private var windDownGainValue = 1f
    @Volatile private var wakeInGainValue = 1f
    @Volatile private var wakeInStartElapsed = 0L
    @Volatile private var lastReadingEndedElapsed = 0L
    @Volatile private var cozyModeManual = false
    @Volatile private var drowsyStreak = 0
    @Volatile private var manualWindowMs = 0L
    @Volatile private var readingActive = false
    @Volatile private var skazReading = false
    @Volatile private var externalReading = false
    @Volatile private var lastInteractionElapsed = 0L
    @Volatile private var smartDeadline = 0L
    @Volatile private var fading = false
    @Volatile private var fadeEndElapsed = 0L
    @Volatile private var fadeIsSmartPause = false
    @Volatile private var lastWatchCheckElapsed = 0L
    /** The background stays under the end of the fade and dissolves after it (see [backgroundGain]). */
    @Volatile private var cocoonAfterFade = false
    @Volatile private var lastRequestElapsed = 0L
    @Volatile private var silentSinceElapsed = 0L
    private var sounding = false

    private var activityReceiverRegistered = false
    private var sigMotionArmed = false
    private var shakeListening = false
    private var shakeHits = 0
    private var lastShakeHitElapsed = 0L

    private val expire = Runnable { checkDeadline() }
    private val smartCheck = Runnable { onSmartDeadlineReached() }
    private val fadeTick = Runnable { stepFade() }
    private val windDownTick = Runnable { stepWindDown() }
    private val wakeInTick = Runnable { stepWakeFadeIn() }
    private val idleCheck = Runnable { checkIdle() }
    private val refreshStatus = object : Runnable {
        override fun run() {
            if (deadline > 0) {
                state.value = "До остановки: ${remainingLabel()}"
                main.postDelayed(this, 60_000)
            }
        }
    }

    private val activityReceiver by lazy { object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    noteUserInteraction(ctx, extendIfFading = true)
                }
                Intent.ACTION_SCREEN_OFF -> {
                    // Screen just went off: start counting unattended time from now and arm significant motion.
                    lastInteractionElapsed = SystemClock.elapsedRealtime()
                    if (readingActive && deadline == 0L) {
                        armSignificantMotion(ctx)
                        scheduleSmartPause(ctx)
                    }
                }
                ACTION_LULLABY_STOP -> {
                    // Sleep as Android detected sleep onset while reading.
                    if (readingActive && smartPauseEnabled(ctx)) {
                        Log.i(TAG, "Received Sleep as Android lullaby stop; starting fade-out")
                        startFadeOut(ctx, isSmartPause = true)
                    }
                }
            }
        }
    } }

    private val sigMotionListener by lazy { object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            sigMotionArmed = false
            val ctx = context ?: return
            if (!readingActive) return
            main.post {
                noteUserInteraction(ctx, extendIfFading = true)
                if (readingActive && isScreenOff(ctx)) armSignificantMotion(ctx)
            }
        }
    } }

    private val shakeListener by lazy { object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (!fading) return
            val x = event.values[0]; val y = event.values[1]; val z = event.values[2]
            val delta = abs(sqrt((x * x + y * y + z * z).toDouble()).toFloat() - SensorManager.GRAVITY_EARTH)
            if (delta > 4.2f) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastShakeHitElapsed > 900L) shakeHits = 0
                shakeHits++
                lastShakeHitElapsed = now
                if (shakeHits >= 2) {
                    shakeHits = 0
                    val ctx = context ?: return
                    main.post { extendFromFade(ctx) }
                }
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    } }

    // ── Settings accessors ───────────────────────────────────────────────

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun smartPauseEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_SMART_PAUSE, true)
    fun setSmartPauseEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit { putBoolean(KEY_SMART_PAUSE, enabled) }
        main.post {
            initialize(ctx)
            if (!enabled) {
                cancelSmartPauseOnly()
            } else if (readingActive && deadline == 0L) {
                scheduleSmartPause(ctx)
            }
        }
    }

    fun smartPauseMinutes(ctx: Context): Int = prefs(ctx).getInt(KEY_SMART_PAUSE_MIN, DEFAULT_SMART_PAUSE_MIN).coerceIn(10, 240)
    fun setSmartPauseMinutes(ctx: Context, minutes: Int) {
        prefs(ctx).edit { putInt(KEY_SMART_PAUSE_MIN, minutes.coerceIn(10, 240)) }
        main.post {
            initialize(ctx)
            if (readingActive && deadline == 0L && smartPauseEnabled(ctx)) scheduleSmartPause(ctx)
        }
    }

    fun smartPauseNightOnly(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_SMART_PAUSE_NIGHT, false)
    fun setSmartPauseNightOnly(ctx: Context, nightOnly: Boolean) {
        prefs(ctx).edit { putBoolean(KEY_SMART_PAUSE_NIGHT, nightOnly) }
        main.post {
            initialize(ctx)
            if (readingActive && deadline == 0L && smartPauseEnabled(ctx)) scheduleSmartPause(ctx)
        }
    }

    fun smartSleepEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_SMART_SLEEP, true)
    fun setSmartSleepEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit { putBoolean(KEY_SMART_SLEEP, enabled) }
        main.post {
            initialize(ctx)
            if (!enabled) resetWindDown()
            else if (readingActive) scheduleWindDown()
        }
    }

    /** «Домашний уют»: мягкий тёплый тембр, приглушённые крики и без резких звуковых событий. */
    fun cozyModeEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_COZY_MODE, false).also { cozyModeManual = it }
    fun setCozyModeEnabled(ctx: Context, enabled: Boolean) {
        cozyModeManual = enabled
        prefs(ctx).edit { putBoolean(KEY_COZY_MODE, enabled) }
    }

    /** True when the listener enabled «Домашний уют» OR Smart Sleep is actively winding down into sleep. */
    fun isCozyActive(): Boolean = cozyModeManual || windDownGainValue < 0.96f || fading

    /** «Домашний уют» for the synthesis itself (level of whispers and shouts). It is part of the audio cache key, so it
     * changes only together with a tempo step and never at the start of a fade: audio made ahead stays usable. */
    fun isCozyVoice(): Boolean = cozyModeManual || speedFactor() < 1f

    fun fadeEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_FADE, true)
    fun setFadeEnabled(ctx: Context, enabled: Boolean) { prefs(ctx).edit { putBoolean(KEY_FADE, enabled) } }

    fun shakeExtendEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_SHAKE_EXTEND, true)
    fun setShakeExtendEnabled(ctx: Context, enabled: Boolean) { prefs(ctx).edit { putBoolean(KEY_SHAKE_EXTEND, enabled) } }

    fun sleepBufferMinutes(ctx: Context): Int = prefs(ctx).getInt(KEY_SLEEP_BUFFER_MIN, DEFAULT_SLEEP_BUFFER_MIN).coerceIn(0, 30)
    fun setSleepBufferMinutes(ctx: Context, minutes: Int) { prefs(ctx).edit { putInt(KEY_SLEEP_BUFFER_MIN, minutes.coerceIn(0, 30)) } }

    fun lastAutoPausedAt(ctx: Context): Long = prefs(ctx).getLong(KEY_LAST_AUTO_PAUSE, 0L)
    fun lastAutoPauseActivityAt(ctx: Context): Long = prefs(ctx).getLong(KEY_AUTO_PAUSE_ACTIVITY, 0L)

    // ── Audio gain / PCM scaling ─────────────────────────────────────────

    /** Current audio gain multiplier (1.0 normally; lowered by Smart Sleep, fade-out, or gentle morning fade-in). */
    fun audioGain(): Float = (windDownGainValue * fadeGainValue * wakeInGainValue).coerceIn(0.05f, 1f)

    /** Gain of the music and location sounds. When the timer ends in a «cocoon», they fade only to
     * [BACKGROUND_FADE_FLOOR] while the voice goes to silence, and dissolve from there. */
    fun backgroundGain(): Float {
        val fade = if (cocoonAfterFade) maxOf(fadeGainValue, BACKGROUND_FADE_FLOOR) else fadeGainValue
        return (windDownGainValue * fade * wakeInGainValue).coerceIn(0.05f, 1f)
    }

    /** Gentle lulling speech tempo during Smart Sleep wind-down: 1.0 normally, then 0.96 and 0.92. */
    fun speedFactor(): Float = computeSpeedFactor(windDownGainValue)

    /** Two steps, not a glide: the tempo is part of the audio cache key, and a new value every 30 s threw away
     * all the audio made ahead. */
    internal fun computeSpeedFactor(windDownGain: Float): Float = when {
        windDownGain >= 0.86f -> 1f
        windDownGain >= 0.66f -> 0.96f
        else -> 0.92f
    }

    fun isFading(): Boolean = fading

    /** One independent mono block (tests, single buffers); a stream goes through its own [SleepPcm]. */
    fun scalePcm16(data: ByteArray, gain: Float = audioGain(), cozy: Boolean = isCozyActive(), channels: Int = 1): ByteArray =
        SleepPcm().process(data, gain, cozy, channels) ?: data

    fun smartPauseRemainingSeconds(): Int {
        if (!readingActive || smartDeadline <= 0L) return 0
        return ((smartDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L) / 1000L).toInt()
    }

    // ── Lifecycle & manual timer ─────────────────────────────────────────

    fun initialize(ctx: Context) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { initialize(ctx) }; return }
        if (context != null) return
        context = ctx.applicationContext
        val p = prefs(ctx)
        p.edit { remove("island"); remove("camera_island"); remove("island_y") }
        val savedWall = p.getLong("bootWall", 0)
        val currentBootWall = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        deadline = if (abs(currentBootWall - savedWall) < 60_000) p.getLong("deadline", 0) else 0
        bootWall = currentBootWall
        finishAtEnd = p.getBoolean("atEnd", false) && deadline == 0L
        cozyModeManual = p.getBoolean(KEY_COZY_MODE, false)
        lastInteractionElapsed = SystemClock.elapsedRealtime()
        ExternalAudioSleep.attach(ctx.applicationContext)
        update()
    }

    fun setMinutes(ctx: Context, minutes: Int) { main.post {
        initialize(ctx); blocked = false; finishAtEnd = false
        stopFade()
        resetWindDown()
        cancelSmartPauseOnly()
        manualWindowMs = minutes.coerceIn(1, 720) * 60_000L
        deadline = SystemClock.elapsedRealtime() + manualWindowMs
        lastInteractionElapsed = SystemClock.elapsedRealtime()
        SleepJournal.noteUserActivity()
        persist(); update()
        if (readingActive && smartSleepEnabled(ctx)) scheduleWindDown()
    } }

    fun setAtEnd(ctx: Context) { main.post {
        initialize(ctx); blocked = false; deadline = 0; finishAtEnd = true
        stopFade()
        cancelSmartPauseOnly()
        lastInteractionElapsed = SystemClock.elapsedRealtime()
        SleepJournal.noteUserActivity()
        persist(); update()
    } }

    fun cancel(ctx: Context) { main.post {
        initialize(ctx); blocked = false; deadline = 0; finishAtEnd = false
        stopFade()
        persist(); update()
        if (readingActive && smartPauseEnabled(ctx)) scheduleSmartPause(ctx)
    } }

    fun manualResume() {
        blocked = false
        val now = SystemClock.elapsedRealtime()
        lastInteractionElapsed = now
        SleepJournal.noteUserActivity()
        main.post {
            if (fading) context?.let { extendFromFade(it) }
            else {
                stopFade()
                resetWindDown()
                context?.let { if (readingActive && deadline == 0L && smartPauseEnabled(it)) scheduleSmartPause(it) }
                scheduleWindDown()
            }
        }
    }

    /** A QUEUE_FLUSH of a reader. [continuing]: the next sentence of a reader that sends them one at a time (Readest) —
     * nobody touched anything, so it neither restarts the Smart Pause window nor extends a timer. */
    fun readerFlush(continuing: Boolean) { if (continuing) blocked = false else manualResume() }

    fun block() { blocked = true }

    fun isSkazReading(): Boolean = skazReading

    /** Called when book/article playback or TTS synthesis is actively running. */
    fun noteReadingActivity(ctx: Context) {
        val app = ctx.applicationContext
        lastRequestElapsed = SystemClock.elapsedRealtime()
        if (skazReading && readingActive) return
        main.post {
            initialize(app)
            skazReading = true
            externalReading = false
            if (!sounding) armIdleCheck()
            ExternalAudioSleep.restoreVolume(app)
            if (readingActive) return@post
            readingActive = true
            val now = SystemClock.elapsedRealtime()
            if (lastReadingEndedElapsed > 0L && now - lastReadingEndedElapsed >= WAKE_BREAK_MS) {
                startWakeFadeIn()
            }
            if (lastReadingEndedElapsed <= 0L || now - lastReadingEndedElapsed >= SAME_READING_MS) lastInteractionElapsed = now
            lastWatchCheckElapsed = now
            registerActivityMonitor(app)
            if (deadline == 0L && smartPauseEnabled(app)) {
                if (isScreenOff(app)) armSignificantMotion(app)
                scheduleSmartPause(app)
            }
            if (smartSleepEnabled(app)) scheduleWindDown()
        }
    }

    /** Called by [ExternalAudioSleep] when another app (YouTube, Spotify, podcasts) plays media in the background. */
    fun noteExternalMediaStarted(ctx: Context) {
        val app = ctx.applicationContext
        main.post {
            initialize(app)
            if (skazReading) return@post
            externalReading = true
            if (readingActive) return@post
            readingActive = true
            val now = SystemClock.elapsedRealtime()
            if (lastReadingEndedElapsed > 0L && now - lastReadingEndedElapsed >= WAKE_BREAK_MS) {
                startWakeFadeIn()
            }
            lastInteractionElapsed = now
            lastWatchCheckElapsed = lastInteractionElapsed
            registerActivityMonitor(app)
            if (deadline == 0L && smartPauseEnabled(app)) {
                if (isScreenOff(app)) armSignificantMotion(app)
                scheduleSmartPause(app)
            }
            if (smartSleepEnabled(app)) scheduleWindDown()
        }
    }

    fun noteExternalMediaStopped() {
        main.post {
            externalReading = false
            if (skazReading) return@post
            readingActive = false
            stopFade()
            resetWindDown()
            cancelSmartPauseOnly()
            unregisterActivityMonitor()
        }
    }

    /** Called when Skaz playback pauses or stops: releases all receivers and sensors immediately. */
    fun noteReadingStopped() {
        main.post {
            main.removeCallbacks(idleCheck)
            if (skazReading) lastReadingEndedElapsed = SystemClock.elapsedRealtime()
            skazReading = false
            context?.let { SleepJournal.flush(it) }
            if (externalReading) return@post
            readingActive = false
            val timerFade = fading && !fadeIsSmartPause && deadline > 0L
            stopFade()
            // Paused by hand in the last seconds of the timer: it still runs out, without a second fade.
            if (timerFade) {
                main.removeCallbacks(expire)
                main.postDelayed(expire, (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L) + 100L)
            }
            stopWakeFadeIn()
            resetWindDown()
            cancelSmartPauseOnly()
            unregisterActivityMonitor()
            // Another player may have been going on under the reading.
            context?.let { ExternalAudioSleep.recheckLater(it) }
        }
    }

    /** From BackgroundMusic, which follows the readers' playback callbacks: speech is sounding ([active]) or has fallen
     * silent. The only sign that Moon+ or Readest was paused. */
    internal fun noteSounding(ctx: Context, active: Boolean) {
        val app = ctx.applicationContext
        main.post {
            if (active == sounding) return@post
            sounding = active
            if (active) {
                main.removeCallbacks(idleCheck)
                if (!blocked) noteReadingActivity(app)
            } else {
                silentSinceElapsed = SystemClock.elapsedRealtime()
                if (skazReading) armIdleCheck()
            }
        }
    }

    private fun armIdleCheck(delayMs: Long = IDLE_AFTER_SILENCE_MS) {
        main.removeCallbacks(idleCheck)
        main.postDelayed(idleCheck, delayMs.coerceAtLeast(500L))
    }

    private fun checkIdle() {
        if (!skazReading || sounding) return
        val left = idleLeftMs(SystemClock.elapsedRealtime(), lastRequestElapsed, silentSinceElapsed,
            com.brahmadeo.supertonic.tts.music.BackgroundMusic.tracksReaders())
        if (left > 0L) { armIdleCheck(left); return }
        Log.i(TAG, "Reading fell silent; Smart Pause and sensors released")
        noteReadingStopped()
    }

    /** How long a silent reading still counts as going on; 0 — it is over. */
    internal fun idleLeftMs(now: Long, lastRequest: Long, silentSince: Long, tracked: Boolean): Long {
        val limit = if (tracked) IDLE_AFTER_SILENCE_MS else IDLE_UNTRACKED_MS
        return (maxOf(lastRequest, silentSince) + limit - now).coerceAtLeast(0L)
    }

    /** Called on user interaction (screen on, KOReader tap/page turn, manual resume, phone movement). */
    fun noteUserInteraction(ctx: Context, extendIfFading: Boolean = true) {
        val app = ctx.applicationContext
        lastInteractionElapsed = SystemClock.elapsedRealtime()
        SleepJournal.noteUserActivity()
        main.post {
            initialize(app)
            resetWindDown()
            if (fading && extendIfFading) {
                extendFromFade(app)
            } else if (readingActive && deadline == 0L && smartPauseEnabled(app)) {
                scheduleSmartPause(app)
            }
            if (readingActive && smartSleepEnabled(app)) scheduleWindDown()
        }
    }

    /** Extends an active manual timer (+15 min) or resets Smart Pause when user responds during fade-out. */
    fun extendFromFade(ctx: Context) {
        val app = ctx.applicationContext
        main.post {
            initialize(app)
            val wasSmart = fadeIsSmartPause
            stopFade()
            // Shaken awake: volume and tempo come back too, and the wind-down (stopped by the fade) starts over.
            resetWindDown()
            scheduleWindDown()
            lastInteractionElapsed = SystemClock.elapsedRealtime()
            SleepJournal.noteUserActivity()
            if (!wasSmart && deadline > 0L) {
                deadline = SystemClock.elapsedRealtime() + EXTEND_MINUTES * 60_000L
                persist(); update()
                Log.i(TAG, "Sleep timer extended by $EXTEND_MINUTES min")
            } else if (readingActive && smartPauseEnabled(app)) {
                scheduleSmartPause(app)
                Log.i(TAG, "Smart Pause reset after user response")
            }
        }
    }

    fun remainingLabel(): String = if (deadline > 0) "${((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0) + 59_999) / 60_000} мин." else ""
    fun completedText() { main.post { if (finishAtEnd) fire(isSmartPause = false) } }

    fun checkDeadline() {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { checkDeadline() }; return }
        val ctx = context ?: return
        if (deadline <= 0L) return
        val remaining = deadline - SystemClock.elapsedRealtime()
        if (remaining <= 0L) {
            fire(isSmartPause = false)
        } else if (remaining <= FADE_DURATION_MS && !fading) {
            // Nothing sounds: nothing to fade, the timer just runs out.
            if (fadeEnabled(ctx) && readingActive) startFadeOut(ctx, isSmartPause = false, durationMs = remaining)
            else { main.removeCallbacks(expire); main.postDelayed(expire, remaining + 100L) }
        }
    }

    // ── Smart Pause scheduling & Watch early-stop check ──────────────────

    private fun scheduleSmartPause(ctx: Context) {
        main.removeCallbacks(smartCheck)
        cancelSmartAlarm(ctx)
        if (!readingActive || deadline > 0L || !smartPauseEnabled(ctx)) {
            smartDeadline = 0L
            return
        }
        val windowMs = smartPauseMinutes(ctx) * 60_000L
        val target = lastInteractionElapsed + windowMs
        smartDeadline = target
        val now = SystemClock.elapsedRealtime()
        val fadeLead = if (fadeEnabled(ctx)) FADE_DURATION_MS else 0L
        val delay = (target - fadeLead - now).coerceAtLeast(1_000L)
        main.postDelayed(smartCheck, delay)
        // Schedule an AlarmManager wakeup so OxygenOS/Doze cannot freeze Smart Pause or YouTube watch checks.
        val alarmWakeMs = if (externalReading) minOf(delay, 15 * 60_000L) else delay
        scheduleSmartAlarm(ctx, now + alarmWakeMs)
    }

    private fun cancelSmartPauseOnly() {
        main.removeCallbacks(smartCheck)
        smartDeadline = 0L
        context?.let { cancelSmartAlarm(it) }
    }

    private fun smartAlarmIntent(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx, SMART_ALARM_ID, Intent(ctx, SleepTimerReceiver::class.java).setAction(ACTION_SMART_ALARM),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun scheduleSmartAlarm(ctx: Context, triggerAtElapsed: Long) {
        runCatching {
            val alarm = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarm.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsed, smartAlarmIntent(ctx))
        }
    }

    private fun cancelSmartAlarm(ctx: Context) {
        runCatching {
            val alarm = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarm.cancel(smartAlarmIntent(ctx))
        }
    }

    /** Woken by [SleepTimerReceiver] even if OxygenOS froze background Handlers (e.g. during YouTube playback). */
    fun onSmartAlarm(ctx: Context) {
        main.post {
            initialize(ctx)
            if (!readingActive || deadline > 0L || !smartPauseEnabled(ctx)) return@post
            maybeCheckWatchWhileReading(ctx)
            onSmartDeadlineReached()
        }
    }

    private fun startWakeFadeIn() {
        main.removeCallbacks(wakeInTick)
        wakeInStartElapsed = SystemClock.elapsedRealtime()
        wakeInGainValue = 0.25f
        main.post(wakeInTick)
    }

    private fun stepWakeFadeIn() {
        val elapsed = SystemClock.elapsedRealtime() - wakeInStartElapsed
        if (elapsed >= WAKE_FADE_IN_MS) {
            wakeInGainValue = 1f
            com.brahmadeo.supertonic.tts.music.BackgroundMusic.refreshVolume()
            return
        }
        val t = (elapsed.toFloat() / WAKE_FADE_IN_MS.toFloat()).coerceIn(0f, 1f)
        wakeInGainValue = (0.25f + 0.75f * t).coerceIn(0.25f, 1f)
        com.brahmadeo.supertonic.tts.music.BackgroundMusic.refreshVolume()
        main.postDelayed(wakeInTick, 100L)
    }

    private fun stopWakeFadeIn() {
        main.removeCallbacks(wakeInTick)
        wakeInGainValue = 1f
    }

    private fun onSmartDeadlineReached() {
        val ctx = context ?: return
        if (!readingActive || deadline > 0L || !smartPauseEnabled(ctx)) {
            smartDeadline = 0L
            return
        }
        // Respect «Только ночью (22:00–07:00)» when enabled.
        if (smartPauseNightOnly(ctx) && !isNightHour()) {
            // Re-check later rather than firing during daytime.
            lastInteractionElapsed = SystemClock.elapsedRealtime()
            scheduleSmartPause(ctx)
            return
        }
        // If screen is currently on, the listener is actively looking at the phone: postpone.
        if (!isScreenOff(ctx)) {
            lastInteractionElapsed = SystemClock.elapsedRealtime()
            scheduleSmartPause(ctx)
            return
        }
        val now = SystemClock.elapsedRealtime()
        val windowMs = smartPauseMinutes(ctx) * 60_000L
        val fadeLead = if (fadeEnabled(ctx)) FADE_DURATION_MS else 0L
        val idleMs = now - lastInteractionElapsed
        if (idleMs + fadeLead + 1_000L < windowMs) {
            scheduleSmartPause(ctx)
            return
        }
        if (fadeEnabled(ctx)) {
            startFadeOut(ctx, isSmartPause = true, durationMs = FADE_DURATION_MS)
        } else {
            fire(isSmartPause = true)
        }
    }

    /**
     * Multi-sensor Health Connect check during unattended reading (screen off >= 15 min, every 10 min):
     *  - AWAKE (steps or active HR) -> restores full volume and postpones Smart Pause.
     *  - DROWSY (calm resting-adjacent HR, 0 steps) -> «Умный сон» gently steps volume down (0.82 -> 0.68 -> 0.58)
     *    so the listener drifts off comfortably.
     *  - LIKELY_ASLEEP (sleep stage or sustained resting HR with 0 steps) -> smooth fade-out and pause.
     */
    fun maybeCheckWatchWhileReading(ctx: Context) {
        if (!readingActive || fading) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastInteractionElapsed < 15 * 60_000L) return
        if (now - lastWatchCheckElapsed < 10 * 60_000L) return
        if ((!smartPauseEnabled(ctx) && !smartSleepEnabled(ctx)) || !WatchSleep.hasPermission(ctx)) return
        if (!isScreenOff(ctx)) return
        lastWatchCheckElapsed = now
        val app = ctx.applicationContext
        val readingStartedWall = System.currentTimeMillis() - (now - lastInteractionElapsed)
        bg.execute {
            val assessment = WatchSleep.assessLiveState(app, readingStartedWall)
            main.post {
                if (!readingActive || fading) return@post
                when (assessment.state) {
                    WatchSleep.LiveState.AWAKE -> {
                        Log.i(TAG, "Health Connect says awake (${assessment.reason}); restoring volume & postponing Smart Pause")
                        drowsyStreak = 0
                        resetWindDown()
                        scheduleWindDown()
                        lastInteractionElapsed = SystemClock.elapsedRealtime()
                        if (deadline == 0L && smartPauseEnabled(app)) scheduleSmartPause(app)
                    }
                    WatchSleep.LiveState.DROWSY -> {
                        if (smartSleepEnabled(app) && isScreenOff(app)) {
                            drowsyStreak = (drowsyStreak + 1).coerceAtMost(4)
                            Log.i(TAG, "Health Connect says drowsy (${assessment.reason}); softening volume (step=$drowsyStreak)")
                            applyWindDown(app)
                        }
                    }
                    WatchSleep.LiveState.LIKELY_ASLEEP -> {
                        if (deadline == 0L && smartPauseEnabled(app) && isScreenOff(app) &&
                            (!smartPauseNightOnly(app) || isNightHour())) {
                            Log.i(TAG, "Health Connect says asleep (${assessment.reason}); starting fade-out")
                            startFadeOut(app, isSmartPause = true)
                        } else if (smartSleepEnabled(app) && isScreenOff(app)) {
                            drowsyStreak = 4
                            applyWindDown(app)
                        }
                    }
                    WatchSleep.LiveState.UNKNOWN -> Unit
                }
            }
        }
    }

    // ── Smart Sleep gradual wind-down ────────────────────────────────────

    /** Pure calculation of Smart Sleep gentle wind-down multiplier (0.55..1.0) before the final fade-out. */
    internal fun computeWindDownGain(
        remainingMs: Long,
        totalWindowMs: Long,
        drowsySteps: Int,
    ): Float {
        var timeGain = 1f
        if (totalWindowMs >= 15 * 60_000L && remainingMs > 0L) {
            val windSpan = minOf(10 * 60_000L, totalWindowMs / 4L)
            if (remainingMs < windSpan && windSpan > 0L) {
                val frac = (remainingMs.toFloat() / windSpan.toFloat()).coerceIn(0f, 1f)
                // Gently glide from 1.0 down to 0.62 over the final windSpan before the final 30 s fade-out.
                timeGain = 0.62f + 0.38f * frac
            }
        }
        val watchGain = when (drowsySteps.coerceAtLeast(0)) {
            0 -> 1f
            1 -> 0.82f
            2 -> 0.70f
            3 -> 0.62f
            else -> 0.56f
        }
        return minOf(timeGain, watchGain).coerceIn(0.55f, 1f)
    }

    private fun scheduleWindDown() {
        main.removeCallbacks(windDownTick)
        val ctx = context ?: return
        if (!readingActive || !smartSleepEnabled(ctx)) return
        main.postDelayed(windDownTick, 30_000L)
    }

    private fun stepWindDown() {
        val ctx = context ?: return
        if (!readingActive || !smartSleepEnabled(ctx) || fading) return
        applyWindDown(ctx)
        // Also drive watch checks when external media (YouTube) is playing without Skaz TTS synthesis calls.
        maybeCheckWatchWhileReading(ctx)
        main.postDelayed(windDownTick, 30_000L)
    }

    private fun applyWindDown(ctx: Context) {
        if (!isScreenOff(ctx)) {
            if (windDownGainValue < 0.999f) {
                windDownGainValue = 1f
                com.brahmadeo.supertonic.tts.music.BackgroundMusic.refreshVolume()
                ExternalAudioSleep.restoreVolume(ctx)
            }
            return
        }
        val now = SystemClock.elapsedRealtime()
        val (rem, total) = when {
            deadline > 0L -> (deadline - now) to (if (manualWindowMs > 0L) manualWindowMs else 30 * 60_000L)
            smartDeadline > 0L -> (smartDeadline - now) to (smartPauseMinutes(ctx) * 60_000L)
            else -> 0L to 0L
        }
        val next = computeWindDownGain(rem, total, drowsyStreak)
        if (abs(next - windDownGainValue) >= 0.01f) {
            windDownGainValue = next
            com.brahmadeo.supertonic.tts.music.BackgroundMusic.refreshVolume()
            if (externalReading) ExternalAudioSleep.applyGain(ctx, audioGain(), fading = false)
        }
    }

    private fun resetWindDown() {
        main.removeCallbacks(windDownTick)
        drowsyStreak = 0
        val changed = windDownGainValue < 0.999f
        windDownGainValue = 1f
        if (changed) com.brahmadeo.supertonic.tts.music.BackgroundMusic.refreshVolume()
        context?.let { ExternalAudioSleep.restoreVolume(it) }
    }

    // ── Smooth fade-out + shake-to-extend ────────────────────────────────

    private fun startFadeOut(ctx: Context, isSmartPause: Boolean, durationMs: Long = FADE_DURATION_MS) {
        if (fading) return
        fading = true
        fadeIsSmartPause = isSmartPause
        val dur = durationMs.coerceIn(2_000L, FADE_DURATION_MS)
        fadeEndElapsed = SystemClock.elapsedRealtime() + dur
        fadeGainValue = 1f
        cocoonAfterFade = smartSleepEnabled(ctx) && !externalReading
        if (shakeExtendEnabled(ctx)) startShakeDetector(ctx)
        main.removeCallbacks(fadeTick)
        main.post(fadeTick)
        Log.i(TAG, "Fade-out started (${dur}ms, smartPause=$isSmartPause)")
    }

    private fun stepFade() {
        if (!fading) return
        val remaining = fadeEndElapsed - SystemClock.elapsedRealtime()
        if (remaining <= 0L) {
            val wasSmart = fadeIsSmartPause
            fire(isSmartPause = wasSmart)
            return
        }
        val t = (remaining.toFloat() / FADE_DURATION_MS.toFloat()).coerceIn(0f, 1f)
        // Smooth curve: audible fade without sudden drop at the start.
        fadeGainValue = (0.05f + 0.95f * t * t).coerceIn(0.05f, 1f)
        com.brahmadeo.supertonic.tts.music.BackgroundMusic.refreshVolume()
        if (externalReading) context?.let { ExternalAudioSleep.applyGain(it, audioGain(), fading = true) }
        main.postDelayed(fadeTick, FADE_TICK_MS)
    }

    private fun stopFade(restoreExternalVolume: Boolean = true) {
        main.removeCallbacks(fadeTick)
        val wasFading = fading || fadeGainValue < 0.999f
        fading = false
        fadeEndElapsed = 0L
        fadeGainValue = 1f
        cocoonAfterFade = false
        stopShakeDetector()
        if (wasFading) com.brahmadeo.supertonic.tts.music.BackgroundMusic.refreshVolume()
        if (restoreExternalVolume) context?.let { ExternalAudioSleep.restoreVolume(it) }
    }

    private fun fire(isSmartPause: Boolean) {
        val ctx = context
        val wasExternal = externalReading || ExternalAudioSleep.isExternalActive()
        val wasSkaz = skazReading
        // The background sounding now dissolves from its present level; started before the gains go back to 1, so
        // nothing jumps. Nothing sounding — nothing to add in the night.
        val cocoon = ctx != null && smartSleepEnabled(ctx) && !wasExternal &&
            com.brahmadeo.supertonic.tts.music.BackgroundMusic.sleepCocoonTail(120_000L, minOf(backgroundGain(), BACKGROUND_FADE_FLOOR))
        deadline = 0; finishAtEnd = false; blocked = true
        // Keep saved external volume for pauseExternalPlayback() so it restores only AFTER YouTube is paused.
        stopFade(restoreExternalVolume = !wasExternal)
        cancelSmartPauseOnly()
        if (wasSkaz) lastReadingEndedElapsed = SystemClock.elapsedRealtime()
        readingActive = false
        skazReading = false
        externalReading = false
        unregisterActivityMonitor()
        if (isSmartPause && ctx != null) {
            val now = System.currentTimeMillis()
            prefs(ctx).edit {
                putLong(KEY_LAST_AUTO_PAUSE, now)
                putLong(KEY_AUTO_PAUSE_ACTIVITY, now - (SystemClock.elapsedRealtime() - lastInteractionElapsed).coerceAtLeast(0L))
            }
        }
        persist(); update()
        state.value = if (isSmartPause) "Умная пауза: воспроизведение остановлено" else "Воспроизведение остановлено таймером"
        if (ctx != null) {
            if (wasExternal) ExternalAudioSleep.pauseExternalPlayback(ctx)
            if (wasSkaz || !wasExternal) ReadingControls.pause(ctx, keepCocoon = cocoon)
        }
        Log.i(TAG, "Expired (smartPause=$isSmartPause, external=$wasExternal): playback paused")
    }

    // ── Sensors & BroadcastReceiver (only while reading is active) ───────

    private fun registerActivityMonitor(ctx: Context) {
        if (activityReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(ACTION_LULLABY_STOP)
        }
        runCatching {
            ContextCompat.registerReceiver(ctx, activityReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
            activityReceiverRegistered = true
        }
    }

    private fun unregisterActivityMonitor() {
        val ctx = context ?: return
        disarmSignificantMotion(ctx)
        stopShakeDetector()
        if (!activityReceiverRegistered) return
        runCatching { ctx.unregisterReceiver(activityReceiver) }
        activityReceiverRegistered = false
    }

    private fun armSignificantMotion(ctx: Context) {
        if (sigMotionArmed) return
        runCatching {
            val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
            val sensor = sm.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) ?: return
            if (sm.requestTriggerSensor(sigMotionListener, sensor)) sigMotionArmed = true
        }
    }

    private fun disarmSignificantMotion(ctx: Context) {
        if (!sigMotionArmed) return
        sigMotionArmed = false
        runCatching {
            val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
            val sensor = sm.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) ?: return
            sm.cancelTriggerSensor(sigMotionListener, sensor)
        }
    }

    private fun startShakeDetector(ctx: Context) {
        if (shakeListening) return
        runCatching {
            val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
            val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
            shakeHits = 0
            if (sm.registerListener(shakeListener, accel, SensorManager.SENSOR_DELAY_UI)) {
                shakeListening = true
            }
        }
    }

    private fun stopShakeDetector() {
        if (!shakeListening) return
        shakeListening = false
        val ctx = context ?: return
        runCatching {
            val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
            sm.unregisterListener(shakeListener)
        }
    }

    private fun isScreenOff(ctx: Context): Boolean {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return !pm.isInteractive
    }

    internal fun isNightHour(hour24: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)): Boolean =
        hour24 >= 22 || hour24 < 7

    // ── Persistence & notification ───────────────────────────────────────

    private fun persist() {
        context?.let { ctx ->
            prefs(ctx).edit {
                putLong("deadline", deadline); putLong("bootWall", bootWall); putBoolean("atEnd", finishAtEnd)
            }
        }
    }

    fun settingsIntent(ctx: Context): PendingIntent = PendingIntent.getActivity(ctx, ID,
        Intent(ctx, SleepTimerActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun update() {
        val ctx = context ?: return
        main.removeCallbacks(expire)
        main.removeCallbacks(refreshStatus)
        val alarm = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val trigger = PendingIntent.getBroadcast(ctx, ID, Intent(ctx, SleepTimerReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        alarm.cancel(trigger)
        val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (deadline == 0L && !finishAtEnd) { state.value = "Выключен"; manager.cancel(ID); return }
        if (deadline > 0) {
            val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            state.value = "До остановки: ${(remaining + 59_999) / 60_000} мин."
            val fadeLead = if (fadeEnabled(ctx)) FADE_DURATION_MS else 0L
            val wakeIn = (remaining - fadeLead).coerceAtLeast(0L)
            main.postDelayed(expire, wakeIn)
            main.postDelayed(refreshStatus, minOf(remaining, 60_000))
            alarm.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + wakeIn, trigger)
        } else state.value = "До конца текста / очереди Skaz"
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel("sleep_timer", "Таймер сна", NotificationManager.IMPORTANCE_LOW))
        val builder = NotificationCompat.Builder(ctx, "sleep_timer")
            .setSmallIcon(R.mipmap.ic_launcher).setContentTitle("Таймер сна · Skaz")
            .setContentText(state.value).setContentIntent(settingsIntent(ctx)).setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_recent_history, "Изменить таймер", settingsIntent(ctx))
        if (deadline > 0) builder.setWhen(System.currentTimeMillis() + (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            .setUsesChronometer(true).setChronometerCountDown(true)
        runCatching { manager.notify(ID, builder.build()) }
    }
}

class SleepTimerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        SleepTimer.initialize(context)
        if (intent.action == SleepTimer.ACTION_SMART_ALARM) SleepTimer.onSmartAlarm(context)
        else SleepTimer.checkDeadline()
    }
}
