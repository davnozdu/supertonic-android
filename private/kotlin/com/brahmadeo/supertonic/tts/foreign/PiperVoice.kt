package com.brahmadeo.supertonic.tts.foreign

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import com.brahmadeo.supertonic.tts.SupertonicTTS
import com.brahmadeo.supertonic.tts.kokoro.KokoroPhonemizer
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.text.Normalizer

/** Один голос Piper (VITS): eSpeak NG даёт фонемы с ударениями, модель читает их целой фразой. */
internal class PiperVoice(ctx: Context, private val voice: OwnVoices.Piper) : OwnVoices.Engine {
    private val dir = OwnVoices.root(ctx)
    private val ids = OwnVoices.catalog(ctx).phonemes
    private val env = OrtEnvironment.getEnvironment()
    private val options = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2); addConfigEntry("session.intra_op.allow_spinning", "0"); setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT) }
    private val session = env.createSession(File(dir, voice.file.name).path, options)

    override fun say(text: String, language: String, voice: String, speed: Float): Pair<FloatArray, Int> {
        val out = ArrayList<FloatArray>(); val gap = FloatArray(this.voice.rate * 15 / 100)
        for (sentence in sentences(KokoroPhonemizer.foreign(File(dir, "espeak").path, this.voice.espeak, text), ids, this.voice.diphthongs)) {
            check(!SupertonicTTS.isCancelled()) { "Cancelled" }
            if (out.isNotEmpty()) out += gap
            OnnxTensor.createTensor(env, LongBuffer.wrap(sentence), longArrayOf(1, sentence.size.toLong())).use { input ->
                OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(sentence.size.toLong())), longArrayOf(1)).use { length ->
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(this.voice.noise, this.voice.length / speed.coerceIn(0.5f, 2.5f), this.voice.width)), longArrayOf(3)).use { scales ->
                        session.run(mapOf("input" to input, "input_lengths" to length, "scales" to scales)).use { r -> (r[0] as OnnxTensor).floatBuffer.let { b -> out += FloatArray(b.remaining()).also { b.get(it) } } } } } }
        }
        val all = FloatArray(out.sumOf { it.size }); var at = 0; for (p in out) { p.copyInto(all, at); at += p.size }
        return all to this.voice.rate
    }
    override fun close() { runCatching { session.close() }; runCatching { options.close() } }

    companion object {
        private val DIPHTHONGS = setOf("aɪ", "aʊ", "eɪ", "oʊ", "ɔɪ")
        /** Строки «знак + IPA» от eSpeak → номера фонем по предложениям, как в piper: ^ _ (фонема _)… $. */
        fun sentences(clauses: String, ids: Map<String, Int>, diphthongs: Boolean): List<LongArray> {
            val out = ArrayList<LongArray>(); val current = StringBuilder()
            fun end() {
                val t = Normalizer.normalize(current, Normalizer.Form.NFD); current.setLength(0); if (t.none { it.isLetter() }) return
                val pad = ids.getValue("_").toLong(); val line = arrayListOf(ids.getValue("^").toLong(), pad); var i = 0
                while (i < t.length) {
                    val pair = if (diphthongs && i + 1 < t.length) t.substring(i, i + 2).takeIf { it in DIPHTHONGS && it in ids } else null
                    val key = pair ?: t[i].toString(); i += key.length; ids[key]?.let { line += it.toLong(); line += pad }
                }
                line += ids.getValue("$").toLong(); out += line.toLongArray()
            }
            for (l in clauses.lines()) {
                if (l.length < 2) continue
                current.append(l.substring(1).replace(Regex("\\([^)]+\\)"), "")); if (l[0] != '-') current.append(l[0])
                if (l[0] in ".!?") end() else current.append(' ')
            }
            end(); return out
        }
    }
}
