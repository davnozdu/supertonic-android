package com.brahmadeo.supertonic.tts.silero

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext

object SileroDownload {
    // Silero v5_6_ru, exported by tools/export_silero_pack.py (forward takes focus_mask zeros and emphasis).
    private const val RU_SHA = "d79386e8e25c391ea4bf5b0081daf3b358ed0da494317cb4da1f95b549281fda"
    private const val BASE = "https://github.com/davnozdu/supertonic-android/releases/download/russian-resources-v1"
    private val ruSizes = mapOf("pack.json" to 922L, "tts_mel.ptl" to 26877978L,
        "backbone.pte" to 53380480L, "head.ptl" to 4961893L)
    private val ruVoices = listOf("aidar", "baya", "kseniya", "eugene", "xenia")
    fun voices(@Suppress("UNUSED_PARAMETER") context: Context) = ruVoices
    fun defaultVoice(@Suppress("UNUSED_PARAMETER") context: Context) = "kseniya"
    private fun sha(@Suppress("UNUSED_PARAMETER") context: Context) = RU_SHA
    private fun sizes(@Suppress("UNUSED_PARAMETER") context: Context) = ruSizes
    private fun title(@Suppress("UNUSED_PARAMETER") context: Context) = "Silero v5.6"
    /** The Silero v5.5 packs (CIS 29 voices, RU 22 voices) were removed in 5.0.10; their folders are deleted once. */
    val removedRoots = listOf("silero-cis_ru", "silero-ru-voices")
    fun supported() = android.os.Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"
    // The RU folder keeps its v5.5 name: selected voice paths and book voices stay valid; the new SHA asks for v5.6.
    fun root(context: Context) = File(context.filesDir, "silero-v5_5_ru")
    fun ready(context: Context): Boolean {
        val dir = root(context)
        return File(dir, "verified.sha256").takeIf { it.isFile }?.readText() == sha(context) &&
            sizes(context).all { (name, size) -> File(dir, name).length() == size } &&
            voices(context).all { File(dir, "$it.json").isFile }
    }
    private val downloadMutex = kotlinx.coroutines.sync.Mutex()
    suspend fun download(context: Context, progress: (String, Float) -> Unit) {
        downloadMutex.lock()
        try {
            com.brahmadeo.supertonic.tts.utils.ModelDownloadForeground.run(context) { withContext(Dispatchers.IO) {
        check(supported()) { "Silero работает только в версии ARM64 на телефоне ARM64" }
        val sizes = sizes(context)
        val SHA = sha(context)
        val title = title(context)
        val voiceList = voices(context)
        val dir = root(context)
        if (File(dir, "verified.sha256").takeIf { it.isFile }?.readText() == SHA &&
            sizes.all { (name, size) -> File(dir, name).length() == size } &&
            voiceList.all { File(dir, "$it.json").isFile }) { progress("$title готова", 1f); return@withContext }
        val stage = File(context.filesDir, dir.name + ".part")
        stage.deleteRecursively(); check(stage.mkdirs())
        val archive = File(context.filesDir, dir.name + ".download.zip")
        try {
            val url = "$BASE/ruvoice-pack-ru-v5_6.zip"
            val expectedBytes = 85221248L
            com.brahmadeo.supertonic.tts.utils.ResumableModelFile.fetch(url, archive, expectedBytes, SHA) { received, total ->
                progress("$title: ${received / 1048576} / ${total / 1048576} МБ", (received.toFloat() / total * .85f).coerceAtMost(.85f))
            }
            progress("Проверка и распаковка $title", .9f)
            ZipInputStream(archive.inputStream()).use { zip ->
                val seen = mutableSetOf<String>()
                while (true) {
                    coroutineContext.ensureActive()
                    val entry = zip.nextEntry ?: break
                    val expected = sizes[entry.name] ?: error("Неожиданный файл в архиве Silero")
                    check(seen.add(entry.name))
                    val target = File(stage, entry.name)
                    target.outputStream().use { output ->
                        val buffer = ByteArray(65536); var countTotal = 0L
                        while (true) {
                            coroutineContext.ensureActive()
                            val count = zip.read(buffer); if (count < 0) break
                            countTotal += count; check(countTotal <= expected)
                            output.write(buffer, 0, count)
                        }
                    }
                    check(target.length() == expected)
                }
                check(seen == sizes.keys)
            }
            archive.delete()
            voiceList.forEachIndexed { index, name ->
                File(stage, "$name.json").writeText("{\"speaker\":$index}")
            }
            File(stage, "verified.sha256").writeText(SHA)
            coroutineContext.ensureActive()
            val backup = File(context.filesDir, dir.name + ".old").apply { deleteRecursively() }
            val hadOld = dir.exists() && dir.renameTo(backup)
            if (dir.exists()) dir.deleteRecursively()
            if (!stage.renameTo(dir)) {
                if (hadOld) backup.renameTo(dir)
                error("Не удалось сохранить файлы Silero")
            }
            backup.deleteRecursively()
            progress("$title готова", 1f)
        } finally { stage.deleteRecursively() }
    } }
        } finally { downloadMutex.unlock() }
    }
}
