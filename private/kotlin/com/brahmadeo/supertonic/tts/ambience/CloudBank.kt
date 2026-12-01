package com.brahmadeo.supertonic.tts.ambience

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Всё, что нашлось в облаке, остаётся на телефоне: сжатый клип плюс описание, вид, лицензия и автор.
 *
 * Порядок поиска звука: своя база реальных записей → наша база готовых клипов → ЭТА база найденного раньше →
 * облако → генерация. Второй раз то же действие или настроение из сети не скачивается: запись уже лежит здесь
 * с пометками, по которым её можно найти по смыслу, а не по точному тексту запроса.
 *
 * Папка `files/cloud-bank`: клипы `cb-<sha>.m4a` (AAC, уже сжатые) и `index.json`. Общий лимит SoundCache, по умолчанию 10 ГБ; старые неиспользуемые клипы вытесняются. */
internal object CloudBank {
    private var cache: JSONArray? = null
    private var cacheTime = 0L

    private fun dir(context: Context) = File(context.filesDir, "cloud-bank").apply { mkdirs() }
    private fun index(context: Context) = File(dir(context), "index.json")

    private fun read(context: Context): JSONArray {
        val f = index(context)
        if (f.isFile && f.length() > 0 && (cache == null || cacheTime != f.lastModified())) {
            cache = runCatching { JSONArray(f.readText()) }.getOrNull() ?: JSONArray()
            cacheTime = f.lastModified()
        }
        return cache ?: JSONArray()
    }

    private fun save(context: Context, array: JSONArray) {
        val part = File(dir(context), "index.json.part")
        part.writeText(array.toString())
        check(part.renameTo(index(context)))
        cache = array
        cacheTime = index(context).lastModified()
    }

    fun count(context: Context) = read(context).length()

    /** Author, licence and link of a recording found earlier (by its content SHA-256), for the book's credits. */
    @Synchronized
    fun credit(context: Context, sha: String): JSONObject? {
        val array = read(context)
        for (i in 0 until array.length()) {
            val r = array.getJSONObject(i)
            if (r.optString("sha256").equals(sha, true)) return JSONObject().put("origin", "freesound")
                .put("title", r.optString("title")).put("author", r.optString("author"))
                .put("license", r.optString("license")).put("url", r.optString("url"))
        }
        return null
    }
    fun bytes(context: Context) = dir(context).listFiles()?.filter { it.extension == "m4a" }?.sumOf { it.length() } ?: 0L

    private fun tags(row: JSONObject): List<String> = row.optJSONArray("tags")?.let { a ->
        (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotBlank) }
    }.orEmpty()

    private fun file(context: Context, name: String): File? {
        if (File(name).name != name || !name.endsWith(".m4a")) return null
        return AudioCacheStore.resolve(context, File(dir(context), name)).takeIf { it.isFile && it.length() > 0 }
    }

    /** Кладём найденное в облаке в локальную базу. Возвращает файл в базе (или null, если записать не удалось). */
    @Synchronized
    fun record(context: Context, source: File, channel: String, kind: String, request: String,
               title: String, description: String, tags: List<String>, license: String,
               author: String, url: String, seconds: Double): File? {
        if (!source.isFile || source.length() == 0L) return null
        return try {
            val sha = MessageDigest.getInstance("SHA-256").digest(source.readBytes())
                .joinToString("") { "%02x".format(it) }
            val logical = File(dir(context), "cb-${sha.take(16)}.m4a")
            val target = AudioCacheStore.store(context, logical, source)
            val array = read(context)
            val known = (0 until array.length()).any { array.getJSONObject(it).optString("sha256") == sha }
            if (!known) {
                array.put(JSONObject()
                    .put("file", logical.name).put("sha256", sha).put("bytes", target.length())
                    .put("channel", channel).put("kind", kind).put("request", request)
                    .put("title", title).put("description", description)
                    .put("tags", JSONArray(tags)).put("license", license).put("author", author).put("url", url)
                    .put("seconds", seconds).put("added", System.currentTimeMillis()))
                save(context, array)
            }
            SoundCache.touch(context, target)
            target
        } catch (e: Exception) {
            Log.w("CloudBank", "record: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun text(row: JSONObject) = buildString {
        append(row.optString("title")).append(' ').append(row.optString("description")).append(' ')
        append(tags(row).joinToString(" "))
    }

    /** Музыка, найденная раньше в облаке: файл и то описание, по которому она искалась (для повторного отбора). */
    @Synchronized
    fun music(context: Context): List<Pair<File, String>> {
        val array = read(context)
        if (array.length() == 0) return emptyList()
        return (0 until array.length()).map { array.getJSONObject(it) }
            .filter { it.optString("channel") == "music" }
            .mapNotNull { row ->
                val f = file(context, row.optString("file")) ?: return@mapNotNull null
                f to text(row)
            }
    }

    /** Поиск по найденному раньше: то же действие или место — по смыслу описания, музыка — по настроению. */
    @Synchronized
    fun find(context: Context, channel: String, kind: String, request: String): File? {
        AudioCacheStore.consolidate(context)
        val array = read(context)
        if (array.length() == 0 || request.isBlank()) return null
        val rows = (0 until array.length()).map { array.getJSONObject(it) }
            .filter { it.optString("channel") == channel }
        if (rows.isEmpty()) return null
        if (channel == "music") {
            val best = rows.mapNotNull { row ->
                val s = MusicMatch.score(request, text(row))
                if (s > 0 && MusicMatch.fits(request, text(row))) row.optString("file") to s else null
            }.maxByOrNull { it.second }
            return best?.let { file(context, it.first) }?.also { SoundCache.touch(context, it) }
        }
        if (channel == "scene") {
            val scenes = rows.mapNotNull { row ->
                val f = file(context, row.optString("file")) ?: return@mapNotNull null
                OpenBankMatch.Scene(f.absolutePath,
                    OpenBankMatch.concepts(text(row)), BankText.tokens(tags(row).joinToString(" ")),
                    row.optString("title"),
                    row.optDouble("seconds", 30.0))
            }
            val id = OpenBankMatch.scenesOnline(request, scenes).firstOrNull() ?: return null
            return File(id).takeIf { it.isFile }?.also { SoundCache.touch(context, it) }
        }
        // A shared word ("soft", "hand", "room") never establishes the event. Recheck the actual recording,
        // even when its old index row has the requested kind: old versions accepted unrelated clips.
        val words = BankText.tokens(request)
        val best = rows.filter { row ->
            file(context, row.optString("file")) != null &&
                FreesoundMatch.event(kind, row.optString("title"), tags(row), request)
        }.maxByOrNull { row -> BankText.tokens(text(row)).count { it in words } }
        return best?.let { file(context, it.optString("file")) }?.also { SoundCache.touch(context, it) }
    }
}
