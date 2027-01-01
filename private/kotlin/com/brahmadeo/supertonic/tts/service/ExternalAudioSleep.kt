package com.brahmadeo.supertonic.tts.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.edit
import kotlin.math.roundToInt

/**
 * Extends Skaz's «Умный сон» / «Умная пауза» to external media apps (YouTube, Spotify, podcasts, etc.)
 * using standard Android APIs (no audio proxy / no screen capture / no root):
 *
 * - Detects active external `USAGE_MEDIA` playback via [AudioManager.AudioPlaybackCallback] (API 26+, event-driven).
 * - During Smart Sleep wind-down / fade-out, smoothly steps `STREAM_MUSIC` volume down while remembering the exact
 *   original system volume.
 * - On sleep pause, requests transient-then-full audio focus + dispatches `KEYCODE_MEDIA_PAUSE` so YouTube/Spotify
 *   pause cleanly, then abandons focus and restores the user's original system volume (never leaves the phone muted!).
 */
object ExternalAudioSleep {
    private const val TAG = "ExternalAudioSleep"
    private const val PREFS = "sleep_timer"
    const val KEY_ENABLED = "smart_sleep_external_media"
    private const val KEY_LAST_PAUSED_AT = "external_media_paused_at"
    /** The volume to give back, also after the process was killed while it was lowered. */
    private const val KEY_SAVED_VOLUME = "external_media_saved_volume"
    private const val KEY_SAVED_VOLUME_AT = "external_media_saved_volume_at"
    private const val SAVED_VOLUME_VALID_MS = 12 * 3600_000L

    private val main by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var attached = false
    @Volatile private var externalActive = false
    @Volatile private var savedOriginalVolume = -1
    @Volatile private var lastSetVolume = -1
    private var playbackCallback: Any? = null

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, true)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit { putBoolean(KEY_ENABLED, enabled) }
        val app = ctx.applicationContext
        main.post {
            if (enabled) attach(app) else {
                restoreVolume(app)
                detach(app)
                externalActive = false
            }
        }
    }

    fun isExternalActive(): Boolean = externalActive

    fun lastPausedAt(ctx: Context): Long = prefs(ctx).getLong(KEY_LAST_PAUSED_AT, 0L)

    /** Registers the event-driven AudioPlaybackCallback (API 26+) when enabled. */
    fun attach(ctx: Context) {
        if (savedOriginalVolume < 0) recoverVolume(ctx.applicationContext)
        if (attached || Build.VERSION.SDK_INT < 26 || !isEnabled(ctx)) return
        val app = ctx.applicationContext
        val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val cb = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
                evaluateConfigs(app, configs)
            }
        }
        runCatching {
            am.registerAudioPlaybackCallback(cb, main)
            playbackCallback = cb
            attached = true
            evaluateConfigs(app, am.activePlaybackConfigurations)
        }
    }

    fun detach(ctx: Context) {
        if (!attached || Build.VERSION.SDK_INT < 26) return
        val am = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val cb = playbackCallback as? AudioManager.AudioPlaybackCallback
        if (am != null && cb != null) runCatching { am.unregisterAudioPlaybackCallback(cb) }
        playbackCallback = null
        attached = false
        externalActive = false
    }

    private fun remember(ctx: Context, volume: Int) {
        savedOriginalVolume = volume
        prefs(ctx).edit { putInt(KEY_SAVED_VOLUME, volume); putLong(KEY_SAVED_VOLUME_AT, System.currentTimeMillis()) }
    }

    private fun forget(ctx: Context) {
        savedOriginalVolume = -1
        lastSetVolume = -1
        if (prefs(ctx).contains(KEY_SAVED_VOLUME)) prefs(ctx).edit { remove(KEY_SAVED_VOLUME); remove(KEY_SAVED_VOLUME_AT) }
    }

    /** The previous process died with the volume lowered. A player still sounding (its listener may be asleep) keeps the
     * low volume until it stops or the phone is used; otherwise the volume comes back now. */
    private fun recoverVolume(ctx: Context) {
        val p = prefs(ctx)
        val saved = p.getInt(KEY_SAVED_VOLUME, -1)
        if (saved < 0) return
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val age = System.currentTimeMillis() - p.getLong(KEY_SAVED_VOLUME_AT, 0L)
        if (current >= saved || age !in 0L..SAVED_VOLUME_VALID_MS) { forget(ctx); return }
        savedOriginalVolume = saved
        lastSetVolume = current
        val playing = Build.VERSION.SDK_INT >= 26 && runCatching { am.activePlaybackConfigurations.any(::isMedia) }.getOrDefault(false)
        if (!playing || !isEnabled(ctx)) restoreVolume(ctx)
    }

    /** A real player, not Skaz's own silent keep-alive track (book preparation, downloads). */
    private fun isMedia(cfg: AudioPlaybackConfiguration): Boolean =
        countsAsMedia(cfg.audioAttributes.usage, cfg.audioAttributes.contentType)

    internal fun countsAsMedia(usage: Int, contentType: Int): Boolean =
        (usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_UNKNOWN) &&
            contentType != com.brahmadeo.supertonic.tts.utils.SilentKeepAlive.CONTENT_TYPE

    private val recheck = object : Runnable {
        var ctx: Context? = null
        override fun run() {
            val app = ctx ?: return
            if (!attached || Build.VERSION.SDK_INT < 26) return
            val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            runCatching { evaluateConfigs(app, am.activePlaybackConfigurations) }
        }
    }

    /** Skaz's reading ended: a player that had been sounding with it is followed from now on. Playback changes are
     * reported once, and that one was ignored during the reading; Skaz's own track needs a moment to close. */
    fun recheckLater(ctx: Context) {
        if (!attached) return
        recheck.ctx = ctx.applicationContext
        main.removeCallbacks(recheck)
        main.postDelayed(recheck, 3_000L)
    }

    private fun evaluateConfigs(ctx: Context, configs: List<AudioPlaybackConfiguration>) {
        if (Build.VERSION.SDK_INT < 26) return
        val mediaPlaying = configs.any(::isMedia)
        // The background dissolving after the sleep timer is Skaz's own sound too.
        val skazOwn = SleepTimer.isSkazReading() || com.brahmadeo.supertonic.tts.music.BackgroundMusic.cocoonActive()
        val nowExternal = mediaPlaying && !skazOwn
        if (nowExternal == externalActive) return
        externalActive = nowExternal
        if (nowExternal) {
            Log.i(TAG, "External media playback detected; arming Smart Sleep / Smart Pause")
            SleepTimer.noteExternalMediaStarted(ctx)
        } else {
            Log.i(TAG, "External media playback ended")
            restoreVolume(ctx)
            SleepTimer.noteExternalMediaStopped()
        }
    }

    /**
     * Applies [gain] (0.05..1.0) to `STREAM_MUSIC` ONLY while external media is playing.
     * Saves the original system volume on the first reduction and restores it cleanly later.
     * If the user manually raises volume via hardware buttons, treats it as wakefulness and aborts lowering.
     */
    fun applyGain(ctx: Context, gain: Float, fading: Boolean) {
        if (!externalActive || !isEnabled(ctx)) return
        val am = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return

        // User manually turned volume up while we were lowering it -> they are awake!
        if (savedOriginalVolume >= 0 && lastSetVolume >= 0 && current > lastSetVolume) {
            Log.i(TAG, "User raised system volume ($lastSetVolume -> $current); cancelling sleep fade")
            forget(ctx)
            SleepTimer.noteUserInteraction(ctx, extendIfFading = true)
            return
        }

        if (gain >= 0.999f) {
            restoreVolume(ctx)
            return
        }
        if (savedOriginalVolume < 0) {
            if (current <= 0) return
            remember(ctx, current)
        }
        val target = computeStreamVolume(savedOriginalVolume, max, gain, fading)
        if (target != current) {
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
            lastSetVolume = target
        }
    }

    /** Restores the exact original system volume saved before Smart Sleep wind-down/fade-out. */
    fun restoreVolume(ctx: Context) {
        val original = savedOriginalVolume
        if (original < 0) return
        forget(ctx)
        val am = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max > 0) {
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, original.coerceIn(0, max), 0) }
        }
    }

    /**
     * Pauses external media players (YouTube, Spotify, podcasts) cleanly using standard AudioFocus +
     * `KEYCODE_MEDIA_PAUSE`, then releases focus and restores the user's original system volume.
     */
    fun pauseExternalPlayback(ctx: Context) {
        val app = ctx.applicationContext
        val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val restoreVol = savedOriginalVolume
        savedOriginalVolume = -1 // the saved copy goes only when the volume is back
        lastSetVolume = -1
        prefs(app).edit { putLong(KEY_LAST_PAUSED_AT, System.currentTimeMillis()) }

        // 1. Dispatch media pause key (works for YouTube / Spotify / podcasts).
        runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
        }

        // 2. Request AUDIOFOCUS_GAIN briefly so players that ignore media keys pause cleanly on focus loss.
        val focusReq: AudioFocusRequest? = if (Build.VERSION.SDK_INT >= 26) {
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener { }
                .build()
                .also { runCatching { am.requestAudioFocus(it) } }
        } else {
            @Suppress("DEPRECATION")
            runCatching { am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) }
            null
        }

        Log.i(TAG, "External media paused via AudioFocus + MEDIA_PAUSE")

        // 3. Release focus after 1.5 s and restore the user's original volume so the phone isn't left muted.
        main.postDelayed({
            if (Build.VERSION.SDK_INT >= 26 && focusReq != null) {
                runCatching { am.abandonAudioFocusRequest(focusReq) }
            }
            if (restoreVol >= 0) {
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                if (max > 0) runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, restoreVol.coerceIn(0, max), 0) }
                if (savedOriginalVolume < 0) forget(app)
            }
        }, 1800L)
    }

    /** Pure volume mapping helper for JVM tests. */
    internal fun computeStreamVolume(originalVol: Int, maxVol: Int, gain: Float, fading: Boolean): Int {
        if (originalVol <= 0 || maxVol <= 0) return 0
        val g = gain.coerceIn(0f, 1f)
        val raw = (originalVol * g).roundToInt()
        val floor = if (fading && g <= 0.12f) 0 else 1
        return raw.coerceIn(floor, originalVol.coerceAtMost(maxVol))
    }
}
