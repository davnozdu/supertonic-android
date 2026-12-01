package com.brahmadeo.supertonic.tts.books

import android.content.Context
import com.brahmadeo.supertonic.tts.llm.VoiceRole
import com.brahmadeo.supertonic.tts.pocket.PocketDesignedVoices
import com.brahmadeo.supertonic.tts.pocket.PocketExtraVoices
import com.brahmadeo.supertonic.tts.utils.AssetManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

/** Silent fixture-only round-trip. No real book, global voice, playback or volume is modified. */
object BookVoiceBundleProbe {
    suspend fun run(ctx: Context): JSONObject {
        PocketDesignedVoices.ensure(ctx)
        require(BookVoiceCatalog.ready(ctx, AssetManager.POCKET_MODEL))
        val sha = "7288c8f559331543ae208f555b027f4409d07591cc602a80209f3cc5568fa822"
        val folder = File(ctx.cacheDir, "voice-bundle-probe").apply { mkdirs() }
        val chars = JSONArray(listOf("child" to "m", "elderly" to "f").mapIndexed { i, (age, sex) ->
            JSONObject().put("id", "voice_probe_$i").put("name", "Тест $i").put("gender", sex).put("age_group", age)
                .put("speaker", 5).put("mentions", 40).put("forms", JSONArray())
        })
        val json = JSONObject().put("format", "mytts-book").put("version", 2)
            .put("book", JSONObject().put("title", "Тест переносимых голосов").put("content_sha256", sha))
            .put("voice_pack", PocketDesignedVoices.PACK)
            .put("sections", JSONArray().put(JSONObject().put("id", "s1").put("title", "Тест").put("cast", 0)))
            .put("casts", JSONArray().put(JSONObject().put("sections", JSONArray(listOf("s1"))).put("characters", chars).put("other", JSONArray())))
            .put("fingerprint", JSONObject().put("algorithm", BookFingerprint.ALGORITHM).put("min_letters", BookFingerprint.MIN_LETTERS))
            .put("fingerprints", JSONObject().put("s1", JSONArray(listOf(BookFingerprint.hex(BookFingerprint.hash("myttsportablevoicefixtureonly"))))))
        var book: Long? = null
        val prefs = ctx.getSharedPreferences("book_voices", 0)
        fun resetFixturePrefs() { val edit = prefs.edit(); prefs.all.keys.filter { it.startsWith("s$sha/") }.forEach { edit.remove(it) }; edit.commit(); BookVoices.clear() }
        try {
            resetFixturePrefs()
            book = BookLibrary.import(ctx, json.toString())
            BookVoices.setModels(ctx, book, listOf(AssetManager.POCKET_MODEL)); BookVoices.setPackEnabled(ctx, book, true)
            val narrators = PocketExtraVoices.assets(ctx).filter { VoiceAge.age(it.name) == "narrator" }
            val manual = BookVoiceRef(AssetManager.POCKET_MODEL, narrators.last().name).key
            BookVoices.chooseRole(ctx, book, VoiceRole.AUTHOR, manual)
            check(BookVoices.author(ctx, book) == manual)
            val archive = File(folder, "fixture.mytts-book"); check(BookArchive.export(ctx, book, archive))
            val bundle = ZipFile(archive).use { zip ->
                val o = JSONObject(zip.getInputStream(zip.getEntry("book.json")).bufferedReader().use { it.readText() }).getJSONObject("voice_bundle")
                check(o.getJSONArray("voices").length() >= 3)
                BookVoiceBundle.install(ctx, sha, o, zip); o
            }
            // Fresh listener: retain global voices but discard only this fixture's preferences.
            // The restored binding must resolve local book references even though a global copy also exists.
            resetFixturePrefs(); BookVoiceBundle.restore(ctx, book, bundle)
            val pkg = requireNotNull(BookLibrary.get(ctx, book)); val assignment = BookVoices.assignment(ctx, book, pkg, 0)
            val author = BookVoices.author(ctx, book)
            check(manual !in BookVoices.available(ctx, book)) // a book copy and its global source are one identity
            val local = assignment.characters.values + author
            check(local.size == 3 && local.all { BookVoiceRef.parse(it)!!.voice.startsWith("bookv_") })
            check(local.all { v -> BookVoiceCatalog.file(ctx, v)?.let { it.path.contains("/books/$sha/voices/") && BookVoiceCatalog.modelForFile(ctx, it.path) == AssetManager.POCKET_MODEL } == true })
            check(VoiceAge.age(assignment.characters.getValue("voice_probe_0")) == "child")
            check(VoiceAge.age(assignment.characters.getValue("voice_probe_1")) == "elderly")
            val replacement = BookVoiceRef(AssetManager.POCKET_MODEL, narrators.first().name).key
            BookVoices.chooseRole(ctx, book, VoiceRole.AUTHOR, replacement)
            BookVoiceBundle.restore(ctx, book, bundle)
            check(BookVoices.author(ctx, book) == replacement)
            return JSONObject().put("pass", true).put("embedded_voices", bundle.getJSONArray("voices").length())
                .put("book_scoped_files", local.size).put("manual_author_priority", true).put("archive_bytes", archive.length())
                .also { File(folder, "report.json").writeText(it.toString(2)) }
        } finally {
            book?.let { BookLibrary.remove(ctx, it) }; resetFixturePrefs(); BookVoiceBundle.forget(sha)
        }
    }
}
