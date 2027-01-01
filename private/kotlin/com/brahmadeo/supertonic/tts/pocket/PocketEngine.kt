package com.brahmadeo.supertonic.tts.pocket

import android.content.Context
import android.util.Log
import com.brahmadeo.supertonic.tts.SupertonicTTS
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PocketEngine(context: Context, val threads: Int = com.brahmadeo.supertonic.tts.utils.EngineThreads.selected(context),
    val slow: Boolean = PocketDownload.slowEnabled(context),
    /** Stability <-> expressiveness: the sampling temperature (0.3 so far; lower is steadier). */
    val temperature: Float = temperature(context),
    /** «8 бит»: главный граф int8 (быстрее, на слух почти не отличается). */
    val int8: Boolean = PocketDownload.int8Enabled(context, slow),
    /** «Качество звука»: шагов потоковой головы на кадр (1 — как было; 2 и 4 чище и медленнее, форк TeraTTS 1.24). */
    val steps: Int = steps(context),
    /** Skaz C engine instead of ONNX Runtime for the main transformer and the flow head (see PocketDownload.cEnabled). */
    val cEngine: Boolean = PocketDownload.cEnabled(context, slow, int8),
    val fastDecoder: Boolean = PocketDownload.fastDecoder(context)) : AutoCloseable {
    companion object {
        const val TEMPERATURE = "shtorm_temperature"
        fun temperature(context: Context) = context.getSharedPreferences("SupertonicPrefs", 0).getFloat(TEMPERATURE, .3f).coerceIn(.1f, .8f)
        /** «Яркость», дБ выше ~3 кГц (0 — выключено, по умолчанию). В форке TeraTTS на слух выбрали +8. */
        const val BRIGHTNESS = "shtorm_brightness_db"
        const val STEPS = "shtorm_steps"
        fun steps(context: Context) = context.getSharedPreferences("SupertonicPrefs", 0).getInt(STEPS, 1).let { if (it in setOf(1, 2, 4)) it else 1 }
            .let { chosen -> if (adaptive(context)) maxOf(1, chosen shr lighter) else chosen }
        /** «Облегчать синтез, если не успевает» (выкл.): на слабом телефоне, когда синтез фразы занимает больше 85 %
         * её звучания три раза подряд, шаги качества временно делятся пополам (4 → 2 → 1) до перезапуска Skaz.
         * Выбор пользователя в настройках не меняется. */
        const val ADAPTIVE = "shtorm_adaptive"
        fun adaptive(context: Context) = context.getSharedPreferences("SupertonicPrefs", 0).getBoolean(ADAPTIVE, false)
        @Volatile var lighter = 0
        @Volatile private var slowInRow = 0
        /** A phrase took [ms] of synthesis for [audioMs] of sound. */
        internal fun note(context: Context, ms: Long, audioMs: Long, steps: Int) {
            if (!adaptive(context) || audioMs < 800) return
            if (ms > audioMs * 0.85) slowInRow++ else slowInRow = 0
            if (slowInRow >= 3 && steps > 1) {
                lighter++; slowInRow = 0
                Log.i("PocketTTS", "Synthesis cannot keep up (${ms} ms for ${audioMs} ms): quality steps ${steps} -> ${maxOf(1, steps / 2)}")
            }
        }
        fun brightness(context: Context) = context.getSharedPreferences("SupertonicPrefs", 0).getFloat(BRIGHTNESS, 0f).coerceIn(0f, 12f)
    }
    private val root=PocketDownload.modelDir(context, slow)
    private val prefs = context.applicationContext.getSharedPreferences("SupertonicPrefs", 0)
    private val appContext = context.applicationContext
    private var native: NativePocketTts?=null
    private var used=android.os.SystemClock.elapsedRealtime()
    private val idle=Executors.newSingleThreadScheduledExecutor { runnable -> Thread(runnable,"PocketIdle").apply { isDaemon=true } }
    init {
        require(PocketDownload.supported())
        require(threads in 1..16)
        idle.scheduleWithFixedDelay({ synchronized(this) {
            if(native!=null && android.os.SystemClock.elapsedRealtime()-used>120000) unload()
        } },15,15,TimeUnit.SECONDS)
    }
    @Volatile private var closed = false
    @Synchronized fun synthesize(text: String, voiceFile: String, speed: Float, gain: Float, listener: SupertonicTTS.ProgressListener?, sid: Long): ByteArray {
        if (closed) return ByteArray(0)
        used=android.os.SystemClock.elapsedRealtime()
        try {
            // Кэш голосов (.cache) зависит от весов: у 8-битного графа — своя папка, чтобы не смешивать состояния.
            val voices = if (int8) File(root, "int8").apply { mkdirs() } else root
            val engine=native ?: NativePocketTts(root.path,voices.path,(if (int8) "int8" else "fp32")+(if (cEngine) "+c" else "")+(if (fastDecoder) "+d" else ""),temperature,steps,
                // Added silence belongs to the Kotlin policy below, which can change without reloading weights.
                threads,0,50).also { native=it; Log.i("PocketTTS","Runtime loaded threads=$threads slow=$slow int8=$int8 steps=$steps c=$cEngine decoder=$fastDecoder") }
            val output=ByteArrayOutputStream()
            val start=android.os.SystemClock.elapsedRealtime()
            for(chunk in PocketText.chunks(text)) {
                if(SupertonicTTS.isCancelled()) return ByteArray(0)
                val frames=ArrayList<FloatArray>()
                var count=0
                val okay=engine.synthesize(PocketText.modelPrompt(chunk),voiceFile,speed.coerceIn(.5f,2.5f),object: NativePocketTts.AudioSink {
                    override fun onAudio(samples: FloatArray): Boolean {
                        if(SupertonicTTS.isCancelled()) return false
                        check(samples.all { it.isFinite() }) { "PocketTTS produced invalid audio" }
                        check(output.size().toLong()+(count.toLong()+samples.size)*2L<=64L*1024*1024) { "PocketTTS output exceeds limit" }
                        count+=samples.size
                        frames.add(samples)
                        return !SupertonicTTS.isCancelled()
                    }
                })
                if(!okay || SupertonicTTS.isCancelled()) return ByteArray(0)
                // «Яркость»: подъём верхов до нормализации громкости — громкость и пик считаются уже по яркому звуку.
                val bright = prefs.getFloat(BRIGHTNESS, 0f).coerceIn(0f, 12f)
                if (bright >= .1f) com.brahmadeo.supertonic.tts.utils.HighShelf(bright, 3000f, 24000f).let { f -> frames.forEach(f::process) }
                // Normalize a bounded phrase consistently; never hard-clip the common 2.5x gain.
                val safeGain=com.brahmadeo.supertonic.tts.utils.SpeechLoudness.scale(
                    frames, gain, prefs.getBoolean("voice_loudness_normalization", true),
                    if (com.brahmadeo.supertonic.tts.utils.DiagLog.verbose) java.io.File(voiceFile).nameWithoutExtension else null
                )
                val phrase = ByteArrayOutputStream(count * 2)
                for(samples in frames) {
                    if(SupertonicTTS.isCancelled()) return ByteArray(0)
                    val bytes=com.brahmadeo.supertonic.tts.utils.SpeechLoudness.pcm(samples,safeGain)
                    phrase.write(bytes)
                    output.write(bytes);listener?.onAudioChunk(sid,bytes)
                }
                val pauseMs = com.brahmadeo.supertonic.tts.utils.SentencePauses.milliseconds(prefs)
                if (pauseMs > 0 && chunk.trimEnd('"', '\'', '»', '”', ')', ']', ' ').lastOrNull() in listOf('.', '!', '?', '…')) {
                    val missing = com.brahmadeo.supertonic.tts.tera.TeraPunctuationPauses.missingSilenceSamples(phrase.toByteArray(),
                        com.brahmadeo.supertonic.tts.tera.TeraPunctuationPauses.endPauseMs(chunk, pauseMs), 24000)
                    if (missing > 0) {
                        val silence = ByteArray(missing * 2)
                        output.write(silence); listener?.onAudioChunk(sid, silence)
                    }
                }
            }
            com.brahmadeo.supertonic.tts.utils.DiagLog.i("PocketTTS","Synthesized chars=${text.length} accents=${PocketText.prepare(text).count { it=='\u0301' }} ms=${android.os.SystemClock.elapsedRealtime()-start} audioMs=${output.size()*1000L/48000}")
            note(appContext, android.os.SystemClock.elapsedRealtime()-start, output.size()*1000L/48000, steps)
            return output.toByteArray()
        } finally { used=android.os.SystemClock.elapsedRealtime() }
    }
    private fun unload() { runCatching { native?.close() }; native=null; Log.i("PocketTTS","Runtime released from RAM") }
    @Synchronized override fun close() { closed=true; idle.shutdownNow(); unload() }
}
