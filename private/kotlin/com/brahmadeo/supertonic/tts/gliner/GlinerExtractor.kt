package com.brahmadeo.supertonic.tts.gliner

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.util.Log
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * GLiNER2.5 on the device: extracts characters and place types from a paragraph during book preparation.
 *
 * The model is not part of the APK (1.12 GB); it lives in files/gliner/gliner25.onnx and is downloaded on demand.
 * Preparation is the only place it runs — the reading path never loads it, and the caller must [close] it to give the
 * memory back before TTS engines start.
 *
 * A paragraph longer than the model window is processed in consecutive chunks of words; character offsets stay
 * absolute, so the entities of every chunk describe the same text.
 */
class GlinerExtractor private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    private val tokenizer: GlinerTokenizer,
    private val labels: List<String>,
    /** Варианты классификации куска (тип места); пусто — только имена и места. */
    val classes: List<String> = emptyList(),
) {
    data class Entity(val field: String, val text: String, val score: Float, val charStart: Int, val charEnd: Int)

    /** Statistics of the last extraction, for the diagnostics record. */
    var lastChunks: Int = 0
        private set
    var lastTruncated: Boolean = false
        private set
    var lastStats: String = ""
        private set
    /** Вероятности [classes] для последнего абзаца (среднее по кускам, softmax); null — без классификации. */
    var lastClass: FloatArray? = null
        private set
    private var classSum: FloatArray? = null

    /** Extracts the configured labels for one paragraph. */
    fun extract(text: String): List<Entity> {
        if (text.isBlank()) return emptyList()
        val words = tokenizer.wordsFor(text)
        if (words.isEmpty()) return emptyList()
        val found = ArrayList<Entity>()
        lastChunks = 0
        lastTruncated = false
        lastClass = null
        classSum = if (classes.isEmpty()) null else FloatArray(classes.size)
        var at = 0
        while (at < words.size) {
            var end = minOf(at + CHUNK_WORDS, words.size)
            var prompt = tokenizer.encodeWords(labels, words.subList(at, end), classes = classes, task = TASK)
            if (prompt.truncated && prompt.words.size > 1) {
                // the chunk did not fit: cut it exactly where the encoder stopped and encode it again
                end = at + prompt.words.size
                prompt = tokenizer.encodeWords(labels, words.subList(at, end), classes = classes, task = TASK)
            }
            if (prompt.words.isEmpty()) break
            lastTruncated = lastTruncated || prompt.truncated
            lastChunks++
            found.addAll(run(prompt, text))
            at = end
        }
        classSum?.let { sum -> if (lastChunks > 0) lastClass = FloatArray(sum.size) { sum[it] / lastChunks } }
        return found
    }

    private fun run(prompt: GlinerTokenizer.Prompt, text: String): List<Entity> {
        val tokens = prompt.ids.size
        val wordCount = prompt.wordTokenStart.size
        val queries = labels.size
        val inputs = HashMap<String, OnnxTensor>()
        try {
            inputs["input_ids"] = indexTensor("input_ids", longArrayOf(1, tokens.toLong()), LongArray(tokens) { prompt.ids[it].toLong() })
            inputs["attention_mask"] = indexTensor("attention_mask", longArrayOf(1, tokens.toLong()), LongArray(tokens) { 1L })
            inputs["text_word_indices"] = indexTensor(
                "text_word_indices",
                longArrayOf(1, wordCount.toLong()),
                LongArray(wordCount) { prompt.wordTokenStart[it].toLong() },
            )
            inputs["text_word_mask"] = indexTensor("text_word_mask", longArrayOf(1, wordCount.toLong()), LongArray(wordCount) { 1L })
            inputs["query_marker_indices"] = indexTensor(
                "query_marker_indices",
                longArrayOf(1, queries.toLong()),
                LongArray(queries) { prompt.queryMarkers.getOrElse(it) { 0 }.toLong() },
            )
            inputs["query_marker_mask"] = indexTensor("query_marker_mask", longArrayOf(1, queries.toLong()), LongArray(queries) { 1L })
            // classification of the chunk (place type) when asked; relation groups stay empty by declaration
            val choices = prompt.clsMarkers.size
            inputs["cls_marker_indices"] = indexTensor("cls_marker_indices", longArrayOf(1, choices.toLong()), LongArray(choices) { prompt.clsMarkers[it].toLong() })
            inputs["cls_marker_mask"] = indexTensor("cls_marker_mask", longArrayOf(1, choices.toLong()), LongArray(choices) { 1L })
            if (session.inputNames.contains("rel_marker_indices")) {
                inputs["rel_marker_indices"] = indexTensor("rel_marker_indices", longArrayOf(1, 0), LongArray(0))
                inputs["rel_marker_mask"] = indexTensor("rel_marker_mask", longArrayOf(1, 0), LongArray(0))
            }
            session.run(inputs).use { result ->
                if (choices > 0) classSum?.let { sum ->
                    val logits = tensorFloats(tensor(result, "cls_logits"))
                    if (logits.size == choices) {
                        var max = Float.NEGATIVE_INFINITY
                        for (v in logits) if (v > max) max = v
                        var z = 0.0
                        val e = DoubleArray(choices) { i -> kotlin.math.exp((logits[i] - max).toDouble()).also { z += it } }
                        for (i in 0 until choices) sum[i] += (e[i] / z).toFloat()
                    }
                }
                val rawIndices = tensorInts(tensor(result, "pair_indices"))
                val rawLogits = tensorFloats(tensor(result, "pair_logits"))
                val rawValid = tensorBits(tensor(result, "pair_valid"))
                if (rawLogits.isEmpty()) return emptyList()
                val spansPerQuery = rawIndices.size / queries
                val candidatesPerQuery = rawLogits.size / queries
                val pairIndices = Array(queries) { q -> IntArray(spansPerQuery) { i -> rawIndices[q * spansPerQuery + i] } }
                val pairLogits = Array(queries) { q -> FloatArray(candidatesPerQuery) { i -> rawLogits[q * candidatesPerQuery + i] } }
                val pairValid = Array(queries) { q ->
                    BooleanArray(candidatesPerQuery) { i ->
                        val idx = q * candidatesPerQuery + i
                        idx < rawValid.size && rawValid[idx]
                    }
                }
                var validCount = 0
                for (b in rawValid) if (b) validCount++
                var maxLogit = Float.NEGATIVE_INFINITY
                for (v in rawLogits) if (v > maxLogit) maxLogit = v
                lastStats = "токенов=$tokens слов=$wordCount кандидатов=$candidatesPerQuery " +
                    "валидных=$validCount маркеры=${prompt.queryMarkers.joinToString(",")} " +
                    "макс.логит=${if (maxLogit.isFinite()) "%.2f".format(maxLogit) else "нет"}"
                return GlinerDecoder.decode(pairIndices, pairLogits, pairValid, prompt.words, text).map { m ->
                    Entity(labels.getOrElse(m.field) { "?" }, m.text, m.score, m.charStart, m.charEnd)
                }
            }
        } finally {
            inputs.values.forEach { runCatching { it.close() } }
        }
    }

    private fun tensor(result: OrtSession.Result, name: String): OnnxTensor {
        val value = result.get(name).orElse(null)
            ?: throw IllegalStateException("в графе нет выхода '$name', есть ${session.outputNames}")
        return value as? OnnxTensor
            ?: throw IllegalStateException("выход '$name' не является тензором")
    }

    /** Masks are float32 in some exports and int64 in others; the declared type of the session decides. */
    private fun indexTensor(name: String, shape: LongArray, values: LongArray): OnnxTensor {
        val info = session.inputInfo[name]?.info as? TensorInfo
        return if (info != null && info.type == OnnxJavaType.FLOAT) {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(values.size) { if (values[it] != 0L) 1f else 0f }), shape)
        } else {
            OnnxTensor.createTensor(env, LongBuffer.wrap(values), shape)
        }
    }

    /** Declared input types of the session, for the diagnostics record. */
    val inputTypes: String
        get() = session.inputInfo.entries.joinToString(", ") {
            "${it.key}:${(it.value.info as? TensorInfo)?.type}"
        }

    fun close() {
        runCatching { session.close() }
    }

    companion object {
        private const val TAG = "GlinerExtractor"
        const val MODEL_NAME = "gliner25.onnx"
        /** Words per graph call: well inside the 510-token window, and long paragraphs are covered by several calls. */
        private const val CHUNK_WORDS = 120

        fun modelFile(ctx: Context): File = File(ctx.filesDir, "gliner/$MODEL_NAME")

        fun isReady(ctx: Context): Boolean = modelFile(ctx).length() > 100_000_000L

        /** Loads the extractor, or null when the model or the vocabulary is not on the device yet. */
        /** Задача классификации куска: тип места (как акустика сцен: [PLACE_CODES]). */
        const val TASK = "тип места"
        /** Метки классификатора по-русски — на замере (4 книги) 46 % по абзацу и 70 % по сцене против облака. */
        val PLACE_LABELS = listOf("на улице, под открытым небом", "в комнате, в квартире или доме", "в большом помещении: офис, магазин, ресторан",
            "в зале: церковь, театр, вокзал, суд", "в транспорте: машина, поезд, самолёт, лодка", "под землёй: пещера, подвал, туннель")
        /** Коды акустики разметки сцен для [PLACE_LABELS], в том же порядке. */
        val PLACE_CODES = listOf("outdoor", "room", "large_room", "hall", "vehicle", "cave")

        fun open(ctx: Context, labels: List<String> = listOf("персона", "место"), threads: Int = 4,
                 classes: List<String> = emptyList()): GlinerExtractor? {
            val model = modelFile(ctx)
            if (!model.exists()) {
                Log.w(TAG, "model missing: ${model.absolutePath}")
                return null
            }
            return runCatching {
                val vocab = File(ctx.filesDir, "gliner/vocab.bin")
                val added = File(ctx.filesDir, "gliner/added.json")
                copyAsset(ctx, "gliner/vocab.bin", vocab)
                copyAsset(ctx, "gliner/added.json", added)
                val tokenizer = GlinerTokenizer.load(vocab, added)
                val env = OrtEnvironment.getEnvironment()
                val clamped = threads.coerceIn(1, Runtime.getRuntime().availableProcessors().coerceAtMost(4))
                val session = OrtSession.SessionOptions().use { options ->
                    options.setIntraOpNumThreads(clamped)
                    options.setInterOpNumThreads(1)
                    options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    options.addConfigEntry("session.intra_op.allow_spinning", "0")
                    options.addConfigEntry("session.inter_op.allow_spinning", "0")
                    env.createSession(model.absolutePath, options)
                }
                GlinerExtractor(env, session, tokenizer, labels, classes)
            }.onFailure { Log.e(TAG, "open failed: ${it.javaClass.simpleName}: ${it.message}", it) }.getOrNull()
        }

        /** Copies an asset when it is missing or differs in size, so an app update refreshes it. */
        private fun copyAsset(ctx: Context, name: String, target: File) {
            target.parentFile?.mkdirs()
            val expected = runCatching { ctx.assets.openFd(name).use { it.length } }.getOrDefault(-1L)
            if (target.exists() && (expected < 0 || target.length() == expected)) return
            ctx.assets.open(name).use { input -> target.outputStream().use { input.copyTo(it) } }
        }
    }
}

/** Zero-boxing NIO buffer readers for ONNX Runtime tensors (with fallback to nested Java arrays). */
private fun tensorFloats(t: OnnxTensor): FloatArray {
    t.floatBuffer?.let { buf ->
        val dup = buf.duplicate(); dup.rewind()
        return FloatArray(dup.remaining()).also { dup.get(it) }
    }
    val out = ArrayList<Float>(); floats(t.value, out); return out.toFloatArray()
}

private fun tensorInts(t: OnnxTensor): IntArray {
    t.longBuffer?.let { buf ->
        val dup = buf.duplicate(); dup.rewind()
        return IntArray(dup.remaining()) { dup.get().toInt() }
    }
    t.intBuffer?.let { buf ->
        val dup = buf.duplicate(); dup.rewind()
        return IntArray(dup.remaining()).also { dup.get(it) }
    }
    val out = ArrayList<Int>(); ints(t.value, out); return out.toIntArray()
}

private fun tensorBits(t: OnnxTensor): BooleanArray {
    t.byteBuffer?.let { buf ->
        val dup = buf.duplicate(); dup.rewind()
        return BooleanArray(dup.remaining()) { dup.get().toInt() != 0 }
    }
    t.longBuffer?.let { buf ->
        val dup = buf.duplicate(); dup.rewind()
        return BooleanArray(dup.remaining()) { dup.get() != 0L }
    }
    t.intBuffer?.let { buf ->
        val dup = buf.duplicate(); dup.rewind()
        return BooleanArray(dup.remaining()) { dup.get() != 0 }
    }
    val out = ArrayList<Boolean>(); bits(t.value, out); return out.toBooleanArray()
}

/** Fallback walkers for non-buffer ONNX types. */
private fun ints(value: Any?, out: MutableList<Int>) {
    when (value) {
        is LongArray -> value.forEach { out.add(it.toInt()) }
        is IntArray -> value.forEach { out.add(it) }
        is Array<*> -> value.forEach { ints(it, out) }
        is Number -> out.add(value.toInt())
    }
}

private fun floats(value: Any?, out: MutableList<Float>) {
    when (value) {
        is FloatArray -> value.forEach { out.add(it) }
        is DoubleArray -> value.forEach { out.add(it.toFloat()) }
        is Array<*> -> value.forEach { floats(it, out) }
        is Number -> out.add(value.toFloat())
    }
}

private fun bits(value: Any?, out: MutableList<Boolean>) {
    when (value) {
        is BooleanArray -> value.forEach { out.add(it) }
        // ONNX Runtime maps uint8 to a byte array, and that is how pair_valid comes out of this export
        is ByteArray -> value.forEach { out.add(it.toInt() != 0) }
        is ShortArray -> value.forEach { out.add(it.toInt() != 0) }
        is IntArray -> value.forEach { out.add(it != 0) }
        is LongArray -> value.forEach { out.add(it != 0L) }
        is Array<*> -> value.forEach { bits(it, out) }
        is Number -> out.add(value.toInt() != 0)
    }
}
