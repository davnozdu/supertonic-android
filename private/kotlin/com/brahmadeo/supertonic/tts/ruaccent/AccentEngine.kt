package com.brahmadeo.supertonic.tts.ruaccent

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.LongBuffer
import java.nio.channels.FileChannel
import kotlin.math.exp

/** RUAccent 2.0 (Den4ikAI, MIT) на ONNX Runtime: омографы всего предложения за один проход кодировщика, остальные
 * слова — словарь однозначных форм, потом символьная модель. Порядок и числа — как в ruaccent/v2/pipeline.py;
 * [common] — общие данные, [tier] — модель (small / medium / large). Не потокобезопасен. */
class AccentEngine(common: File, tier: File) : AutoCloseable {
    enum class Source { KEPT, CLITIC, RULE, HOMOGRAPH, DICTIONARY, MODEL, NONE }
    /** Слово исходного текста [start, end); [out] — с ё и «+» перед ударной, регистр не важен. */
    class Word(val start: Int, val end: Int, val out: String, val source: Source, val confidence: Float, val first: Boolean)

    private class Homograph(val top: Int, val pattern: Int, val rows: IntArray, val forms: Array<String>)
    private class Meta(v: List<String>) {
        val dim = v[0].toInt(); val scale = v[1].toFloat(); val maxWord = v[2].toInt()
        val major = v[3].toFloat(); val minor = v[4].toFloat(); val tagMin = v[6].toFloat(); val gate = v[7].toFloat()
    }

    private val env = OrtEnvironment.getEnvironment()
    private val lexicon = AccentLexicon(File(common, "dict.bin"))
    private val tokenizer = AccentTokenizer(File(common, "bpe.bin"))
    private val homographs = HashMap<String, Homograph>(20_000)
    private val patterns = File(common, "morph.txt").readLines()
    private val byTag = HashMap<String, Map<Int, String>>()
    private val clitics = HashSet<String>()
    private val tails = ArrayList<String>()
    private val casePins = HashMap<String, Pair<String, String>>()
    private val phrases = HashMap<String, ArrayList<Pair<List<String>, String>>>()
    private val meta = Meta(File(tier, "context.meta").readText().trim().split(' '))
    private val readings: ByteBuffer
    private val context: OrtSession
    private val characters: OrtSession
    private val charTemperature: Float
    private val yoThreshold: Float
    private val spelled = HashMap<String, Spelled>()
    private class Spelled(val stress: Int, val yo: Set<Int>, val confidence: Float)

    init {
        File(common, "homographs.tsv").forEachLine { line ->
            val p = line.split('\t'); val c = p[3].split(',')
            homographs[p[0]] = Homograph(p[1].toInt(), p[2].toInt(), IntArray(c.size) { c[it].substringBefore(':').toInt() },
                Array(c.size) { c[it].substringAfter(':') })
        }
        File(common, "pick.tsv").forEachLine { line ->
            byTag[line.substringBefore('\t')] = line.substringAfter('\t').split(',').associate { it.substringBefore(':').toInt() to it.substringAfter(':') }
        }
        File(common, "rules.tsv").forEachLine { line ->
            val p = line.split('\t')
            when (p[0]) {
                "clitic" -> clitics += p[1]
                "tail" -> tails += "-" + p[1]
                "case" -> casePins[p[1]] = p[2] to p[3]
                "ngram" -> phrases.getOrPut(p[1]) { ArrayList() } += (if (p[2] == "*") emptyList() else p[2].split(' ')) to p[3]
            }
        }
        readings = RandomAccessFile(File(tier, "readings.f16"), "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()) }
            .order(ByteOrder.LITTLE_ENDIAN)
        val own = File(tier, "stress.onnx").isFile
        val m = File(if (own) tier else common, "stress.meta").readText().trim().split(' ')
        charTemperature = m[0].toFloat(); yoThreshold = m[1].toFloat()
        context = open(File(tier, "context.onnx"))
        characters = try { open(File(if (own) tier else common, "stress.onnx")) } catch (t: Throwable) { context.close(); throw t }
    }

    /** Один поток: два тратят вдвое больше процессора и на телефоне не быстрее. */
    private fun open(file: File): OrtSession = OrtSession.SessionOptions().use { o ->
        o.setIntraOpNumThreads(1); o.setInterOpNumThreads(1)
        o.setCPUArenaAllocator(false); o.setMemoryPatternOptimization(false)
        env.createSession(file.path, o)
    }

    override fun close() { runCatching { context.close() }; runCatching { characters.close() } }

    /** Есть ли такая словоформа (строчными). */
    fun known(word: String): Boolean = AccentText.key(word).let { it in homographs || it in byTag || lexicon.lookup(it) != null }

    fun words(text: String): List<Word> = AccentText.sentences(text).flatMap { sentence(text, it) }

    private class Item(val start: Int, val end: Int, val word: String, val key: String) {
        var out = word; var source = Source.NONE; var confidence = 0f
        fun set(o: String, s: Source, p: Float = 1f) { out = o; source = s; confidence = p }
    }

    private fun sentence(whole: String, range: IntRange): List<Word> {
        val raw = whole.substring(range.first, range.last + 1)
        val clean = AccentText.clean(raw); val text = clean.text
        val items = WORD.findAll(text).map { Item(it.range.first, it.range.last + 1, it.value, AccentText.key(it.value)) }.toList()
        if (items.isEmpty()) return emptyList()
        fun from(i: Item) = clean.offsets[i.start]
        // Знак ударения стоит после гласной, поэтому конец слова в исходной строке — до следующей оставленной буквы.
        fun to(i: Item): Int { var e = clean.offsets[i.end - 1] + 1; while (e < raw.length && raw[e] == '\u0301') e++; return e }
        val ask = ArrayList<Item>(); val rest = ArrayList<Item>()
        for ((i, w) in items.withIndex()) {
            val written = raw.substring(from(w), to(w))
            if ('+' in written || '\u0301' in written || raw.getOrNull(from(w) - 1) == '+') { w.source = Source.KEPT; continue }
            if (w.key in clitics) { w.source = Source.CLITIC; continue }
            val pin = phrase(items, i) ?: casePin(w, i == 0)
            if (pin != null) w.set(pin, Source.RULE)
            else if (w.key in homographs || w.key in byTag) ask += w
            else rest += w
        }
        if (ask.isNotEmpty()) homographs(text, ask, rest)
        ordinary(rest)
        return items.mapIndexed { i, w -> Word(range.first + from(w), range.first + to(w), w.out, w.source, w.confidence, i == 0) }
    }

    private fun phrase(items: List<Item>, i: Int): String? {
        val rules = phrases[items[i].key] ?: return null
        var best = 0; var found: String? = null
        for ((words, form) in rules) {
            if (words.isEmpty()) { if (best == 0) found = form; continue }
            for (j in words.indices) {
                if (words[j] != items[i].key || i - j < 0 || i - j + words.size > items.size) continue
                if (words.size > best && words.indices.all { items[i - j + it].key == words[it] }) { best = words.size; found = form }
            }
        }
        return found
    }

    private fun casePin(w: Item, first: Boolean): String? {
        val pair = casePins[w.key] ?: return null
        if (w.word.none { it.isUpperCase() }) return pair.first
        return if (!first && w.word[0].isUpperCase() && w.word.length > 1 && w.word.drop(1).none { it.isUpperCase() }) pair.second else null
    }

    private fun homographs(text: String, targets: List<Item>, rest: MutableList<Item>) {
        val plain = AccentText.plain(text)
        val ids = ArrayList<Int>(); ids += tokenizer.cls
        val spans = ArrayList<IntArray>(); var pos = 0
        for (t in targets) {
            val chunk = plain.substring(pos, t.start)
            ids += tokenizer.encode(chunk.trimEnd(' '))
            val w = tokenizer.encode((if (chunk.endsWith(" ")) " " else "") + plain.substring(t.start, t.end))
            spans += intArrayOf(ids.size, ids.size + minOf(w.size, meta.maxWord))
            ids += w; pos = t.end
        }
        ids += tokenizer.encode(plain.substring(pos)); ids += tokenizer.sep
        if (ids.size > MAX_TOKENS) {
            while (ids.size >= MAX_TOKENS) ids.removeAt(ids.size - 1)
            ids += tokenizer.sep
            for (s in spans) { val a = s[0]; s[0] = minOf(a, MAX_TOKENS - 2); s[1] = minOf(maxOf(s[1], a + 1), MAX_TOKENS - 1) }
        }
        val n = ids.size
        val input = LongArray(n) { ids[it].toLong() }
        val mask = LongArray(n) { 1L }
        val words = LongArray(targets.size * n)
        for ((j, s) in spans.withIndex()) for (k in s[0] until s[1]) words[j * n + k] = 1L
        OnnxTensor.createTensor(env, LongBuffer.wrap(input), longArrayOf(1, n.toLong())).use { a ->
            OnnxTensor.createTensor(env, LongBuffer.wrap(mask), longArrayOf(1, n.toLong())).use { b ->
                OnnxTensor.createTensor(env, LongBuffer.wrap(words), longArrayOf(targets.size.toLong(), n.toLong())).use { c ->
                    context.run(mapOf("input_ids" to a, "attention_mask" to b, "word_mask" to c)).use { r ->
                        val vectors = (r.get("c").get() as OnnxTensor).floatBuffer
                        val morph = (r.get("morph").get() as OnnxTensor).floatBuffer
                        val tags = morph.remaining() / targets.size
                        for ((j, t) in targets.withIndex()) decide(t, vectors, j * meta.dim, topTag(morph, j * tags, tags), rest)
                    }
                }
            }
        }
    }

    private fun topTag(b: java.nio.FloatBuffer, at: Int, n: Int): Pair<Int, Float> {
        var best = 0; for (i in 1 until n) if (b.get(at + i) > b.get(at + best)) best = i
        var sum = 0.0; for (i in 0 until n) sum += exp((b.get(at + i) - b.get(at + best)).toDouble())
        return best to (1.0 / sum).toFloat()
    }

    private fun decide(t: Item, c: java.nio.FloatBuffer, at: Int, tag: Pair<Int, Float>, rest: MutableList<Item>) {
        val h = homographs[t.key]
        if (h == null) {
            val form = byTag.getValue(t.key)[tag.first]
            if (form != null && tag.second >= meta.tagMin) t.set(form, Source.HOMOGRAPH, tag.second) else rest += t
            return
        }
        val score = FloatArray(h.rows.size) { v ->
            var s = 0f; val row = h.rows[v] * meta.dim
            for (k in 0 until meta.dim) s += half(readings.getShort((row + k) * 2)) * c.get(at + k)
            s * meta.scale
        }
        val top = score.indices.maxBy { score[it] }
        val temperature = if (top == h.top) meta.major else meta.minor
        val p = DoubleArray(score.size) { exp(((score[it] - score[top]) / temperature).toDouble()) }
        val lower = t.word.lowercase()
        if ('ё' in lower) {
            val fits = BooleanArray(p.size) { v -> h.forms[v].replace("+", "").let { f -> f.length == lower.length && f.indices.all { i -> (f[i] == 'ё') == (lower[i] == 'ё') } } }
            if (fits.any { it }) for (v in p.indices) if (!fits[v]) p[v] = 0.0
        }
        val sum = p.sum()
        var pick = p.indices.maxBy { p[it] }
        val confidence = (p[pick] / sum).toFloat()
        // Не уверена в чтении, но уверена в форме слова (падеж, число): берётся чтение, у которого такая форма есть.
        if (confidence < meta.gate && tag.second >= meta.tagMin && h.pattern >= 0) {
            val ok = patterns[h.pattern][tag.first] - '0'
            if (ok != 0 && ok and (1 shl pick) == 0) pick = p.indices.filter { ok and (1 shl it) != 0 }.maxBy { p[it] }
        }
        t.set(h.forms[pick], Source.HOMOGRAPH, confidence)
    }

    private fun ordinary(items: List<Item>) {
        val unknown = LinkedHashSet<String>()
        // «кто-нибудь»: ударение только в первой части.
        fun head(w: Item) = w.word.lowercase().let { l -> tails.firstOrNull { l.endsWith(it) && l.length > it.length }?.let { l.dropLast(it.length) } ?: l }
        val heads = items.map(::head)
        for (h in heads) if (h !in spelled && h.any { it in VOWELS } && h.all { it in ALPHABET || it == 'ё' } && lexicon.lookup(AccentText.plain(h)) == null) unknown += h
        if (spelled.size > 50_000) spelled.clear()
        for (chunk in unknown.sortedBy { it.length }.chunked(64)) spell(chunk)
        for ((w, h) in items.zip(heads)) {
            if (h.none { it in VOWELS } || !h.all { it in ALPHABET || it == 'ё' }) continue
            val d = lexicon.lookup(AccentText.plain(h))
            val s = if (d != null) Spelled(d.stress, d.yo.toSet(), 1f) else spelled[h] ?: continue
            val out = StringBuilder(w.word)
            for (i in s.yo) if (out[i] == 'е') out[i] = 'ё' else if (out[i] == 'Е') out[i] = 'Ё'
            if (s.stress >= 0) out.insert(s.stress, '+')
            w.set(out.toString(), if (d != null) Source.DICTIONARY else Source.MODEL, s.confidence)
        }
    }

    private fun spell(words: List<String>) {
        val rows = words.map { w -> IntArray(minOf(w.length, 38) + 2).also { r ->
            r[0] = 1; for (i in 0 until r.size - 2) r[i + 1] = ALPHABET.indexOf(if (w[i] == 'ё') 'е' else w[i]).let { if (it < 0) 3 else it + 4 }; r[r.size - 1] = 2 } }
        val width = rows.maxOf { it.size }
        val ids = LongArray(words.size * width)
        for ((i, r) in rows.withIndex()) for (k in r.indices) ids[i * width + k] = r[k].toLong()
        OnnxTensor.createTensor(env, LongBuffer.wrap(ids), longArrayOf(words.size.toLong(), width.toLong())).use { t ->
            characters.run(mapOf("ids" to t)).use { r ->
                val st = (r.get("stress").get() as OnnxTensor).floatBuffer; val yo = (r.get("yo").get() as OnnxTensor).floatBuffer
                for ((i, w) in words.withIndex()) {
                    val n = rows[i].size; val at = i * width
                    var best = 0; for (k in 1 until n) if (st.get(at + k) > st.get(at + best)) best = k
                    val p = DoubleArray(n) { exp(((st.get(at + it) - st.get(at + best)) / charTemperature).toDouble()) }
                    val sum = p.sum()
                    var pos = best - 1; var confidence = p[best] / sum
                    if (pos !in w.indices || w[pos] !in VOWELS) pos = -1
                    val restored = (1 until n - 1).filter { w[it - 1] == 'е' && 1 / (1 + exp(-yo.get(at + it).toDouble())) > yoThreshold }.map { it - 1 }.toSet()
                    val all = (w.indices.filter { w[it] == 'ё' && it + 1 < n } + restored).toSortedSet()
                    if (!leavesYo(w, pos, all)) {
                        pos = all.maxBy { p[it + 1] }
                        val total = all.sumOf { p[it + 1] }
                        confidence = if (total > 0) p[pos + 1] / total else 1.0
                    }
                    spelled[w] = Spelled(pos, restored, confidence.toFloat())
                }
            }
        }
    }

    companion object {
        private val WORD = Regex("[А-Яа-яЁё]+(?:-[А-Яа-яЁё]+)*")
        private const val ALPHABET = "абвгдежзийклмнопрстуфхцчшщъыьэюя-"
        private const val VOWELS = "аеёиоуыэюя"
        private const val MAX_TOKENS = 512
        private val COMPOUND = listOf("трёх", "четырёх", "трех", "четырех")

        /** Может ли ударение стоять не на ё: только в сложных словах (трёхэта́жный, тёмно-си́ний). */
        internal fun leavesYo(word: String, pos: Int, yo: Set<Int>): Boolean {
            if (yo.isEmpty() || pos in yo || pos < 0 || '-' in word) return true
            val base = if (word.startsWith("по") || word.startsWith("не")) word.drop(2) else word
            if (COMPOUND.any { word.startsWith(it) || base.startsWith(it) }) return true
            val j = yo.min()
            return pos > j && (j + 1 until pos).any { word[it] in VOWELS }
        }

        internal fun half(h: Short): Float {
            val v = h.toInt() and 0xFFFF; val e = v ushr 10 and 31; val m = v and 1023
            val x = when (e) {
                0 -> m / 16777216f
                31 -> if (m == 0) Float.POSITIVE_INFINITY else Float.NaN
                else -> java.lang.Float.intBitsToFloat((e + 112 shl 23) or (m shl 13))
            }
            return if (v and 0x8000 != 0) -x else x
        }

        /** [out] («зам+ок») в регистре [original]: «Замо́к». Ударная ё и единственная гласная без знака. [yo] = false:
         * новые ё пишутся как е, ударение остаётся. */
        fun render(original: String, out: String, yo: Boolean): String {
            val plus = out.indexOf('+'); val bare = out.replace("+", "")
            if (bare.length != original.length || AccentText.key(bare) != AccentText.key(original)) return original
            val b = StringBuilder(original.length + 1)
            val many = bare.count { it.lowercaseChar() in VOWELS } > 1
            for (i in bare.indices) {
                val was = original[i]
                val c = if (bare[i].lowercaseChar() == 'ё' && was.lowercaseChar() == 'е' && yo) (if (was.isUpperCase()) 'Ё' else 'ё') else was
                b.append(c)
                if (i == plus && many && c.lowercaseChar() != 'ё') b.append('\u0301')
            }
            return b.toString()
        }
    }
}
