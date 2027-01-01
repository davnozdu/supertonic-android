package com.brahmadeo.supertonic.tts.foreign

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import com.brahmadeo.supertonic.tts.SupertonicTTS
import org.json.JSONArray
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.text.Normalizer
import java.util.Random
import kotlin.math.ceil

/** Supertonic 3 (Supertone, OpenRAIL-M): текст с меткой языка → длительность → шаги шума → звук 44,1 кГц. Цифры, даты и ударения модель читает сама. */
internal class SupertonicVoice(ctx: Context) : OwnVoices.Engine {
    private val dir = OwnVoices.root(ctx)
    private val env = OrtEnvironment.getEnvironment()
    private val options = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2); addConfigEntry("session.intra_op.allow_spinning", "0"); setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT) }
    private val sessions = HashMap<String, OrtSession>()
    private val index = JSONArray(File(dir, "supertonic3-unicode_indexer.json").readText()).let { a -> IntArray(a.length()) { a.getInt(it) } }
    private val styles = HashMap<String, FloatArray>()

    private fun session(name: String) = sessions.getOrPut(name) { env.createSession(File(dir, "supertonic3-$name.onnx").path, options) }
    private fun style(voice: String) = styles.getOrPut(voice) {
        require(voice.matches(Regex("[FM][1-5]")))
        FloatArray(TTL + DP).also { ByteBuffer.wrap(File(dir, "$voice.bin").readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it) }
    }
    private fun floats(data: FloatArray, vararg shape: Long) = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)
    private fun run(name: String, inputs: Map<String, OnnxTensor>) = session(name).run(inputs).use { r -> (r[0] as OnnxTensor).floatBuffer.let { b -> FloatArray(b.remaining()).also { b.get(it) } } }

    override fun say(text: String, language: String, voice: String, speed: Float): Pair<FloatArray, Int> {
        val ids = tokens(prepare(text, language), index); require(ids.isNotEmpty()); val n = ids.size.toLong(); val s = style(voice)
        val open = ArrayList<OnnxTensor>(); fun <T : OnnxTensor> T.keep() = also { open += it }
        try {
            val text0 = OnnxTensor.createTensor(env, LongBuffer.wrap(ids), longArrayOf(1, n)).keep(); val mask = floats(FloatArray(ids.size) { 1f }, 1, 1, n).keep()
            val ttl = floats(s.copyOfRange(0, TTL), 1, 50, 256).keep(); val dp = floats(s.copyOfRange(TTL, TTL + DP), 1, 8, 16).keep()
            val seconds = (run("duration_predictor", mapOf("text_ids" to text0, "style_dp" to dp, "text_mask" to mask))[0] / (SPEED * speed.coerceIn(0.5f, 2.4f))).coerceIn(0.1f, 60f)
            val frames = ceil(seconds * RATE / FRAME).toInt().coerceAtLeast(1)
            val embedded = run("text_encoder", mapOf("text_ids" to text0, "style_ttl" to ttl, "text_mask" to mask)); val emb = floats(embedded, 1, embedded.size / n, n).keep()
            val latentMask = floats(FloatArray(frames) { 1f }, 1, 1, frames.toLong()).keep(); val total = floats(floatArrayOf(STEPS.toFloat()), 1).keep()
            val random = Random(1234); var x = FloatArray(144 * frames) { random.nextGaussian().toFloat() }
            for (step in 0 until STEPS) {
                check(!SupertonicTTS.isCancelled()) { "Cancelled" }
                floats(x, 1, 144, frames.toLong()).use { noisy -> floats(floatArrayOf(step.toFloat()), 1).use { now ->
                    x = run("vector_estimator", mapOf("noisy_latent" to noisy, "text_emb" to emb, "style_ttl" to ttl, "text_mask" to mask, "latent_mask" to latentMask, "current_step" to now, "total_step" to total)) } }
            }
            val wave = floats(x, 1, 144, frames.toLong()).use { run("vocoder", mapOf("latent" to it)) }
            return wave.copyOf(minOf(wave.size, (seconds * RATE).toInt())) to RATE
        } finally { open.forEach { it.close() } }
    }
    override fun close() { sessions.values.forEach { runCatching { it.close() } }; sessions.clear(); runCatching { options.close() } }

    companion object {
        const val RATE = 44100
        private const val FRAME = 3072
        private const val TTL = 12800
        private const val DP = 128
        private const val STEPS = 8
        private const val SPEED = 1.05f

        /** Как UnicodeProcessor в supertonic 1.x. */
        fun prepare(text: String, language: String): String {
            var t = Normalizer.normalize(text, Normalizer.Form.NFKD)
            t = buildString { t.codePoints().forEach { c -> if (c < 0x10000 && c !in 0x2600..0x27BF) appendCodePoint(c) } }
            for ((a, b) in SYMBOLS) t = t.replace(a, b)
            if (language == "en") t = t.replace("@", " at ").replace("e.g.,", "for example, ").replace("i.e.,", "that is, ")
            t = t.replace(Regex("[♥☆♡©\\\\]"), "").replace(Regex(" ([,.!?;:'])"), "$1").replace(Regex("([\"'`])\\1+"), "$1").replace(Regex("\\s+"), " ").trim()
            if (!Regex("[.!?;:,'\")\\]}…。」』】〉》›»]$").containsMatchIn(t)) t += "."
            return "<$language>$t</$language>"
        }
        fun tokens(text: String, index: IntArray) = text.mapNotNull { c -> index.getOrElse(c.code) { -1 }.takeIf { it >= 0 }?.toLong() }.toLongArray()
        private val SYMBOLS = listOf("–" to "-", "‑" to "-", "—" to "-", "¯" to " ", "_" to " ", "“" to "\"", "”" to "\"", "„" to "\"", "‘" to "'", "’" to "'", "´" to "'", "`" to "'", "[" to " ", "]" to " ", "|" to " ", "/" to " ", "#" to " ", "→" to " ", "←" to " ")
    }
}
