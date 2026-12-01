package com.brahmadeo.supertonic.tts.ambience

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Where every clip of a book came from: author, licence and link of a real recording (open banks, Freesound found
 * earlier), or «generated». Kept next to the clips (ambience/credits.json) and carried inside the `.mytts-book`, so a
 * shared book keeps the attribution its recordings require (CC BY and similar). Lookup by the content SHA-256 of the
 * source file: the open banks' manifests and the cloud index both record it.
 */
object SoundCredits {
    const val FILE = "credits.json"
    const val MAX_BYTES = 2L * 1024 * 1024
    private val lock = Any()
    @Volatile private var open: Map<String, JSONObject>? = null
    @Volatile private var openStamp = 0L

    private fun sha(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val b = ByteArray(65536); while (true) { val n = input.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    /** sha → credit of the downloaded open banks (events and scenes manifests). */
    private fun openCredits(ctx: Context): Map<String, JSONObject> {
        val manifests = listOf("events", "scenes").map { File(ctx.filesDir, "open-sound-bank/$it/manifest.json") }
        val stamp = manifests.sumOf { it.lastModified() + it.length() }
        open?.takeIf { openStamp == stamp }?.let { return it }
        val out = HashMap<String, JSONObject>()
        for (m in manifests) runCatching {
            if (!m.isFile) return@runCatching
            val sounds = JSONObject(m.readText()).getJSONArray("sounds")
            for (i in 0 until sounds.length()) {
                val s = sounds.getJSONObject(i)
                out[s.getString("sha256").lowercase()] = JSONObject().put("origin", "open-bank")
                    .put("title", s.optString("title")).put("author", s.optString("author"))
                    .put("license", s.optString("license")).put("url", s.optString("source_url"))
            }
        }
        open = out; openStamp = stamp
        return out
    }

    /** The credit of a ready recording [source], or null when it is not a known real recording. */
    fun of(ctx: Context, source: File): JSONObject? = runCatching {
        val hash = sha(source)
        openCredits(ctx)[hash]?.let { return@runCatching it }
        CloudBank.credit(ctx, hash)
    }.getOrNull()

    /** Records that [clip] of a book (in [dir]) came from [source] (null: made by the generator). */
    fun note(ctx: Context, dir: File, clip: String, source: File?) {
        val credit = if (source == null) generated() else of(ctx, source) ?: if (SoundBank.isBankFile(ctx, source)) generated() else return
        synchronized(lock) {
            val file = File(dir, FILE)
            val all = runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())
            all.put(clip, credit)
            val part = File(dir, "$FILE.part")
            runCatching { part.writeText(all.toString()); check(part.renameTo(file)) }.onFailure { part.delete() }
        }
    }

    /** Clips made by Stable Audio (the app's generator or the MyTTS sound bank made with it). */
    private fun generated() = JSONObject().put("origin", "generated")
        .put("title", "Stable Audio 3 (Stability AI)").put("license", "Stability AI Community License").put("author", "Powered by Stability AI")

    /** Human-readable list for the book card / the file: one line per distinct recording. */
    fun summary(dir: File): List<String> = runCatching {
        val all = JSONObject(File(dir, FILE).readText())
        all.keys().asSequence().mapNotNull { all.optJSONObject(it) }.filter { it.optString("origin") != "generated" }
            .map { "«${it.optString("title")}» — ${it.optString("author")}, ${it.optString("license")} ${it.optString("url")}".trim() }
            .distinct().sorted().toList()
    }.getOrDefault(emptyList())

    /** Keeps only the credits of clips still present (after a re-preparation dropped some). */
    fun prune(dir: File) = synchronized(lock) {
        val file = File(dir, FILE)
        val all = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return@synchronized
        val gone = all.keys().asSequence().filter { !File(dir, it).isFile }.toList()
        if (gone.isEmpty()) return@synchronized
        gone.forEach { all.remove(it) }
        runCatching { file.writeText(all.toString()) }
    }
}
