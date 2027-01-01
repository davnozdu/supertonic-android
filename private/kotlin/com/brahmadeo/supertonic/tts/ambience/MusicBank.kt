package com.brahmadeo.supertonic.tts.ambience

import android.content.Context
import com.brahmadeo.supertonic.tts.music.GeneratedMusic
import com.brahmadeo.supertonic.tts.music.MusicCatalog
import org.json.JSONObject
import java.io.File

/** Search already prepared/generated music and explicitly described catalog tracks before online lookup. */
internal object MusicBank {
    private val conversions = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private data class Candidate(val file: File, val prompt: String, val ready: Boolean)
    fun find(context: Context, prompt: String, salt: Int, online: Boolean, cancelled: () -> Boolean, inFlight: Set<String> = emptySet(),
             /** Только настоящие записи: без музыки генератора. */ recorded: Boolean = false): File? {
        val candidates = mutableListOf<Candidate>()
        if (!recorded) GeneratedMusic.list(context).forEach { candidates += Candidate(it.file, MusicEnhance.prompt(it.prompt), true) }
        // Existing book music has an exact reconstruction of the intensity-specific prompt.
        File(context.filesDir, "books").takeIf { !recorded }?.listFiles()?.filter { it.isDirectory && it.name.matches(Regex("[a-f0-9]{64}")) }?.forEach bookLoop@ { book ->
            if (cancelled()) throw InterruptedException("cancelled")
            val dir = File(book, "ambience")
            val manifest = runCatching { JSONObject(File(dir, "sounds.json").readText()) }.getOrNull() ?: return@bookLoop
            if (manifest.optInt("_music") != 2) return@bookLoop
            dir.listFiles()?.filter { it.name.matches(Regex("m[0-9]{1,3}_[0-9]{1,2}\\.m4a")) && it.length() > 0 }?.forEach fileLoop@ { file ->
                if (file.absolutePath in inFlight) return@fileLoop
                val recipe = manifest.optString(file.name.substringBefore('_'))
                if (recipe.isBlank()) return@fileLoop
                val variant = file.nameWithoutExtension.substringAfterLast('_').toIntOrNull() ?: return@fileLoop
                val raw = if (recipe.endsWith(" | tension-v1")) AmbienceBook.intensity(recipe.removeSuffix(" | tension-v1"), variant) else recipe
                candidates += Candidate(file, MusicEnhance.prompt(raw), true)
            }
        }
        // Titles such as "Stillness of Ink" do not establish mood or instrumentation. Untagged tracks are skipped.
        MusicCatalog.tracks(context).filter { !recorded && it.prompt.isNotBlank() }.forEach { track ->
            MusicCatalog.ready(context, track)?.let { candidates += Candidate(it, track.prompt, false) }
        }
        // Постоянная локальная база темпераментов сцен (ужас, погоня, нагнетание, комедия, романтика…).
        TemperamentBank.entries(context).forEach { (file, description) -> candidates += Candidate(file, description, true) }
        // Найденное раньше в облаке — такие же готовые кандидаты: описания у них свои, поэтому отбор по смыслу.
        CloudBank.music(context).forEach { (file, description) -> candidates += Candidate(file, description, true) }
        // Смысловое сравнение: тот же инструмент, настроение, темп — уже подходящая музыка. Точное совпадение
        // описания требуется только как лучший вариант, а не как условие вообще что-либо найти.
        val ranked = candidates.mapNotNull { c ->
            val s = MusicMatch.score(prompt, c.prompt)
            if (s > 0 && MusicMatch.fits(prompt, c.prompt)) c to s else null
        }.sortedWith(compareByDescending<Pair<Candidate, Int>> { it.second }.thenBy { it.first.prompt })
        val matching = ranked.take(6).map { it.first }
        if (matching.isNotEmpty()) {
            val choice = matching[Math.floorMod(salt, matching.size)]
            if (choice.ready) { SoundCache.touch(context, choice.file); return choice.file }
            // Catalog MP3 is converted once; source remains the verified installed catalog track.
            val target = File(context.filesDir, "music-bank/${choice.file.nameWithoutExtension}.m4a")
            val converted = synchronized(conversions.getOrPut(target.absolutePath) { Any() }) {
                if (target.isFile && target.length() > 0) return@synchronized target
                target.parentFile?.mkdirs()
                try {
                    FreesoundAudio.prepare(choice.file, target, false, 30.0, music = true, clipSeconds = 30, cancelled = cancelled)
                    target
                } catch (e: InterruptedException) { throw e }
                catch (_: Exception) { target.delete(); File(target.path + ".part").delete(); null }
            }
            if (converted != null) return converted
        }
        return FreesoundBank.find(context, "", prompt, event = false, allowNetwork = online, cancelled = cancelled, music = true)
    }
}
