package com.brahmadeo.supertonic.tts.pocket

import android.content.Context
import com.brahmadeo.supertonic.tts.books.BookVoiceRef
import com.brahmadeo.supertonic.tts.books.BookVoices
import com.brahmadeo.supertonic.tts.utils.AssetManager
import com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * References that stay on the device: an imported pack is registered in `extra-voices-v1/index-local.json`
 * next to the MP3 files, so a pack of real (non-publishable) voices needs no public release.
 * The archive format is the one of our GitHub packs: `index.json` + `characters/<sex>/<age>/<name>.mp3`.
 */
object PocketLocalVoices {
    private const val INDEX = "index-local.json"
    private val NAME = Regex("[A-Za-z0-9_-]{1,120}")
    private val AGES = setOf("child", "teen", "young", "adult", "mature", "elderly")
    data class Meta(val name: String, val label: String, val size: Long, val sha: String,
                    val gender: String?, val age: String?, val ageRange: String?, val person: String?)

    private fun dir(ctx: Context) = File(PocketDownload.root(ctx), "extra-voices-v1")
    private fun indexFile(ctx: Context) = File(dir(ctx), INDEX)
    @Volatile private var cached: List<Meta>? = null

    fun all(ctx: Context): List<Meta> = cached ?: runCatching {
        val f = indexFile(ctx)
        if (!f.isFile) emptyList() else {
            val arr = JSONObject(f.readText()).optJSONArray("files") ?: JSONArray()
            List(arr.length()) { i ->
                val r = arr.getJSONObject(i)
                Meta(r.getString("name"), r.optString("label"), r.getLong("size"), r.getString("sha256"),
                    r.optString("gender").takeIf { it == "m" || it == "f" },
                    r.optString("age_group").takeIf { it in AGES },
                    r.optString("age_range").takeIf { it.isNotBlank() },
                    r.optString("person_name").takeIf { it.isNotBlank() })
            }
        }
    }.getOrDefault(emptyList()).also { cached = it }

    fun invalidate() { cached = null }
    fun meta(ctx: Context, name: String) = all(ctx).firstOrNull { it.name == name }

    /** Russian label for the selector: «Иван Литвинов · взрослый · 31–50». */
    fun label(m: Meta): String {
        val f = m.gender == "f"
        val age = when (m.age) {
            "child" -> if (f) "девочка" else "мальчик"; "teen" -> if (f) "девушка-подросток" else "подросток"
            "young" -> if (f) "молодая" else "молодой"; "adult" -> if (f) "взрослая" else "взрослый"
            "mature" -> if (f) "зрелая" else "зрелый"; "elderly" -> if (f) "пожилая" else "пожилой"
            else -> ""
        }.let { if (it.isBlank()) "" else it + (m.ageRange?.let { r -> " $r" } ?: "") }
        return listOfNotNull(m.person ?: m.name, age.takeIf { it.isNotBlank() }).joinToString(" · ")
    }

    private fun sha(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val buf = ByteArray(65536); while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    class Imported(val installed: Int, val kept: Int, val rejected: Int)

    /**
     * Import a pack archive. Only names listed in its own `index.json` are installed, every file is verified by
     * size and sha256, and the index is merged: voices already on the device stay unless the pack brings a new
     * file with the same name. Genders are seeded into the same setting the picker edits, so casting sees them.
     */
    suspend fun importPack(ctx: Context, open: () -> InputStream, progress: (String, Float) -> Unit = { _, _ -> }): Imported =
        withContext(Dispatchers.IO) {
            val tmp = File(ctx.cacheDir, "voice-pack-import")
            tmp.deleteRecursively(); require(tmp.mkdirs())
            var indexText: String? = null
            val staged = HashMap<String, File>()
            try {
                open().use { raw ->
                    ZipInputStream(raw.buffered()).use { zip ->
                        var seen = 0
                        while (true) {
                            val e = zip.nextEntry ?: break
                            if (e.isDirectory) continue
                            val base = e.name.substringAfterLast('/')
                            if (base == "index.json") {
                                val bytes = zip.readBytes()
                                require(bytes.size <= 8 * 1024 * 1024) { "Слишком большой index.json" }
                                indexText = String(bytes, Charsets.UTF_8)
                                continue
                            }
                            if (!base.endsWith(".mp3")) continue
                            // a pack also carries 10-second variants and the untouched sources: only the main cut is installed
                            if (e.name.contains("app-10s/") || e.name.contains("sources/")) continue
                            val name = base.removeSuffix(".mp3")
                            if (!NAME.matches(name)) continue
                            val out = File(tmp, name)
                            out.outputStream().use { o -> zip.copyTo(o) }
                            staged[name] = out
                            seen++
                            progress("Чтение архива: $seen", .4f * seen / (seen + 24f))
                        }
                    }
                }
                val index = JSONObject(requireNotNull(indexText) { "В архиве нет index.json — это не пак голосов MyTTS" })
                val rows = index.optJSONArray("files") ?: JSONArray()
                val merged = LinkedHashMap<String, JSONObject>()
                all(ctx).forEach { m ->
                    merged[m.name] = JSONObject().put("name", m.name).put("label", m.label).put("size", m.size)
                        .put("sha256", m.sha).put("gender", m.gender ?: "").put("age_group", m.age ?: "")
                        .put("age_range", m.ageRange ?: "").put("person_name", m.person ?: "")
                }
                val keep = merged.keys.toMutableSet()
                var installedCount = 0; var kept = 0; var rejected = 0
                val genders = ctx.getSharedPreferences("voice_genders", 0).edit()
                for (i in 0 until rows.length()) {
                    val r = rows.getJSONObject(i)
                    val name = r.optString("name").removeSuffix(".mp3")
                    if (!NAME.matches(name)) { rejected++; continue }
                    val file = staged[name]
                    val size = r.optLong("size", -1); val sha = r.optString("sha256")
                    if (sha.length != 64) { rejected++; continue }
                    if (file == null || (size > 0 && file.length() != size) || sha(file) != sha) {
                        rejected++; continue            // missing or damaged: never register a bad reference
                    }
                    val target = File(dir(ctx), "$name.mp3")
                    target.parentFile?.mkdirs()
                    val part = File(target.path + ".part")
                    part.delete()
                    file.copyTo(part, overwrite = true)      // cacheDir and filesDir may sit on different file systems
                    check(size <= 0 || part.length() == size)
                    check(part.renameTo(target) || part.copyTo(target, true).let { part.delete(); true })
                    File(target.path + ".sha256").writeText(sha)
                    merged[name] = JSONObject().put("name", name).put("label", r.optString("label"))
                        .put("size", target.length()).put("sha256", sha)
                        .put("gender", r.optString("gender")).put("age_group", r.optString("age_group"))
                        .put("age_range", r.optString("age_range")).put("person_name", r.optString("person_name"))
                    keep += name
                    val g = r.optString("gender")
                    val key = BookVoiceRef(AssetManager.POCKET_MODEL, name).key
                    if ((g == "m" || g == "f") && !ctx.getSharedPreferences("voice_genders", 0).contains(key)) genders.putString(key, g)
                    installedCount++
                    progress("Установка голосов: $installedCount/${rows.length()}", .5f + .5f * (i + 1) / rows.length())
                }
                genders.apply()
                val out = JSONObject().put("version", 1).put("files", JSONArray().also { arr -> merged.values.forEach { arr.put(it) } })
                val part = File(indexFile(ctx).path + ".part")
                part.writeText(out.toString())
                check(part.renameTo(indexFile(ctx)))
                kept = keep.size - installedCount
                invalidate(); PocketExtraVoices.invalidateCatalog(); SpeechPreparationCache.clear(); BookVoices.clear()
                Imported(installedCount, kept, rejected)
            } finally {
                tmp.deleteRecursively()
            }
        }

    /** Remove imported voices (the pack file itself is not touched). */
    fun forget(ctx: Context) {
        all(ctx).forEach { PocketExtraVoices.delete(ctx, it.name) }
        indexFile(ctx).delete(); invalidate(); PocketExtraVoices.invalidateCatalog()
    }
}
