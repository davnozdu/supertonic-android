package com.brahmadeo.supertonic.tts.foreign

import android.content.Context
import com.brahmadeo.supertonic.tts.utils.ResumableModelFile
import com.brahmadeo.supertonic.tts.utils.SpeechLoudness
import com.brahmadeo.supertonic.tts.utils.StreamingPcmResampler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipInputStream

/** Голоса других языков внутри Skaz, без чужих движков и без сети: Supertonic 3 (один пакет на 31 язык, живее) и Piper (32 МБ на
 * голос, легче). Скачиваются по кнопке. Движок языка записан в «foreign_languages» как «skaz:supertonic:F1» или «skaz:piper:de_DE-thorsten». */
object OwnVoices {
    const val PREFIX = "skaz:"
    const val SUPERTONIC = "supertonic"
    class Asset(val name: String, val size: Long, val sha: String)
    class Piper(val id: String, val language: String, val title: String, val license: String, val espeak: String, val rate: Int, val noise: Float, val length: Float, val width: Float, val diphthongs: Boolean, val file: Asset)
    class Catalog(val base: String, val supertonic: List<Asset>, val languages: Set<String>, val espeak: Asset, val phonemes: Map<String, Int>, val piper: List<Piper>)

    @Volatile private var loaded: Catalog? = null
    fun catalog(ctx: Context): Catalog = loaded ?: parse(ctx.assets.open("foreign_voices.json").bufferedReader().use { it.readText() }).also { loaded = it }
    internal fun parse(json: String): Catalog {
        val o = JSONObject(json); fun asset(a: JSONObject) = Asset(a.getString("name"), a.getLong("size"), a.getString("sha256"))
        val s = o.getJSONObject("supertonic"); val f = s.getJSONArray("files"); val l = s.getJSONArray("languages"); val p = o.getJSONArray("piper"); val m = o.getJSONObject("phonemes")
        return Catalog(o.getString("base"), List(f.length()) { asset(f.getJSONObject(it)) }, List(l.length()) { l.getString(it) }.toSet(), asset(o.getJSONObject("espeak")), m.keys().asSequence().associateWith { m.getInt(it) },
            List(p.length()) { p.getJSONObject(it).let { v -> Piper(v.getString("id"), v.getString("language"), v.getString("name") + ", " + v.getString("gender"), v.getString("license"), v.getString("espeak"), v.getInt("rate"),
                v.getDouble("noise").toFloat(), v.getDouble("length").toFloat(), v.getDouble("width").toFloat(), v.getBoolean("diphthongs"), asset(v.getJSONObject("file"))) } })
    }

    fun root(ctx: Context) = File(ctx.filesDir, "foreign-voices")
    /** Голоса, из которых можно выбрать для языка: ключ движка и подпись. */
    fun options(ctx: Context, language: String): List<Pair<String, String>> {
        val c = catalog(ctx)
        return (if (language in c.languages) (1..5).flatMap { n -> listOf("F$n" to "женский $n", "M$n" to "мужской $n") }.sortedBy { it.first }.map { "$PREFIX$SUPERTONIC:${it.first}" to "Skaz · Supertonic, ${it.second}" } else emptyList()) +
            c.piper.filter { it.language == language }.map { "${PREFIX}piper:${it.id}" to "Skaz · Piper, ${it.title}" }
    }
    private fun files(ctx: Context, engine: String): List<Asset> {
        val c = catalog(ctx); val id = engine.substringAfterLast(':')
        return if (engine.startsWith("$PREFIX$SUPERTONIC:")) c.supertonic else c.piper.firstOrNull { it.id == id }?.let { listOf(c.espeak, it.file) }.orEmpty()
    }
    fun megabytes(ctx: Context, engine: String) = (files(ctx, engine).filter { !done(ctx, it) }.sumOf { it.size } / 1_000_000).toInt().coerceAtLeast(1)
    private fun done(ctx: Context, a: Asset) = File(root(ctx), a.name + ".ok").let { it.isFile && it.readText() == a.sha } && (a.name.endsWith(".zip") || File(root(ctx), a.name).length() == a.size)
    fun ready(ctx: Context, engine: String) = files(ctx, engine).let { f -> f.isNotEmpty() && f.all { runCatching { done(ctx, it) }.getOrDefault(false) } }
    /** Может ли этот голос говорить на [language]. */
    fun speaks(ctx: Context, engine: String, language: String): Boolean {
        val c = catalog(ctx)
        return if (engine.startsWith("$PREFIX$SUPERTONIC:")) language in c.languages else c.piper.any { it.id == engine.substringAfterLast(':') && it.language == language }
    }

    private val lock = Mutex()
    suspend fun download(ctx: Context, engine: String, progress: (Int) -> Unit) = com.brahmadeo.supertonic.tts.utils.ModelDownloadForeground.run(ctx) { withContext(Dispatchers.IO) { lock.withLock {
        val dir = root(ctx).apply { mkdirs() }; val need = files(ctx, engine).filter { !done(ctx, it) }; val total = need.sumOf { it.size }.coerceAtLeast(1); var before = 0L
        for (a in need) {
            val file = File(dir, a.name)
            ResumableModelFile.fetch("${catalog(ctx).base}/${a.name}", file, a.size, a.sha) { got, _ -> progress(((before + got) * 100 / total).toInt()) }
            if (a.name.endsWith(".zip")) { unpack(file, dir); file.delete() }
            File(dir, a.name + ".ok").writeText(a.sha); before += a.size
        }
    } } }
    private fun unpack(zip: File, dir: File) = ZipInputStream(zip.inputStream().buffered()).use { z ->
        while (true) {
            val e = z.nextEntry ?: break; val target = File(dir, e.name)
            require(!e.isDirectory && target.canonicalPath.startsWith(dir.canonicalPath + File.separator)) { "zip" }
            target.parentFile!!.mkdirs(); val part = File(target.path + ".part"); part.outputStream().use { z.copyTo(it) }; check(part.renameTo(target))
        }
    }
    /** Удалить скачанный пакет этого голоса (у Piper — только сам голос). */
    fun delete(ctx: Context, engine: String) {
        close(); val c = catalog(ctx)
        for (a in files(ctx, engine)) if (a !== c.espeak) { File(root(ctx), a.name).delete(); File(root(ctx), a.name + ".ok").delete() }
    }

    /** Имя голоса для Android TTS («de-skaz-supertonic-F1») и обратно: чужое приложение само выбирает, кто говорит. */
    fun voiceName(language: String, engine: String) = "$language-skaz-" + engine.removePrefix(PREFIX).replace(':', '-')
    fun engineOf(voiceName: String?): String? = voiceName?.substringAfter("-skaz-", "")?.takeIf { it.isNotEmpty() }?.let { PREFIX + it.replaceFirst('-', ':') }
    /** Скачанные голоса языка. */
    fun installed(ctx: Context, language: String) = options(ctx, language).map { it.first }.filter { ready(ctx, it) }

    interface Engine : AutoCloseable { fun say(text: String, language: String, voice: String, speed: Float): Pair<FloatArray, Int> }
    private var supertonic: Engine? = null
    private val piper = LinkedHashMap<String, Engine>()

    /** PCM16 моно с частотой [targetRate]. Вызывается под замком [ForeignTts]. */
    @Synchronized fun synthesize(ctx: Context, engine: String, text: String, language: String, speed: Float, targetRate: Int, gain: Float): ByteArray {
        val voice = engine.substringAfterLast(':')
        val used = if (engine.startsWith("$PREFIX$SUPERTONIC:")) supertonic ?: SupertonicVoice(ctx).also { supertonic = it }
            else piper[voice] ?: run {
                if (piper.size >= 2) piper.entries.first().let { it.value.close(); piper.remove(it.key) }
                PiperVoice(ctx, catalog(ctx).piper.first { it.id == voice }).also { piper[voice] = it }
            }
        val (samples, rate) = used.say(text, language, voice, speed)
        val bytes = SpeechLoudness.Stream(gain, ctx.getSharedPreferences("SupertonicPrefs", 0).getBoolean("voice_loudness_normalization", true)).pcm(samples)
        return if (rate == targetRate) bytes else StreamingPcmResampler(rate, targetRate).let { it.feed(bytes) + it.finish() }
    }
    @Synchronized fun close() { supertonic?.close(); supertonic = null; piper.values.forEach { it.close() }; piper.clear() }
}
