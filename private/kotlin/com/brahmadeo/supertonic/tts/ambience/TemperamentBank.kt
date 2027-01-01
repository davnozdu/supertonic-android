package com.brahmadeo.supertonic.tts.ambience

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Отдельная постоянная локальная база музыки по темпераментам сцен (`files/temperament-bank/`):
 * ужас, борьба/погоня, нагнетание/интрига, комедия, радость, романтика, грусть, тайна, спокойствие, эпик.
 *
 * Выкачивается с Freesound один раз по ключу пользователя ([FreesoundSettings]), выравнивается до −14 LUFS
 * в компактные 30-секундные AAC-клипы и сохраняется отдельно от временного кэша (`SoundCache`), чтобы
 * приложение брало её локально для любых книг без повторных загрузок и без генерации.
 */
internal object TemperamentBank {
    private const val TAG = "TemperamentBank"
    private const val PER_TEMPERAMENT = 4

    data class Spec(val mood: String, val label: String, val description: String, val queries: List<String>)

    val CATALOG: List<Spec> = listOf(
        Spec("horror", "ужас / паника / кошмар",
            "horror terror panic creepy scary eerie strings ambient drone instrumental",
            listOf("horror ambient instrumental", "scary creepy strings music", "horror nightmare drone music")),
        Spec("dark", "мрак / гнетущее предчувствие",
            "dark ominous sinister menacing grim foreboding dread cello ambient instrumental",
            listOf("dark ominous ambient music", "sinister eerie cello instrumental", "dark foreboding soundtrack")),
        Spec("tense", "нагнетание / саспенс / тревога",
            "tense suspense thriller uneasy anxious cello strings pulse instrumental",
            listOf("suspense tension cello music", "tense suspense strings instrumental", "anxious suspense ambient music")),
        Spec("thriller", "интрига / шпионаж / опасная игра",
            "thriller intrigue spy stealth covert conspiracy rhythmic bass strings instrumental",
            listOf("thriller spy instrumental music", "stealth intrigue ambient music", "suspense thriller soundtrack")),
        Spec("chase", "погоня / бегство / срочность",
            "chase pursuit escape frantic urgent fast percussion drums strings instrumental",
            listOf("chase action percussion music", "fast urgent pursuit instrumental", "frantic action drums music")),
        Spec("fight", "борьба / драка / схватка / экшен",
            "fight combat action struggle battle aggressive drums percussion strings instrumental",
            listOf("battle action drums music", "combat fight percussion instrumental", "intense action orchestral music")),
        Spec("mysterious", "тайна / мистика / загадка",
            "mysterious mystery enigmatic arcane mystical ambient piano strings instrumental",
            listOf("mysterious ambient piano music", "enigmatic mystical instrumental", "mystery soundtrack music")),
        Spec("noir", "детектив / нуар / ночной город",
            "noir detective smoky midnight crime jazz saxophone bass piano instrumental",
            listOf("noir jazz", "detective jazz", "dark jazz", "jazz saxophone", "smoky jazz")),
        Spec("comedy", "комедия / фарс / гротеск",
            "comedy comedic funny humorous silly cartoon pizzicato bassoon piano instrumental",
            listOf("comedy music", "funny music", "cartoon music", "silly music", "ragtime piano")),
        Spec("irony", "ирония / сарказм / лукавство",
            "ironic quirky mischievous cheeky witty pizzicato strings clarinet marimba instrumental",
            listOf("quirky music", "pizzicato music", "sneaky music", "mischievous music", "staccato strings")),
        Spec("playful", "озорство / шалость / лёгкость",
            "playful whimsical bouncy lighthearted jaunty acoustic marimba flute piano instrumental",
            listOf("whimsical playful piano music", "lighthearted bouncy marimba instrumental", "playful acoustic flute music")),
        Spec("happy", "радость / праздник / оживление",
            "happy cheerful joyful uplifting bright festive acoustic guitar piano instrumental",
            listOf("cheerful upbeat acoustic guitar music", "happy bright piano instrumental", "joyful festive folk music")),
        Spec("adventure", "приключение / дорога / открытие",
            "adventure journey travel quest exploration discovery acoustic strings orchestral instrumental",
            listOf("adventure orchestral instrumental music", "journey acoustic folk music", "quest exploration soundtrack")),
        Spec("heroic", "героизм / триумф / победа",
            "heroic triumph victory courage noble inspiring brass strings orchestral instrumental",
            listOf("heroic orchestral brass music", "triumphant inspiring soundtrack", "noble heroic strings instrumental")),
        Spec("epic", "эпик / масштаб / кульминация",
            "epic cinematic grand orchestral massive climactic brass drums strings score instrumental",
            listOf("epic orchestral cinematic music", "grand dramatic score instrumental", "cinematic epic strings drums")),
        Spec("solemn", "торжественность / ритуал / собор",
            "solemn grave ceremonial sacred liturgical cathedral organ choirless strings instrumental",
            listOf("cathedral organ", "church organ music", "solemn organ", "sacred strings", "ceremonial music")),
        Spec("romantic", "романтика / влюблённость / страсть",
            "romantic romance love passionate heartfelt violin piano strings instrumental",
            listOf("romantic violin piano music", "love passionate strings instrumental", "romantic emotional piano soundtrack")),
        Spec("tender", "нежность / уют / тепло",
            "tender gentle intimate warm affectionate cozy soft acoustic piano guitar instrumental",
            listOf("tender warm piano instrumental", "gentle cozy acoustic guitar music", "intimate soft strings music")),
        Spec("nostalgic", "ностальгия / воспоминания / прошлое",
            "nostalgic nostalgia memory vintage retro warm piano music box strings instrumental",
            listOf("nostalgic piano instrumental music", "vintage warm memory soundtrack", "nostalgia gentle guitar music")),
        Spec("sad", "грусть / меланхолия / одиночество",
            "sad melancholic melancholy sorrowful lonely slow cello piano strings instrumental",
            listOf("sad melancholic cello instrumental", "melancholy slow piano music", "lonely sad acoustic guitar")),
        Spec("tragic", "трагедия / потеря / скорбь",
            "tragic tragedy grieving grief lament heartbreak despair cello violin strings instrumental",
            listOf("tragic music", "lament music", "grief cello", "heartbreak piano", "elegy strings")),
        Spec("dramatic", "драма / конфликт / откровенность",
            "dramatic drama emotional poignant heavy conflict piano cello strings score instrumental",
            listOf("dramatic emotional piano music", "poignant drama strings soundtrack", "heavy dramatic cello instrumental")),
        Spec("reflective", "размышление / философия",
            "reflective contemplative introspective thoughtful pensive wistful sparse piano ambient instrumental",
            listOf("reflective contemplative piano music", "introspective ambient guitar instrumental", "pensive slow piano soundtrack")),
        Spec("calm", "спокойствие / умиротворение / быт",
            "calm peaceful serene soothing relaxed quiet tranquil sparse piano ambient instrumental",
            listOf("calm peaceful piano instrumental", "serene ambient pad music", "relaxing tranquil acoustic music")),
        Spec("fantasy", "фэнтези / волшебство / сказка",
            "fantasy magical magic fairy enchanted wonder ethereal harp flute medieval instrumental",
            listOf("fantasy music", "medieval music", "magical harp", "celtic harp", "fairy music")),
        Spec("scifi", "фантастика / космос / неизвестное",
            "scifi space cosmic futuristic cyber electronic synth ambient pad instrumental",
            listOf("scifi space ambient synth music", "cosmic futuristic electronic instrumental", "cyberpunk synth pad music")),
        Spec("cold", "холод / зима / отчуждение",
            "cold chilly frosty icy winter frozen sparse glass synth piano ambient instrumental",
            listOf("winter music", "cold ambient", "icy ambient", "snow ambient music", "frozen ambient")),
        Spec("waltz", "бал / салон / классика XIX века",
            "waltz ballroom classical salon minuet baroque chamber strings harpsichord piano instrumental",
            listOf("waltz piano", "waltz music", "baroque strings", "classical waltz", "harpsichord music"))
    )

    fun dir(context: Context): File = File(context.filesDir, "temperament-bank").apply { mkdirs() }
    private fun indexFile(context: Context): File = File(dir(context), "index.json")

    @Volatile private var cache: JSONArray? = null
    @Volatile private var cacheTime = 0L

    private fun read(context: Context): JSONArray {
        val f = indexFile(context)
        if (f.isFile && f.length() > 0 && (cache == null || cacheTime != f.lastModified())) {
            cache = runCatching { JSONArray(f.readText()) }.getOrNull() ?: JSONArray()
            cacheTime = f.lastModified()
        }
        return cache ?: JSONArray()
    }

    private fun save(context: Context, array: JSONArray) {
        val part = File(dir(context), "index.json.part")
        part.writeText(array.toString(2))
        check(part.renameTo(indexFile(context)))
        cache = array
        cacheTime = indexFile(context).lastModified()
    }

    /** Все готовые клипы базы темпераментов: (файл, описание с тегами для [MusicMatch]). */
    @Synchronized
    fun entries(context: Context): List<Pair<File, String>> {
        val arr = read(context)
        val out = ArrayList<Pair<File, String>>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("file")
            if (name.isBlank() || File(name).name != name) continue
            val f = File(dir(context), name)
            if (!f.isFile || f.length() == 0L) continue
            val desc = buildString {
                append(o.optString("mood_description")).append(' ')
                append(o.optString("title")).append(' ')
                append(o.optString("description")).append(' ')
                val tags = o.optJSONArray("tags")
                if (tags != null) for (t in 0 until tags.length()) append(tags.optString(t)).append(' ')
            }
            out += f to desc
        }
        return out
    }

    /** Автор и лицензия клипа этой базы (null: файл не отсюда). */
    @Synchronized
    fun credit(context: Context, file: File): JSONObject? {
        if (file.parentFile != dir(context)) return null
        val arr = read(context)
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.firstOrNull { it.optString("file") == file.name }
    }

    /** Подбирает до 6 подходящих клипов базы темпераментов на лету для уже подготовленной книги (fallback). */
    fun matchForMood(context: Context, query: String, limit: Int = 6): List<File> {
        if (query.isBlank()) return emptyList()
        return entries(context).mapNotNull { (file, desc) ->
            val s = MusicMatch.score(query, desc)
            if (s > 0 && MusicMatch.fits(query, desc)) file to s else null
        }.sortedByDescending { it.second }.take(limit).map { it.first }
    }

    /** Выкачивает недостающие треки по всем темпераментам из [CATALOG] через ключ Freesound телефона. */
    fun download(context: Context, perTemperament: Int = PER_TEMPERAMENT, cancelled: () -> Boolean = { false }): JSONObject {
        val apiKey = FreesoundSettings.key(context)
        require(apiKey.isNotBlank()) { "Ключ Freesound не задан на телефоне" }
        val arr = JSONArray(read(context).toString())
        val existingIds = HashSet<Long>()
        val countByMood = HashMap<String, Int>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val f = File(dir(context), o.optString("file"))
            if (f.isFile && f.length() > 0L) {
                existingIds += o.optLong("freesound_id", -1L)
                val m = o.optString("mood")
                countByMood[m] = (countByMood[m] ?: 0) + 1
            }
        }
        var downloaded = 0
        var skipped = 0
        val summary = JSONArray()
        for (spec in CATALOG) {
            if (cancelled()) break
            var have = countByMood[spec.mood] ?: 0
            val tracks = JSONArray()
            if (have >= perTemperament) {
                skipped += have
                summary.put(JSONObject().put("mood", spec.mood).put("label", spec.label).put("count", have).put("status", "cached"))
                continue
            }
            for (q in spec.queries) {
                if (have >= perTemperament || cancelled()) break
                val results = runCatching { search(apiKey, q) }.onFailure {
                    Log.w(TAG, "search '$q' failed: ${it.javaClass.simpleName}: ${it.message}")
                }.getOrDefault(emptyList())
                for (item in results) {
                    if (have >= perTemperament || cancelled()) break
                    val id = item.optLong("id", -1L)
                    if (id <= 0 || id in existingIds) continue
                    val license = item.optString("license")
                    val duration = item.optDouble("duration", 0.0)
                    if (!FreesoundMatch.allowedLicense(license) || duration < 15.0 || duration > 180.0) continue
                    val title = item.optString("name")
                    val desc = item.optString("description")
                    val tagArr = item.optJSONArray("tags")
                    val tags = if (tagArr == null) emptyList() else (0 until tagArr.length()).map { tagArr.optString(it) }
                    if (!MusicMatch.fitsTemperament(spec.mood, title, desc, tags)) continue
                    val url = item.optJSONObject("previews")?.let {
                        it.optString("preview-hq-mp3").ifBlank { it.optString("preview-lq-mp3") }
                    }.orEmpty()
                    if (url.isBlank()) continue
                    val outName = "tb-${spec.mood}-$id.m4a"
                    val target = File(dir(context), outName)
                    val raw = File(context.cacheDir, "tb-dl-$id.mp3")
                    val ok = try {
                        downloadFile(url, raw)
                        FreesoundAudio.prepare(raw, target, event = false, duration = duration, music = true, clipSeconds = 30, cancelled = cancelled)
                        target.isFile && target.length() > 0L
                    } catch (e: Exception) {
                        Log.w(TAG, "prepare $outName failed: ${e.javaClass.simpleName}: ${e.message}")
                        target.delete()
                        false
                    } finally {
                        raw.delete()
                    }
                    if (!ok) continue
                    val row = JSONObject()
                        .put("file", outName)
                        .put("freesound_id", id)
                        .put("mood", spec.mood)
                        .put("label", spec.label)
                        .put("mood_description", spec.description)
                        .put("title", title)
                        .put("description", desc.take(300))
                        .put("tags", JSONArray(tags.take(20)))
                        .put("author", item.optString("username"))
                        .put("license", license)
                        .put("url", "https://freesound.org/s/$id/")
                        .put("seconds", duration)
                        .put("bytes", target.length())
                        .put("added", System.currentTimeMillis())
                    arr.put(row)
                    save(context, arr)
                    existingIds += id
                    have++
                    downloaded++
                    tracks.put(JSONObject().put("id", id).put("file", outName).put("title", title).put("bytes", target.length()))
                    Log.i(TAG, "saved ${spec.mood}: $outName «$title» (${target.length() / 1024} KB)")
                }
                Thread.sleep(600)
            }
            summary.put(JSONObject().put("mood", spec.mood).put("label", spec.label).put("count", have).put("added", tracks))
        }
        val report = JSONObject()
            .put("dir", dir(context).absolutePath)
            .put("total_tracks", arr.length())
            .put("downloaded", downloaded)
            .put("already_cached", skipped)
            .put("temperaments", summary)
        runCatching { File(context.cacheDir, "temperament-bank-report.json").writeText(report.toString(2)) }
        Log.i(TAG, "DONE total=${arr.length()} downloaded=$downloaded cached=$skipped")
        return report
    }

    private fun search(apiKey: String, query: String): List<JSONObject> {
        val params = mapOf(
            "query" to query,
            "filter" to "duration:[15 TO 180]",
            "page_size" to "25",
            "sort" to "score",
            "fields" to "id,name,description,tags,username,license,previews,duration"
        ).entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
        val conn = (URL("https://freesound.org/apiv2/search/?$params").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 25_000
            setRequestProperty("Authorization", "Token $apiKey")
            setRequestProperty("User-Agent", "Skaz-Android")
        }
        try {
            if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP ${conn.responseCode}")
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val results = JSONObject(body).optJSONArray("results") ?: return emptyList()
            return (0 until results.length()).mapNotNull { results.optJSONObject(it) }
        } finally {
            conn.disconnect()
        }
    }

    private const val RELEASE_ZIP_URL =
        "https://github.com/davnozdu/supertonic-android/releases/download/temperament-bank-v1/temperament-bank.zip"

    fun installedCount(context: Context): Int = entries(context).size

    @Synchronized
    fun removeAll(context: Context) {
        dir(context).listFiles()?.forEach { it.delete() }
        cache = null
        cacheTime = 0L
    }

    /** Скачивает готовый архив temperament-bank-v1 (166 треков по 28 темпераментам, ~72 МБ) с GitHub и распаковывает в files/temperament-bank/. */
    fun downloadArchive(context: Context, onProgress: (Int) -> Unit = {}): Int {
        val zipFile = File(context.cacheDir, "temperament-bank-v1.zip")
        val part = File(context.cacheDir, "temperament-bank-v1.zip.part")
        try {
            var current = RELEASE_ZIP_URL
            var redirects = 0
            while (redirects++ < 8) {
                val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 60_000
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "Skaz-Android")
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val next = conn.getHeaderField("Location") ?: error("Пустой редирект ($code)")
                    conn.disconnect()
                    current = next
                    continue
                }
                if (code != 200) {
                    conn.disconnect()
                    error("Ошибка загрузки HTTP $code")
                }
                val total = conn.contentLengthLong
                var done = 0L
                var lastPct = -1
                conn.inputStream.use { input ->
                    part.outputStream().use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (total > 0) {
                                val pct = ((done * 100) / total).toInt().coerceIn(0, 100)
                                if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                            }
                        }
                    }
                }
                conn.disconnect()
                break
            }
            if (zipFile.exists()) zipFile.delete()
            check(part.renameTo(zipFile)) { "Не удалось сохранить архив базы темпераментов" }
            val outDir = dir(context)
            val baseCanonical = outDir.canonicalPath + File.separator
            java.util.zip.ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val name = File(entry.name.replace('\\', '/')).name
                    if (name != "index.json" && !(name.startsWith("tb-") && name.endsWith(".m4a"))) continue
                    val target = File(outDir, name)
                    if (!target.canonicalPath.startsWith(baseCanonical)) continue
                    val tmp = File(outDir, "$name.part")
                    tmp.outputStream().use { zis.copyTo(it) }
                    if (target.exists()) target.delete()
                    tmp.renameTo(target)
                }
            }
            cache = null
            cacheTime = 0L
            return entries(context).size
        } finally {
            part.delete()
            zipFile.delete()
        }
    }

    private fun downloadFile(url: String, dest: File) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 45_000
            setRequestProperty("User-Agent", "Skaz-Android")
        }
        try {
            if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP ${conn.responseCode}")
            conn.inputStream.use { input -> dest.outputStream().use { output -> input.copyTo(output) } }
        } finally {
            conn.disconnect()
        }
    }
}
