package com.brahmadeo.supertonic.tts.pocket

import android.content.Context
import com.brahmadeo.supertonic.tts.utils.ResumableModelFile
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

/** One pinned archive, verified before extraction. References remain separate from model weights. */
object PocketDesignedVoices {
    const val PACK = "shtorm-designed-voices-v1"
    const val PREF = "shtorm_russian_pack"
    const val PREFIX = "pack_qvd_"
    private val lock = Mutex()
    fun isDesigned(name: String) = name.startsWith(PREFIX)
    private fun index(ctx: Context) = JSONObject(ctx.assets.open("shtorm_designed_voices.json").bufferedReader().use { it.readText() })
    @Volatile private var cached: List<PocketExtraVoices.Asset>? = null
    fun assets(ctx: Context): List<PocketExtraVoices.Asset> {
        cached?.let { return it }
        val rows = index(ctx).getJSONArray("files")
        return List(rows.length()) { i -> val r = rows.getJSONObject(i)
            PocketExtraVoices.Asset(r.getString("name"), russianLabel(r), r.getLong("size"), r.getString("sha256")) }.also { cached = it }
    }
    /** «Adam · ребёнок 8–11 · тёплый баритон»: the index label is English for file names; the list shows sex separately. */
    private fun russianLabel(r: JSONObject): String {
        val f = r.optString("gender") == "f"
        val age = if (r.optString("role") == "narrator") (if (f) "рассказчица" else "рассказчик") else when (r.optString("age_group")) {
            "child" -> if (f) "девочка" else "мальчик"; "teen" -> if (f) "девушка-подросток" else "подросток"
            "young" -> if (f) "молодая" else "молодой"; "adult" -> if (f) "взрослая" else "взрослый"
            "mature" -> if (f) "зрелая" else "зрелый"; "elderly" -> if (f) "пожилая" else "пожилой"; else -> "" }
        val range = r.optString("age_range").takeIf { it.isNotBlank() }?.let { " $it" } ?: ""
        val timbre = r.getString("label").substringAfterLast(" · ").lowercase()
        return listOf(r.optString("person_name"), age + range, timbre).filter { it.isNotBlank() }.joinToString(" · ")
    }
    fun ready(ctx: Context) = assets(ctx).all { PocketExtraVoices.ready(ctx, it.name) }
    private fun sha(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val buf = ByteArray(65536); while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    suspend fun ensure(ctx: Context, progress: (String, Float) -> Unit = { _, _ -> }) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (ready(ctx)) return@withLock
            val spec = index(ctx).getJSONObject("archive")
            val archive = File(PocketDownload.root(ctx), "russian-voices-206.zip")
            archive.parentFile!!.mkdirs()
            ResumableModelFile.fetch(spec.getString("url"), archive, spec.getLong("size"), spec.getString("sha256")) { n, total ->
                progress("Русские голоса: скачивание архива", .85f * n / total) }
            check(sha(archive) == spec.getString("sha256")) { "Архив голосов повреждён" }
            val expected = assets(ctx)
            ZipFile(archive).use { zip ->
                expected.forEachIndexed { i, v ->
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    // Enumerate trusted names only; archive paths are never used as extraction destinations.
                    require(Regex("[A-Za-z0-9_-]+" ).matches(v.name))
                    val entry = requireNotNull(zip.getEntry(v.name + ".mp3")) { "В архиве нет голоса ${v.label}" }
                    require(entry.size == v.size)
                    val target = PocketExtraVoices.file(ctx, v.name); target.parentFile!!.mkdirs()
                    val part = File(target.path + ".part")
                    try {
                        zip.getInputStream(entry).use { input -> part.outputStream().use { output ->
                            val buf = ByteArray(65536); var count = 0L
                            while (true) { val n = input.read(buf); if (n < 0) break; count += n
                                require(count <= v.size); output.write(buf, 0, n) } } }
                        check(part.length() == v.size && sha(part) == v.sha) { "Повреждён голос ${v.label}" }
                        check(part.renameTo(target)); File(target.path + ".sha256").writeText(v.sha); PocketExtraVoices.invalidate(v.name)
                    } finally { part.delete() }
                    progress("Русские голоса: установка ${i + 1}/${expected.size}", .85f + .15f * (i + 1) / expected.size)
                }
            }
            check(ready(ctx)); archive.delete(); progress("206 русских голосов установлены", 1f)
        }
    }
}
