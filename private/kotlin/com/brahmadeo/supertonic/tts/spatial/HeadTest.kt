package com.brahmadeo.supertonic.tts.spatial

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * «Проверить голову»: a short broadband click-noise from the front, the right, behind and the left, rendered by the
 * same headphone scene as the background and events (chosen head, Steam Audio). Noise shows the head's colouring and
 * front/back far better than speech, so heads can be compared by ear in a few seconds.
 */
@androidx.media3.common.util.UnstableApi
object HeadTest {
    private val handler = Handler(Looper.getMainLooper())
    private val players = ArrayList<SoundPlayer>()
    private val pending = ArrayList<Runnable>()
    /** Positions in order, degrees (0 ahead, + right). */
    val POSITIONS = listOf(0f to "спереди", 90f to "справа", 180f to "сзади", -90f to "слева")
    private const val STEP_MS = 1300L

    /** Plays the four positions; [onPosition] gets each name as it sounds (main thread), null at the end. */
    fun play(ctx: Context, onPosition: (String?) -> Unit = {}) {
        stop()
        val app = ctx.applicationContext
        val file = noise(app)
        POSITIONS.forEachIndexed { i, (angle, name) ->
            val r = Runnable { onPosition(name); shot(app, file, angle) }
            pending += r; handler.postDelayed(r, i * STEP_MS)
        }
        val end = Runnable { onPosition(null) }
        pending += end; handler.postDelayed(end, POSITIONS.size * STEP_MS)
    }

    fun stop() {
        pending.forEach { handler.removeCallbacks(it) }; pending.clear()
        players.forEach { runCatching { it.release() } }; players.clear()
        voiceRequest = null
        if (ttsReady) runCatching { tts?.stop() }
    }

    /** The test phrase: neutral (it does not name the side, so the ear is not told where to hear it). */
    private const val PHRASE = "Ти́хий ве́чер за окно́м."
    private var tts: android.speech.tts.TextToSpeech? = null
    private var ttsReady = false
    private var voiceRequest: String? = null

    /**
     * The selected voice, the same phrase from the front, the right, behind and the left. The phrase is synthesised
     * once per voice (preview mode: no LLM, no music) into the cache, dry, and placed by the headphone scene like a
     * character's line; [onPosition] gets the side as it sounds, «готовлю голос…» meanwhile, null at the end or on error.
     */
    fun playVoice(ctx: Context, onPosition: (String?) -> Unit) {
        stop()
        val app = ctx.applicationContext
        val voice = app.getSharedPreferences("SupertonicPrefs", 0).run {
            getString("selected_model", "") + "/" + getString("selected_voice", "") }
        val file = File(app.cacheDir, "head-test-voice-${Integer.toHexString(voice.hashCode())}.wav")
        if (file.isFile && file.length() > 1000) { positions(app, file, onPosition); return }
        val id = "head-test-${System.nanoTime()}"
        voiceRequest = id
        onPosition("готовлю голос…")
        fun synth(engine: android.speech.tts.TextToSpeech) {
            engine.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) { handler.post {
                    if (utteranceId != voiceRequest) return@post
                    voiceRequest = null
                    if (file.isFile && file.length() > 1000) positions(app, file, onPosition) else onPosition(null)
                } }
                @Deprecated("old API") override fun onError(utteranceId: String?) { handler.post {
                    if (utteranceId == voiceRequest) { voiceRequest = null; onPosition(null) } } }
            })
            // The phrase at the normal pace, whatever the system reading speed is (here 2.5×).
            engine.setSpeechRate(1f)
            val params = com.brahmadeo.supertonic.tts.llm.VoicePreview.params(app)
            if (engine.synthesizeToFile(PHRASE, params, file, id) != android.speech.tts.TextToSpeech.SUCCESS) {
                voiceRequest = null; onPosition(null)
            }
        }
        if (ttsReady) { tts?.let { synth(it); return } }
        if (tts != null) return
        tts = android.speech.tts.TextToSpeech(app, { status -> handler.post {
            val engine = tts
            if (status != android.speech.tts.TextToSpeech.SUCCESS || engine == null) {
                runCatching { engine?.shutdown() }
                tts = null; ttsReady = false; voiceRequest = null; onPosition(null)
            } else {
                ttsReady = true
                if (voiceRequest == id) synth(engine)
            }
        } }, app.packageName)
    }

    /** [file] at each side in turn, at a character's distance (1.2 m), a short gap between. */
    private fun positions(ctx: Context, file: File, onPosition: (String?) -> Unit) {
        val step = (com.brahmadeo.supertonic.tts.ambience.AudioDuration.of(file) * 1000).toLong().coerceIn(600L, 6000L) + 500L
        POSITIONS.forEachIndexed { i, (angle, name) ->
            val r = Runnable { onPosition(name); shot(ctx, file, angle, VOICE_NEAR) }
            pending += r; handler.postDelayed(r, i * step)
        }
        val end = Runnable { onPosition(null) }
        pending += end; handler.postDelayed(end, POSITIONS.size * step)
    }
    /** SceneAudioProcessor places a static sound at fromNear × 2.1 m: 0.57 is a character's 1.2 m. */
    private const val VOICE_NEAR = 0.57f

    private fun shot(ctx: Context, file: File, angle: Float, near: Float = 1f) {
        var created: SoundPlayer? = null
        runCatching {
            val p = SoundPlayer(ctx, angle = angle, fromNear = near)
            created = p
            players += p
            p.setOnCompletionListener { it.release(); players.remove(it) }
            p.setOnErrorListener { pl, _, _ -> pl.release(); players.remove(pl); true }
            p.setOnPreparedListener { it.setVolume(0.7f, 0.7f); it.start() }
            p.setDataSource(file.path); p.prepareAsync()
        }.onFailure {
            created?.let { players.remove(it); runCatching { it.release() } }
        }
    }

    /** Three short bursts of soft pink-ish noise (48 kHz, 16 bit, mono), written once to the cache. */
    private fun noise(ctx: Context): File {
        val f = File(ctx.cacheDir, "head-test-v1.wav")
        if (f.isFile && f.length() > 44) return f
        val rate = 48_000
        val burst = rate * 14 / 100; val gap = rate * 7 / 100
        val total = 3 * burst + 2 * gap + rate / 5
        val pcm = ShortArray(total)
        var seed = 7L; var b0 = 0.0; var b1 = 0.0; var b2 = 0.0
        for (k in 0 until 3) {
            val start = k * (burst + gap)
            for (i in 0 until burst) {
                seed = (seed * 6364136223846793005L + 1442695040888963407L)
                val white = ((seed ushr 33).toDouble() / (1L shl 31) - 1.0)
                b0 = 0.99765 * b0 + white * 0.0990460; b1 = 0.96300 * b1 + white * 0.2965164; b2 = 0.57000 * b2 + white * 1.0526913
                val pink = (b0 + b1 + b2 + white * 0.1848) * 0.11
                val env = minOf(1.0, i / (rate * 0.004), (burst - i) / (rate * 0.02))
                pcm[start + i] = (pink * env * 0.35 * 32767).toInt().coerceIn(-32767, 32767).toShort()
            }
        }
        val data = ByteBuffer.allocate(44 + total * 2).order(ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(36 + total * 2).put("WAVE".toByteArray()).put("fmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(total * 2)
        pcm.forEach { data.putShort(it) }
        val part = File(f.path + ".part"); part.writeBytes(data.array()); part.renameTo(f)
        return f
    }
}
