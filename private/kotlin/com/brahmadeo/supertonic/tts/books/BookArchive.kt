package com.brahmadeo.supertonic.tts.books

import android.content.Context
import java.io.File
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** The `.mytts-book` file: an ordinary ZIP (any archiver opens it) with
 *  - book.json — the prepared book ([BookPackage]: characters, fingerprints, replies, locations, «Умная книга»);
 *  - source/<name>.epub|.fb2 — the original book file (optional);
 *  - ambience/l<N>_<k>.m4a, k_<kind>[_n].m4a, m<N>_<k>.m4a, e<N>.m4a — location, event, mood-music and chapter sounds;
 *  - ambience/credits.json — author, licence and link of every real recording used (attribution travels with the book);
 *  - voices/… — the voice references of the book's speakers ([BookVoiceBundle]).
 * Deflate at the lowest level: book.json shrinks several times, the sounds and the book file are compressed already.
 * A plain JSON `.mytts-book` (older versions) is still imported. */
object BookArchive {
    const val MAX_BYTES = 512L * 1024 * 1024
    private const val MAX_SOURCE = 64L * 1024 * 1024
    private const val MAX_SOUNDS = 1500

    fun isZip(file: File) = file.inputStream().use { val b = ByteArray(2); it.read(b) == 2 && b[0] == 'P'.code.toByte() && b[1] == 'K'.code.toByte() }

    /** Imports [file] (a copy owned by the caller) and returns the book id. */
    fun import(context: Context, file: File): Long {
        require(file.length() in 1..MAX_BYTES) { "Файл книги больше ${MAX_BYTES / 1024 / 1024} МБ" }
        if (!isZip(file)) {
            require(file.length() <= BookPackage.MAX_BYTES) { "Файл подготовленной книги слишком велик" }
            return BookLibrary.import(context, file.readText())
        }
        ZipFile(file).use { zip ->
            val entry = requireNotNull(zip.getEntry("book.json")) { "Это не файл подготовленной книги MyTTS" }
            require(entry.size == -1L || entry.size in 1..BookPackage.MAX_BYTES) { "Файл подготовленной книги слишком велик" }
            val json = zip.getInputStream(entry).use { readLimitedBytes(it, BookPackage.MAX_BYTES.toLong()) }.toString(Charsets.UTF_8)
            val voiceBundle = org.json.JSONObject(json).optJSONObject("voice_bundle")
            voiceBundle?.let { BookVoiceBundle.install(context, BookPackage.parse(json).contentSha256, it, zip) }
            val id = BookLibrary.import(context, json)
            voiceBundle?.let { BookVoiceBundle.restore(context, id, it) }
            val sha = requireNotNull(BookLibrary.contentSha(context, id))
            val entries = zip.entries().toList().filter { !it.isDirectory }
            // The book is imported either way; a book file or a sound that cannot be kept is only logged.
            entries.firstOrNull { it.name.startsWith("source/") }?.let { e ->
                val name = e.name.removePrefix("source/")
                if (BookFiles.validSourceName(name)) runCatching { zip.getInputStream(e).use { BookFiles.saveSource(context, sha, name, it, MAX_SOURCE) } }
                    .onFailure { android.util.Log.w("BookArchive", "Book file not kept: ${it.javaClass.simpleName}") }
            }
            val sounds = entries.filter { it.name.startsWith("ambience/") && BookFiles.SOUND.matches(it.name.removePrefix("ambience/")) }.take(MAX_SOUNDS)
            for (e in sounds) runCatching { zip.getInputStream(e).use { BookFiles.saveSound(context, sha, e.name.removePrefix("ambience/"), it) } }
                .onFailure { android.util.Log.w("BookArchive", "Sound not kept: ${it.javaClass.simpleName}") }
            zip.getEntry("ambience/" + com.brahmadeo.supertonic.tts.ambience.SoundCredits.FILE)?.let { e ->
                runCatching {
                    require(e.size == -1L || e.size in 1..com.brahmadeo.supertonic.tts.ambience.SoundCredits.MAX_BYTES)
                    val text = zip.getInputStream(e).use { readLimitedBytes(it, com.brahmadeo.supertonic.tts.ambience.SoundCredits.MAX_BYTES.toLong()) }.toString(Charsets.UTF_8)
                    org.json.JSONObject(text)   // well-formed or not kept
                    val dir = BookFiles.ambience(context, sha).apply { mkdirs() }
                    File(dir, com.brahmadeo.supertonic.tts.ambience.SoundCredits.FILE).writeText(text)
                }.onFailure { android.util.Log.w("BookArchive", "Credits not kept: ${it.javaClass.simpleName}") }
            }
            BookLibrary.get(context, id)?.let { com.brahmadeo.supertonic.tts.ambience.AmbienceBook.adopt(context, sha, it.scenes) }
            return id
        }
    }

    private fun readLimitedBytes(input: java.io.InputStream, maxBytes: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16_384)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            require(total <= maxBytes) { "Файл подготовленной книги слишком велик" }
            out.write(buf, 0, n)
        }
        require(total > 0L) { "Пустой файл в архиве книги" }
        return out.toByteArray()
    }

    /** The container of book [id] for «Поделиться», written to [target]. */
    fun export(context: Context, id: Long, target: File): Boolean {
        val json = BookLibrary.export(context, id) ?: return false
        val sha = BookLibrary.contentSha(context, id) ?: return false
        val voices = BookVoiceBundle.snapshot(context, id)
        val portableJson = org.json.JSONObject(json).put("voice_bundle", voices.json).toString()
        // The receiver accepts at most [MAX_BYTES] and [MAX_SOUNDS]: a bigger file would arrive incomplete. Say it now.
        val sounds = BookFiles.sounds(context, sha)
        require(sounds.size <= MAX_SOUNDS) { "В книге ${sounds.size} звуков — больше, чем принимает файл книги ($MAX_SOUNDS)" }
        val estimate = json.length + voices.files.values.sumOf { it.length() } + sounds.sumOf { it.length() } +
            (BookFiles.source(context, sha)?.length() ?: 0L)
        require(estimate <= MAX_BYTES) { "Файл книги вышел бы больше ${MAX_BYTES / 1024 / 1024} МБ" }
        val tmp = File(target.path + ".tmp")
        try {
            ZipOutputStream(tmp.outputStream().buffered()).use { zip ->
                zip.setLevel(Deflater.BEST_SPEED)
                zip.putNextEntry(ZipEntry("book.json")); zip.write(portableJson.toByteArray()); zip.closeEntry()
                for ((path, file) in voices.files) {
                    zip.putNextEntry(ZipEntry(path)); file.inputStream().use { it.copyTo(zip) }; zip.closeEntry()
                }
                BookFiles.source(context, sha)?.let { src ->
                    zip.putNextEntry(ZipEntry("source/${BookFiles.sourceName(context, sha)}")); src.inputStream().use { it.copyTo(zip) }; zip.closeEntry()
                }
                for (s in sounds) {
                    zip.putNextEntry(ZipEntry("ambience/${s.name}")); s.inputStream().use { it.copyTo(zip) }; zip.closeEntry()
                }
                val credits = File(BookFiles.ambience(context, sha), com.brahmadeo.supertonic.tts.ambience.SoundCredits.FILE)
                if (credits.isFile) {
                    com.brahmadeo.supertonic.tts.ambience.SoundCredits.prune(BookFiles.ambience(context, sha))
                    zip.putNextEntry(ZipEntry("ambience/${credits.name}")); credits.inputStream().use { it.copyTo(zip) }; zip.closeEntry()
                }
            }
            check(tmp.renameTo(target)) { "Не удалось сохранить файл книги" }
            return true
        } finally { tmp.delete() }
    }
}
