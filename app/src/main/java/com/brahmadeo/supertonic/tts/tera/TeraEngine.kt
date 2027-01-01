package com.brahmadeo.supertonic.tts.tera

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.JsonReader
import com.brahmadeo.supertonic.tts.SupertonicTTS
import org.json.JSONArray
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.text.Normalizer
import java.util.Random
import java.util.zip.GZIPInputStream
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Android port of the distilled TeraTTSv2 ONNX pipeline. */
class TeraEngine(private val root: File, context: Context,
                 val sampler: String = TeraQuality.FAST,
                 private val allowSpinning: Boolean = false,
                 val threads: Int = com.brahmadeo.supertonic.tts.utils.EngineThreads.selected(context),
                 private val directBuffers: Boolean = true,
                 allowNpu: Boolean = true) : AutoCloseable {
    private val pausePrefs = context.applicationContext.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE)
    private val env = OrtEnvironment.getEnvironment()
    private val sessions = HashMap<String, OrtSession>()
    private val vocoderBuffer = TeraVocoderBuffer()
    private var profile: TeraProfile? = null
    private val options = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(threads)
        // Four sequential graphs otherwise keep separate pools spinning between runs.
        // Keep the parallel kernels and weights; let idle workers sleep.
        addConfigEntry("session.intra_op.allow_spinning", if (allowSpinning) "1" else "0")
        addConfigEntry("session.inter_op.allow_spinning", if (allowSpinning) "1" else "0")
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
    }
    private val indexer = JSONArray(File(root, "unicode_indexer.json").readText()).let { array ->
        IntArray(array.length()) { array.getInt(it) }
    }
    private val appContext = context.applicationContext
    // Optional NPU vocoder: fixed 16- and 84-frame windows (TeraVocoderChunks). The vocoder is
    // causal, so a shorter window is zero-padded at its end without changing earlier samples.
    private val npuVocoder = HashMap<Int, OrtSession>()
    val npuRequested = allowNpu && com.brahmadeo.supertonic.tts.utils.Npu.enabled(context)
    private var npuOff = !npuRequested
    private fun npuSession(frames: Int): OrtSession? {
        if (npuOff || android.os.SystemClock.elapsedRealtime() < npuRetryAt) return null
        val size = if (frames <= TeraVocoderChunks.FIRST) TeraVocoderChunks.FIRST else TeraVocoderChunks.NEXT + TeraVocoderChunks.CONTEXT
        if (frames > size) return null
        return npuVocoder[size] ?: try {
            val vocoder = File(root, "models/vocoder.onnx")
            com.brahmadeo.supertonic.tts.utils.Npu.session(appContext, env, vocoder,
                mapOf("batch" to 1L, "generated_latent_length" to size.toLong()),
                "tera-vocoder-$size-m${java.lang.Long.toHexString(vocoder.length())}", family = "tera-vocoder-$size").also { npuVocoder[size] = it }
        } catch (t: Throwable) {
            disableNpu("create: ${t.javaClass.simpleName}")
            null
        }
    }
    private fun disableNpu(reason: String) {
        npuOff = true
        npuVocoder.values.forEach { runCatching { it.close() } }; npuVocoder.clear()
        com.brahmadeo.supertonic.tts.utils.Npu.markFailed(appContext, "Tera vocoder $reason")
    }
    // Run errors are transient (shared HTP) and never switch the NPU off: CPU meanwhile, retry with backoff.
    @Volatile private var npuRetryAt = 0L
    private var npuRunFailures = 0
    private fun pauseNpu(reason: String) {
        npuRunFailures++
        npuVocoder.values.forEach { runCatching { it.close() } }; npuVocoder.clear()
        val delay = com.brahmadeo.supertonic.tts.utils.Npu.retryDelayMs(npuRunFailures)
        npuRetryAt = android.os.SystemClock.elapsedRealtime() + delay
        android.util.Log.w("TeraTTS", "NPU vocoder run error $npuRunFailures, CPU for ${delay / 1000} s: $reason")
    }
    // Optional hybrid NPU sampler (TeraNpuSampler): compiled once in the background; until it is ready the
    // 8-step ONNX Loop runs on the CPU, afterwards that session is released.
    @Volatile private var npuSampler: TeraNpuSampler? = null
    /** The sampler stays on the CPU: on SM8850 even one FP16 NPU step audibly changes the sound (latent ≈20 dB, audio
     * ≈12 dB vs the CPU) for almost no gain; four steps 12–16 dB. Kept for SpeechDiagnostics teraNpuProbe only. */
    val npuSamplerSteps = 0
    @Volatile private var npuSamplerOff = !npuRequested || npuSamplerSteps == 0 ||
        !com.brahmadeo.supertonic.tts.utils.Npu.enabled(context, com.brahmadeo.supertonic.tts.utils.Npu.TERA_SAMPLER)
    @Volatile private var closed = false
    private val npuBuilder = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "TeraNpuBuild").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    private fun disableNpuSampler(reason: String) {
        npuSamplerOff = true
        npuSampler?.let { runCatching { it.close() } }; npuSampler = null
        com.brahmadeo.supertonic.tts.utils.Npu.markFailed(appContext, "Tera sampler $reason", com.brahmadeo.supertonic.tts.utils.Npu.TERA_SAMPLER)
    }
    private val styles = HashMap<String, Pair<FloatArray, FloatArray>>()
    private val accents = TeraStressLookup(root)
    private val yoWords by lazy { readDictionary("yo_words.json.gz") }
    private val ambiguousStress = context.assets.open("tera_ambiguous_stress.txt")
        .bufferedReader(Charsets.UTF_8).use { it.readLines().toSet() }
    private val ambiguousYo = context.assets.open("tera_ambiguous_yo.txt")
        .bufferedReader(Charsets.UTF_8).use { it.readLines().toSet() }

    init {
        require(sampler in setOf(TeraQuality.FAST, TeraQuality.TEACHER, TeraQuality.INT8)) { "Unknown Tera sampler: $sampler" }
        require(threads in 1..16)
        require(indexer.size == 65536)
        android.util.Log.i("TeraTTS", "Loading sampler=$sampler threads=$threads")
        try {
            for (name in listOf("text_encoder", "duration_predictor", sampler, "vocoder")) {
                val start = System.nanoTime()
                sessions[name] = env.createSession(File(root, "models/$name.onnx").absolutePath, options)
                com.brahmadeo.supertonic.tts.utils.DiagLog.i("TeraTTS",
                    "WRAPPER LOAD graph=$name direct=$directBuffers us=${(System.nanoTime() - start) / 1000}")
            }
            if (sampler == TeraQuality.FAST && !npuSamplerOff) npuBuilder.execute {
                val started = android.os.SystemClock.elapsedRealtime()
                try {
                    val built = TeraNpuSampler(appContext, File(root, "models"), threads, npuSamplerSteps)
                    synchronized(this@TeraEngine) {
                        if (closed || npuSamplerOff) runCatching { built.close() } else npuSampler = built
                    }
                    android.util.Log.i("TeraTTS", "NPU sampler ready ms=${android.os.SystemClock.elapsedRealtime() - started}")
                } catch (t: Throwable) {
                    synchronized(this@TeraEngine) {
                        if (!closed) disableNpuSampler("build ${t.javaClass.simpleName}: ${t.message?.take(160)}")
                    }
                }
            }
        } catch (t: Throwable) {
            closed = true
            npuBuilder.shutdownNow()
            sessions.values.forEach { runCatching { it.close() } }
            sessions.clear()
            runCatching { options.close() }
            runCatching { accents.close() }
            throw t
        }
    }

    private fun readDictionary(name: String): Map<String, String> {
        val result = HashMap<String, String>()
        JsonReader(InputStreamReader(GZIPInputStream(FileInputStream(File(root, "ruaccent/dictionary/$name"))), Charsets.UTF_8)).use { reader ->
            reader.beginObject()
            while (reader.hasNext()) result[reader.nextName()] = reader.nextString()
            reader.endObject()
        }
        return result
    }

    private fun accentText(text: String): String {
        val prepared = TeraTextPreparation.stress(text, accents::lookup, yoWords, ambiguousStress, ambiguousYo)
        return com.brahmadeo.supertonic.tts.utils.RussianYoPolicy.apply(text, prepared, com.brahmadeo.supertonic.tts.utils.StressOptions.yoSilero(appContext))
    }

    private fun tokenize(text: String): LongArray {
        val ids = ArrayList<Long>(text.length)
        for (character in text) {
            val cp = character.code
            if (cp < indexer.size && indexer[cp] >= 0) ids.add(indexer[cp].toLong())
        }
        require(ids.isNotEmpty()) { "Text contains no TeraTTS tokens" }
        return ids.toLongArray()
    }

    private fun loadNpy(file: File, expected: Int): FloatArray {
        FileInputStream(file).use { stream ->
            val prefix = ByteArray(12)
            require(stream.read(prefix) == prefix.size && prefix[0] == 0x93.toByte()) { "Invalid NumPy style: $file" }
            val major = prefix[6].toInt()
            val headerLength = if (major <= 1) {
                (prefix[8].toInt() and 255) or ((prefix[9].toInt() and 255) shl 8)
            } else ByteBuffer.wrap(prefix, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
            val headerBytes = if (major <= 1) prefix.copyOfRange(10, 12) else ByteArray(0)
            val remainder = ByteArray(headerLength - headerBytes.size)
            require(stream.read(remainder) == remainder.size)
            val header = String(headerBytes + remainder, Charsets.US_ASCII)
            require("f4" in header && "True" !in header) { "Expected little-endian float32 style: $file" }
            val bytes = stream.readBytes()
            require(bytes.size == expected * 4) { "Unexpected style size: $file" }
            val floats = FloatArray(expected)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(floats)
            return floats
        }
    }

    private fun voice(path: String): Pair<FloatArray, FloatArray> {
        val voiceDir = File(path.substringBefore(';')).parentFile
        require(voiceDir.parentFile.name == "styles")
        // «Ритм голоса»: у своего голоса ритм (style_dp) может быть взят у родного голоса Tera — тембр остаётся свой.
        val donor = if (voiceDir.name.startsWith(TeraCustomVoices.PREFIX)) TeraVoiceRhythm.donor(appContext, voiceDir.name) else ""
        val dpFile = File(if (donor.isEmpty()) voiceDir else File(voiceDir.parentFile, donor), "style_dp.npy")
        return styles.getOrPut(voiceDir.name + "|" + donor) {
            loadNpy(dpFile.takeIf { it.isFile } ?: File(voiceDir, "style_dp.npy"), 128) to
                loadNpy(File(voiceDir, "style_ttl.npy"), 12800)
        }
    }

    private fun floatTensor(data: FloatArray, vararg shape: Long) =
        OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)

    private fun longTensor(data: LongArray, vararg shape: Long) =
        OnnxTensor.createTensor(env, LongBuffer.wrap(data), shape)

    private inline fun <T> timed(stage: String, work: () -> T): T {
        val active = profile ?: return work()
        val start = System.nanoTime()
        try {
            return work()
        } finally {
            active.add(stage, System.nanoTime() - start)
        }
    }

    private fun execute(name: String, inputs: Map<String, OnnxTensor>, borrowed: OnnxTensor? = null): OrtSession.Result {
        try {
            // The CPU sampler is released once the NPU sampler runs; bring it back if needed.
            val session = sessions.getOrPut(name) {
                timed("reload") { env.createSession(File(root, "models/$name.onnx").absolutePath, options) }
            }
            return timed(name) { session.run(inputs) }
        } finally {
            inputs.values.forEach { if (it !== borrowed) it.close() }
        }
    }

    private fun copyOutput(tensor: OnnxTensor): FloatArray = timed("readOutput") {
        FloatArray(tensor.info.shape.fold(1L) { a, b -> a * b }.toInt()).also { tensor.floatBuffer.get(it) }
    }

    private fun run(name: String, inputs: Map<String, OnnxTensor>, borrowed: OnnxTensor? = null): FloatArray =
        execute(name, inputs, borrowed).use { copyOutput(it[0] as OnnxTensor) }

    private class TeraProfile {
        private val stages = LinkedHashMap<String, Long>()
        private val start = System.nanoTime()

        fun add(stage: String, ns: Long) {
            stages[stage] = (stages[stage] ?: 0) + ns
        }

        fun report(direct: Boolean, sampler: String, threads: Int, bytes: Int) {
            val readings = stages.entries.joinToString(" ") { "${it.key}Us=${it.value / 1000}" }
            com.brahmadeo.supertonic.tts.utils.DiagLog.i("TeraTTS",
                "WRAPPER direct=$direct sampler=$sampler threads=$threads bytes=$bytes wallUs=${(System.nanoTime() - start) / 1000} $readings")
        }
    }

    @Synchronized
    fun synthesize(text: String, lang: String, stylePath: String, speed: Float, gain: Float,
                   listener: SupertonicTTS.ProgressListener?, sessionId: Long, skipDictionary: Boolean = false): ByteArray {
        if (closed) return ByteArray(0)
        val active = if (com.brahmadeo.supertonic.tts.utils.DiagLog.verbose) TeraProfile() else null
        profile = active
        try {
            return synthesizeRequest(text, lang, stylePath, speed, gain, listener, sessionId, skipDictionary)
                .also { active?.report(directBuffers, sampler, threads, it.size) }
        } finally {
            profile = null
        }
    }

    private fun synthesizeRequest(text: String, lang: String, stylePath: String, speed: Float, gain: Float,
                                  listener: SupertonicTTS.ProgressListener?, sessionId: Long,
                                  skipDictionary: Boolean): ByteArray {
        if (!pausePrefs.getBoolean("tera_punctuation_pauses", true)) return synthesizePart(text, lang, stylePath, speed, gain, listener, sessionId, skipDictionary)
        val parts = TeraPunctuationPauses.split(com.brahmadeo.supertonic.tts.utils.BookTextSpacing.normalize(text),
            pausePrefs.getInt("tera_comma_pause_ms", 180).coerceIn(80, 400),
            pausePrefs.getInt("tera_sentence_pause_ms", 420).coerceIn(0, 900))
        val output = java.io.ByteArrayOutputStream()
        for (part in TeraPunctuationPauses.synthesisParts(parts)) {
            if (SupertonicTTS.isCancelled()) return ByteArray(0)
            val pcm = synthesizePart(part.text, lang, stylePath, speed, gain, listener, sessionId, skipDictionary)
            if (pcm.isEmpty() || SupertonicTTS.isCancelled()) return ByteArray(0)
            output.write(pcm)
            val missing = TeraPunctuationPauses.missingSilenceSamples(pcm, part.pauseMs)
            if (missing > 0) {
                val silence = ByteArray(missing * 2)
                output.write(silence)
                listener?.onAudioChunk(sessionId, silence)
            }
        }
        return output.toByteArray()
    }

    private fun synthesizePart(text: String, lang: String, stylePath: String, speed: Float, gain: Float,
                   listener: SupertonicTTS.ProgressListener?, sessionId: Long, skipDictionary: Boolean = false): ByteArray {
        require(lang == "ru") { "TeraTTSv2 preset supports Russian only" }
        val (styleDp, styleTtl) = timed("voice") { voice(stylePath) }
        val preparedText = timed("prepare") {
            val punctuated = TeraTextPreparation.punctuation(text)
            val accented = if (skipDictionary) TeraTextPreparation.explicitStress(punctuated) else accentText(punctuated)
            val named = if (pausePrefs.getBoolean(LOWER_NAMES, true)) TeraTextPreparation.lowerNames(accented) else accented
            val stressed = if (pausePrefs.getBoolean(COMMA_QUOTES, false)) TeraTextPreparation.commaQuotes(named) else named
            val prepared = Normalizer.normalize("<ru>${stressed}</ru>", Normalizer.Form.NFKD)
            PreparedText(punctuated, tokenize(prepared), tokenize(prepared.replace("+", "")))
        }
        val ids = preparedText.ids
        val durationIds = preparedText.durationIds
        val textLen = ids.size.toLong()
        val durationLen = durationIds.size.toLong()
        val textMask = FloatArray(ids.size) { 1f }
        val durationMask = FloatArray(durationIds.size) { 1f }
        val (modelSpeed, stretchRate) = TeraTimeStretch.splitSpeed(speed)
        val stretching = TeraTimeStretch.needsStretch(stretchRate)

        val sampled = execute("text_encoder", timed("packInput") { mapOf(
            "text_ids" to longTensor(ids, 1, textLen),
            "style_ttl" to floatTensor(styleTtl, 1, 50, 256),
            "text_mask" to floatTensor(textMask, 1, 1, textLen)
        ) }).use { encoded ->
            if (SupertonicTTS.isCancelled()) return ByteArray(0)
            val embedding = encoded[0] as OnnxTensor
            val duration = run("duration_predictor", timed("packInput") { mapOf(
                "text_ids" to longTensor(durationIds, 1, durationLen),
                "style_dp" to floatTensor(styleDp, 1, 8, 16),
                "text_mask" to floatTensor(durationMask, 1, 1, durationLen)
            ) })
            val natural = TeraDurationCap.seconds(duration[0] * TeraVoices.durationScale(stylePath) / 1.05f,
                preparedText.punctuated, pausePrefs.getBoolean(TeraDurationCap.KEY, true))
            val seconds = (natural / modelSpeed).let { if (it.isFinite()) it.coerceAtMost(120f) else it }
            require(seconds.isFinite() && seconds > 0f)
            val frames = ceil(seconds * 44100 / 3072).toInt().coerceAtLeast(1)
            val noise = timed("noise") {
                val random = Random(1234)
                val noiseScale = pausePrefs.getFloat(NOISE_SCALE, 1f).coerceIn(0.4f, 1f)
                FloatArray(144 * frames) { random.nextGaussian().toFloat() * noiseScale }
            }
            val shape = embedding.info.shape
            // A CPU encoder output remains alive while the CPU sampler reads it. Hybrid NPU still expects an array.
            val hybrid = npuSampler?.let { npuS ->
                try {
                    val data = copyOutput(embedding)
                    timed("samplerNpu") { npuS.sample(noise, frames, data, shape.last().toInt(), styleTtl) }
                        .also { sessions.remove(sampler)?.close() }
                } catch (t: Throwable) {
                    disableNpuSampler("run ${t.javaClass.simpleName}: ${t.message?.take(160)}")
                    null
                }
            }
            val latent = hybrid ?: run {
                val borrowed = embedding.takeIf { directBuffers }
                val inputs = timed("packInput") {
                    buildMap {
                        put("initial_latent", floatTensor(noise, 1, 144, frames.toLong()))
                        put("style_ttl", floatTensor(styleTtl, 1, 50, 256))
                        put("latent_mask", floatTensor(FloatArray(frames) { 1f }, 1, 1, frames.toLong()))
                        put("text_mask", floatTensor(textMask, 1, 1, textLen))
                        put("guidance", floatTensor(floatArrayOf(3f), 1))
                        if (sampler == TeraQuality.INT8) put("steps", longTensor(longArrayOf(TeraQuality.steps(appContext).toLong()), 1))
                        put("text_emb", borrowed ?: floatTensor(copyOutput(embedding), *shape))
                    }
                }
                run(sampler, inputs, borrowed)
            }
            Sampled(latent, frames, seconds)
        }
        if (SupertonicTTS.isCancelled()) return ByteArray(0)
        val (latent, frames, seconds) = sampled
        val maxSamples = (seconds * 44100).roundToInt()
        val output = java.io.ByteArrayOutputStream(min(maxSamples * 2, 1_000_000))
        var emitted = 0
        var peak = 0f
        val held = if (stretching) java.util.ArrayList<FloatArray>() else null
        val loudness = com.brahmadeo.supertonic.tts.utils.SpeechLoudness.Stream(gain,
            pausePrefs.getBoolean("voice_loudness_normalization", true))
        for ((contextStart, start, end) in TeraVocoderChunks.plan(frames)) {
            if (SupertonicTTS.isCancelled()) return ByteArray(0)
            val count = end - contextStart
            fun input(size: Int): OnnxTensor = timed("windowInput") {
                if (directBuffers) {
                    val buffer = vocoderBuffer.fill(latent, frames, contextStart, count, size)
                    OnnxTensor.createTensor(env, buffer, longArrayOf(1, 144, size.toLong()))
                } else {
                    val slice = FloatArray(144 * size)
                    for (channel in 0 until 144) {
                        System.arraycopy(latent, channel * frames + contextStart, slice, channel * size, count)
                    }
                    floatTensor(slice, 1, 144, size.toLong())
                }
            }
            val npu = npuSession(count)
            val wave = if (npu == null) run("vocoder", mapOf("latent" to input(count))) else {
                val size = if (count <= TeraVocoderChunks.FIRST) TeraVocoderChunks.FIRST else TeraVocoderChunks.NEXT + TeraVocoderChunks.CONTEXT
                val result = try {
                    input(size).use { tensor ->
                        timed("vocoderNpu") {
                            com.brahmadeo.supertonic.tts.utils.Npu.exclusive { npu.run(mapOf("latent" to tensor)) }
                        }.use { result ->
                            val audio = copyOutput(result[0] as OnnxTensor)
                            require(audio.all { it.isFinite() }) { "non-finite NPU audio" }
                            npuRunFailures = 0
                            audio
                        }
                    }
                } catch (t: Throwable) {
                    // A failure during inference must not drop audio: redo this window on CPU, retry the NPU later.
                    pauseNpu("run: ${t.javaClass.simpleName}")
                    null
                }
                result ?: run("vocoder", mapOf("latent" to input(count)))
            }
            val discard = (start - contextStart) * 3072
            val available = min((end - start) * 3072, wave.size - discard)
            val samples = min(available, maxSamples - emitted)
            if (samples <= 0) break
            val last = end == frames || emitted + samples >= maxSamples
            val piece = timed("trim") {
                if (!last) {
                    wave.copyOfRange(discard, discard + samples).also { peak = max(peak, TeraTimeStretch.peakRms(it)) }
                } else {
                    // Let the final consonant run on up to 80 ms, then fade out over 10 ms.
                    val chunk = wave.copyOfRange(discard, discard + available)
                    peak = max(peak, TeraTimeStretch.peakRms(chunk, 0, samples))
                    chunk.copyOf(samples + TeraTimeStretch.extension(chunk, samples, peak)).also { TeraTimeStretch.fadeOut(it) }
                }
            }
            emitted += samples
            if (held != null) held += piece else {
                val pcm = timed("pcm") { loudness.pcm(piece) }
                timed("copyPcm") { output.write(pcm) }
                listener?.onAudioChunk(sessionId, pcm)
            }
            if (last) break
        }
        if (held != null && held.isNotEmpty()) {
            val all = FloatArray(held.sumOf { it.size }); var at = 0
            for (piece in held) { System.arraycopy(piece, 0, all, at, piece.size); at += piece.size }
            val stretched = timed("stretch") { TeraTimeStretch.stretch(all, stretchRate) }
            val pcm = timed("pcm") { loudness.pcm(stretched) }
            timed("copyPcm") { output.write(pcm) }
            listener?.onAudioChunk(sessionId, pcm)
        }
        return timed("copyPcm") { output.toByteArray() }
    }

    private data class PreparedText(val punctuated: String, val ids: LongArray, val durationIds: LongArray)
    private data class Sampled(val latent: FloatArray, val frames: Int, val seconds: Float)

    companion object {
        const val NPU_SAMPLER_STEPS = "tera_npu_sampler_steps"
        const val NOISE_SCALE = "tera_noise_scale"
        const val LOWER_NAMES = "tera_lower_names"
        /** «Замена запятых» — выключено по умолчанию (дело вкуса). */
        const val COMMA_QUOTES = "tera_comma_quotes"
    }

    @Synchronized
    override fun close() {
        closed = true; npuBuilder.shutdownNow()
        npuSampler?.let { runCatching { it.close() } }; npuSampler = null
        npuVocoder.values.forEach { runCatching { it.close() } }
        npuVocoder.clear()
        sessions.values.forEach { runCatching { it.close() } }
        sessions.clear()
        runCatching { options.close() }
        styles.clear()
        runCatching { accents.close() }
    }
}
