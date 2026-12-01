package com.brahmadeo.supertonic.tts.spatial

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import java.io.File

/** Main-thread facade for the existing background fades, timer and pause/stop controls.
 * Headphone mode uses decoded PCM + our binaural processor. Ordinary mode keeps MediaPlayer.
 * Neither backend requests focus or owns a media session: the reader remains in control. */
@androidx.media3.common.util.UnstableApi
internal class SoundPlayer(private val ctx: Context, music: Boolean = false, angle: Float? = null, toAngle: Float? = null,
                           fromNear: Float = 1f, toNear: Float = fromNear) {
    private val processor = SceneAudioProcessor(ctx, music, angle, toAngle, fromNear, toNear)
    private var native: MediaPlayer? = null
    private var exo: ExoPlayer? = null
    private var source = ""
    private var knownDuration = 0
    private var released = false
    private var ready = false
    private var preparedNotified = false
    private var wantsPlay = false
    private var loop = false
    private var left = 1f
    private var right = 1f
    private var preparedListener: ((SoundPlayer) -> Unit)? = null
    private var completionListener: ((SoundPlayer) -> Unit)? = null
    private var seekListener: ((SoundPlayer) -> Unit)? = null
    private var errorListener: ((SoundPlayer, Int, Int) -> Boolean)? = null
    private var attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private var wake = false
    val audioSessionId: Int
    init {
        val session = (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager).generateAudioSessionId()
        if (HeadphoneScene.background(ctx)) {
            try {
                val factory = object : DefaultRenderersFactory(ctx) {
                    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean): AudioSink =
                        DefaultAudioSink.Builder(context).setEnableFloatOutput(false).setAudioProcessors(arrayOf(processor)).build()
                }
                exo = ExoPlayer.Builder(ctx, factory).build().also { p ->
                    p.setAudioSessionId(session)
                    p.addListener(object : Player.Listener {
                        override fun onPlaybackStateChanged(state: Int) {
                            if (released) return
                            if (state == Player.STATE_READY && !ready) { ready = true; notifyPrepared() }
                            if (state == Player.STATE_ENDED) { wantsPlay = false; completionListener?.invoke(this@SoundPlayer) }
                        }
                        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                            if (!released && reason == Player.DISCONTINUITY_REASON_SEEK) seekListener?.invoke(this@SoundPlayer)
                        }
                        override fun onPlayerError(error: PlaybackException) {
                            if (!released) {
                                android.util.Log.w("HeadphoneScene", "Spatial decoder unavailable; using ordinary playback (${error.errorCode})")
                                fallback()
                            }
                        }
                    })
                    p.setAudioAttributes(androidx.media3.common.AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).setSpatializationBehavior(C.SPATIALIZATION_BEHAVIOR_NEVER)
                        .setIsContentSpatialized(true).build(), false)
                }
            } catch (_: Exception) { exo?.release(); exo = null }
        }
        if (exo == null) native = MediaPlayer().also { if (session > 0) it.audioSessionId = session; wire(it) }
        audioSessionId = native?.audioSessionId ?: session
    }
    private fun wire(p: MediaPlayer) {
        p.setOnPreparedListener { if (!released) { ready = true; notifyPrepared(); if (wantsPlay) play(p) } }
        p.setOnCompletionListener { if (!released) { wantsPlay = false; completionListener?.invoke(this) } }
        p.setOnSeekCompleteListener { if (!released) seekListener?.invoke(this) }
        p.setOnErrorListener { _, what, extra -> if (!released) errorListener?.invoke(this, what, extra) ?: true else true }
    }
    private fun fallback() {
        val position = currentPosition
        runCatching { exo?.release() }; exo = null; ready = false; preparedNotified = false
        var created: MediaPlayer? = null
        try {
            val p = MediaPlayer()
            created = p
            if (audioSessionId > 0) p.audioSessionId = audioSessionId
            wire(p); p.setAudioAttributes(attributes)
            if (wake) p.setWakeMode(ctx, android.os.PowerManager.PARTIAL_WAKE_LOCK)
            p.isLooping = loop; p.setVolume(left, right)
            p.setOnPreparedListener { if (!released) {
                ready = true
                if (position > 0) p.seekTo(position)
                notifyPrepared()
                if (wantsPlay) play(p)
            } }
            p.setDataSource(source); p.prepareAsync()
            native = p
        } catch (_: Exception) {
            runCatching { created?.release() }
            errorListener?.invoke(this, -1, 0)
        }
    }
    fun setAudioAttributes(value: AudioAttributes) { attributes = value; native?.setAudioAttributes(value) }
    fun setWakeMode(context: Context, mode: Int) { wake = true; native?.setWakeMode(context, mode); exo?.setWakeMode(C.WAKE_MODE_LOCAL) }
    fun setDataSource(path: String) { source = path; native?.setDataSource(path); exo?.setMediaItem(MediaItem.fromUri(Uri.fromFile(File(path)))) }
    fun prepare() {
        knownDuration = (com.brahmadeo.supertonic.tts.ambience.AudioDuration.of(File(source)) * 1000).toInt()
        native?.let { it.prepare(); ready = true; notifyPrepared() }; exo?.prepare()
    }
    fun prepareAsync() { native?.prepareAsync(); exo?.prepare() }
    private fun notifyPrepared() {
        val listener = preparedListener
        if (!released && ready && !preparedNotified && listener != null) { preparedNotified = true; listener(this) }
    }
    fun setOnPreparedListener(value: ((SoundPlayer) -> Unit)?) { preparedListener = value; notifyPrepared() }
    fun setOnCompletionListener(value: ((SoundPlayer) -> Unit)?) { completionListener = value }
    fun setOnSeekCompleteListener(value: ((SoundPlayer) -> Unit)?) { seekListener = value }
    fun setOnErrorListener(value: ((SoundPlayer, Int, Int) -> Boolean)?) { errorListener = value }
    fun setVolume(l: Float, r: Float) {
        if (released) return
        left = l; right = r
        native?.setVolume(l, r)
        // Overall fades use ExoPlayer.volume; only channel balance is applied inside the PCM processor.
        val g = maxOf(l, r)
        exo?.volume = g.coerceIn(0f, 1f)
        processor.leftGain = if (g > 0f) l / g else 1f
        processor.rightGain = if (g > 0f) r / g else 1f
    }
    var isLooping: Boolean
        get() = loop
        set(value) { loop = value; native?.isLooping = value; exo?.repeatMode = if (value) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF }
    val duration get() = (if (ready) native?.duration else null) ?: exo?.duration?.takeIf { it != C.TIME_UNSET }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: knownDuration
    val currentPosition get() = (if (ready) native?.currentPosition else null) ?: exo?.currentPosition?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0
    // Treat a buffering player with a pending start as playing too: a pause must cancel that pending start.
    val isPlaying get() = wantsPlay && !released
    fun seekTo(ms: Int) { native?.seekTo(ms); exo?.seekTo(ms.toLong()) }
    fun start() { if (released) return; wantsPlay = true; if (ready) native?.let { play(it) }; exo?.play() }

    /** Varispeed (speed and pitch together, like a tape): a repeated sound is never exactly the same take. */
    var rate = 1f
        set(value) {
            field = value.coerceIn(0.8f, 1.25f)
            exo?.playbackParameters = androidx.media3.common.PlaybackParameters(field, field)
        }
    /** MediaPlayer starts playing when given a non-zero speed, so the rate goes in at start. */
    private fun play(p: MediaPlayer) {
        if (rate == 1f) { p.start(); return }
        runCatching { p.playbackParams = android.media.PlaybackParams().setSpeed(rate).setPitch(rate) }
            .onFailure { p.start() }
    }
    fun pause() { if (released) return; wantsPlay = false; if (ready) native?.pause(); exo?.pause() }
    fun stop() { if (released) return; wantsPlay = false; if (ready) runCatching { native?.stop() }; exo?.stop() }
    fun release() {
        if (released) return
        released = true; wantsPlay = false
        preparedListener = null; completionListener = null; seekListener = null; errorListener = null
        runCatching { native?.release() }; runCatching { exo?.release() }; native = null; exo = null
    }
}
