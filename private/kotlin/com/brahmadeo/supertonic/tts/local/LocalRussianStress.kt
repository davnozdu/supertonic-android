package com.brahmadeo.supertonic.tts.local

import android.content.Context
import android.util.Log
import org.json.JSONObject
import org.pytorch.IValue
import org.pytorch.LiteModuleLoader
import org.pytorch.Module
import org.pytorch.Tensor
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Shared offline Silero Stress: context BERT for homographs, word accentor, safe ё dictionary.
 * Existing explicit stress (including LLM/user lexicon) and written ё are never overwritten. */
object LocalRussianStress {
    private var data: JSONObject? = null
    private var yoDictionary: com.brahmadeo.supertonic.tts.utils.BinaryAccentDictionary? = null
    private var accentor: Module? = null
    private var homo: Module? = null
    /** Silero 1.5 phrase rules (assets/silero_phrases.tsv.gz) + its context cleaning; null when not loaded. */
    private var homoContext: SileroHomoContext? = null
    private var lastUsed = 0L
    private val words = Regex("[+А-Яа-яЁё\\u0301]+")
    private val encodeTokensRe = Regex("\\[/?HOMO\\]|[\\p{L}\\p{N}]+|[^\\p{L}\\p{N}\\s]")
    private val plusAcuteRe = Regex("\\+([аеёиоуыэюяАЕЁИОУЫЭЮЯ])")
    private val textPrefixRe = Regex("текст\\s+$", RegexOption.IGNORE_CASE)
    private val properNames = mapOf("Лене" to "Л+ене", "Дарье" to "Д+арье", "Пети" to "П+ети", "Алле" to "+Алле", "Инге" to "+Инге")
    private const val vowels = "аеёиоуыэюя"
    private val cache = object : LinkedHashMap<String, String>(128, .75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String,String>?) = size > 512
    }
    @Synchronized fun clearCache() { cache.clear() }
    @Synchronized fun unload() {
        if (accentor == null && homo == null && data == null) return
        runCatching { accentor?.destroy() }; runCatching { homo?.destroy() }
        accentor = null; homo = null; data = null
        runCatching { yoDictionary?.close() }; yoDictionary = null; homoContext = null
        cache.clear()
        Log.i("LocalRussian", "Stress models unloaded")
    }
    init {
        Executors.newSingleThreadScheduledExecutor { Thread(it, "LocalStressIdle").apply { isDaemon = true } }
            .scheduleWithFixedDelay({ synchronized(this) {
                if (accentor != null && android.os.SystemClock.elapsedRealtime() - lastUsed > 120000) {
                    unload()
                }
            } }, 15, 15, TimeUnit.SECONDS)
    }
    private fun load(ctx: Context) {
        if (data != null) return
        val root = LocalRussianAssets.root(ctx)
        val json = JSONObject(File(root, "stress.json").readText())
        try {
            runCatching { org.pytorch.LitePyTorchAndroid.setNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(1, 2)) }
            accentor = LiteModuleLoader.load(File(root,"accentor.ptl").path)
            homo = LiteModuleLoader.load(File(root,"homo.ptl").path)
            yoDictionary = com.brahmadeo.supertonic.tts.utils.BinaryAccentDictionary.open(File(root,"yo.sacc"))
            data = json
            homoContext = runCatching {
                val table = LocalRussianAssets.openTable(ctx, "silero_phrases.tsv").useLines { SileroHomoContext.load(it) }
                SileroHomoContext { table[it] }
            }.getOrElse { Log.w("LocalRussian", "Silero phrase rules unavailable: ${it.javaClass.simpleName}"); SileroHomoContext { null } }
        } catch (t: Throwable) { accentor?.destroy(); homo?.destroy(); accentor = null; homo = null; throw t }
    }
    // Standard greedy WordPiece, with the homograph markers kept as special tokens.
    private fun encode(text: String, bert: JSONObject): LongArray {
        val vocab = bert.getJSONObject("vocab")
        val ids = mutableListOf(bert.getLong("cls"))
        val tokens = encodeTokensRe.findAll(text).map { it.value }
        for (token in tokens) {
            if (vocab.has(token)) { ids += vocab.getLong(token); continue }
            val pieces = mutableListOf<Long>(); var start = 0
            while (start < token.length) {
                var end = token.length
                var found: String? = null
                while (end > start) {
                    val piece = (if (start > 0) "##" else "") + token.substring(start,end)
                    if (vocab.has(piece)) { found = piece; break }; end--
                }
                if (found == null) { pieces.clear(); pieces += bert.getLong("unk"); break }
                pieces += vocab.getLong(found); start = end
            }
            ids += pieces
        }
        ids += bert.getLong("sep")
        return ids.toLongArray()
    }
    private fun restoreCase(original: String, variant: String): String {
        var pos = 0
        return variant.map { c ->
            if (c == '+') c else c.let { if (original.getOrNull(pos++)?.isUpperCase() == true) it.uppercaseChar() else it }
        }.joinToString("")
    }
    private fun plusToAcute(v: String) = plusAcuteRe.replace(v) { it.groupValues[1] + "\u0301" }
    /** Safe ё form of a word from the verified ё table ("черный" -> "чёрный"), or null. Lowercase lookup. */
    @Synchronized fun yoForm(ctx: Context, word: String): String? = runCatching {
        if (!LocalRussianAssets.ready(ctx)) return@runCatching null
        load(ctx); lastUsed = android.os.SystemClock.elapsedRealtime()
        yoDictionary?.lookup(word.lowercase().toByteArray(Charsets.UTF_8))?.let(::plusToAcute)
    }.getOrNull()
    /** The two stressed variants of a Silero homograph ("уж\u0301е", "у\u0301же"), or null. */
    @Synchronized fun homographVariants(ctx: Context, word: String): List<String>? = runCatching {
        if (!LocalRussianAssets.ready(ctx)) return@runCatching null
        load(ctx); lastUsed = android.os.SystemClock.elapsedRealtime()
        val array = data!!.getJSONObject("homodict").optJSONArray(word.lowercase().replace("\u0301", "").replace("+", ""))
        if (array == null || array.length() != 2) null else (0..1).map { plusToAcute(array.getString(it)) }
    }.getOrNull()
    /** Whether Silero Stress lists [word] as a homograph (its stress depends on the sentence). */
    @Synchronized fun isHomograph(ctx: Context, word: String): Boolean = runCatching {
        if (!LocalRussianAssets.ready(ctx)) return@runCatching true
        load(ctx); lastUsed = android.os.SystemClock.elapsedRealtime()
        data!!.getJSONObject("homodict").has(word.lowercase().replace("\u0301", "").replace("+", ""))
    }.getOrDefault(true)
    /** [force]: even with «Silero Stress» switched off (a «Умная книга» retelling is always stressed by it). */
    @Synchronized fun apply(ctx: Context, text: String, force: Boolean = false): String {
        if (!LocalRussianAssets.ready(ctx) || (!force && !com.brahmadeo.supertonic.tts.utils.StressOptions.silero(ctx))) return text
        cache[text]?.let { return it }
        val started = android.os.SystemClock.elapsedRealtime()
        lastUsed = started
        return try {
            load(ctx)
            val d = data!!; val exceptions = d.getJSONObject("exceptions")
            val homodict = d.getJSONObject("homodict"); val bert = d.getJSONObject("bert")
            val candidates = words.findAll(text).filter { m ->
                val word=m.value; val lower=word.lowercase()
                '+' !in word && '\u0301' !in word && 'ё' !in lower && lower.count { it in vowels } > 1 &&
                    !exceptions.has(lower) && !homodict.has(lower) &&
                    com.brahmadeo.supertonic.tts.utils.AccentDictionaryManager.apply(word,"ru") == word && yoDictionary?.lookup(word.toByteArray(Charsets.UTF_8)) == null
            }.toList()
            val predicted = mutableMapOf<Int,Pair<FloatArray,FloatArray>>()
            if(candidates.isNotEmpty()) {
                val out=accentor!!.forward(IValue.listFrom(*candidates.map { IValue.from(it.value.lowercase()) }.toTypedArray())).toTuple()
                val st=out[0].toTensor().dataAsFloatArray;val yp=out[1].toTensor().dataAsFloatArray
                val stWidth=st.size/candidates.size;val yoWidth=yp.size/candidates.size
                candidates.forEachIndexed { i,m -> predicted[m.range.first]=st.copyOfRange(i*stWidth,(i+1)*stWidth) to yp.copyOfRange(i*yoWidth,(i+1)*yoWidth) }
            }
            var result = words.replace(text) { m ->
                val original = m.value
                if ('+' in original || '\u0301' in original || 'ё' in original || 'Ё' in original) return@replace original
                val lower = original.lowercase()
                if(lower=="светло" && text.getOrNull(m.range.last+1)!='-' && text.getOrNull(m.range.last+1)!='–')
                    return@replace restoreCase(original,"светл+о")
                // Capitalized personal names remain names, never guessed as a different ё-name.
                properNames[original]?.let { return@replace it }
                if (original == "Семена" && m.range.first > 0 && !com.brahmadeo.supertonic.tts.utils.SentenceStart.at(text, m.range.first))
                    return@replace "Семёна"
                yoDictionary?.lookup(original.toByteArray(Charsets.UTF_8))?.let { return@replace it }
                if (lower == "письма" && textPrefixRe.containsMatchIn(text.take(m.range.first)))
                    return@replace restoreCase(original,"письм+а")
                // Silero 1.5 order: phrase rules first, then the BERT classifier, both on its cleaned ±150-char context.
                val variants = homodict.optJSONArray(lower)
                val context = homoContext
                if (context != null && (context.hasPhrases(lower) || (variants != null && variants.length() == 2))) {
                    val marked = context.marked(text, m.range.first, m.range.last + 1, lower)
                    context.phrase(lower, marked)?.let { return@replace restoreCase(original, it) }
                    if (variants != null && variants.length() == 2) {
                        val ids = encode(marked,bert)
                        val start = ids.indexOf(bert.getLong("homo_start")); val end = ids.indexOf(bert.getLong("homo_end"))
                        if (start >= 0 && end > start && ids.size <= 512) {
                            val score = homo!!.forward(IValue.from(Tensor.fromBlob(ids,longArrayOf(1,ids.size.toLong()))),
                                IValue.from(Tensor.fromBlob(longArrayOf(start.toLong()),longArrayOf(1))),
                                IValue.from(Tensor.fromBlob(longArrayOf(end.toLong()),longArrayOf(1)))).toTensor().dataAsFloatArray[0]
                            val choices = (0..1).map { variants.getString(it) }.sorted()
                            return@replace restoreCase(original, choices[if (score > 0f) 1 else 0])
                        }
                    }
                }
                val positions = lower.indices.filter { lower[it] in vowels }
                if (positions.isEmpty()) return@replace original
                val ex = exceptions.optJSONArray(lower)
                if (ex != null) {
                    val stress = ex.getInt(0); val yoAt = ex.getInt(1)
                    var value = original
                    if (yoAt in value.indices && value[yoAt].lowercaseChar() == 'е')
                        value = value.substring(0,yoAt) + (if (value[yoAt].isUpperCase()) "Ё" else "ё") + value.substring(yoAt+1)
                    return@replace if (stress in value.indices) value.substring(0,stress)+"+"+value.substring(stress) else value
                }
                if (positions.size == 1) return@replace original
                val dictionary = com.brahmadeo.supertonic.tts.utils.AccentDictionaryManager.apply(original,"ru")
                if(dictionary != original) return@replace dictionary
                val prediction = predicted[m.range.first] ?: return@replace original
                val st = prediction.first
                val yp = prediction.second
                val index = positions.indices.maxByOrNull { st[it] } ?: 0
                val pos = positions[index]
                var value = original
                // ё is restored only from verified dictionary forms; word-model guesses
                // can invent ё in ordinary words such as "стенам".
                value.substring(0,pos)+"+"+value.substring(pos)
            }
            // «Буква ё · Silero» off: its stress stays on the same vowel, written е.
            if (!com.brahmadeo.supertonic.tts.utils.StressOptions.yoSilero(ctx)) result = com.brahmadeo.supertonic.tts.utils.RussianYoPolicy.apply(text, result, false)
            cache[text] = result
            Log.i("LocalRussian", "Offline stress/yo chars=${text.length} ms=${android.os.SystemClock.elapsedRealtime()-started}")
            result
        } catch (t: Throwable) {
            Log.e("LocalRussian", "Offline accentor failed; existing dictionary remains active", t); text
        } finally { lastUsed = android.os.SystemClock.elapsedRealtime() }
    }
}
