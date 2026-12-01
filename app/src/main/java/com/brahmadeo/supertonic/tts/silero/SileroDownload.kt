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
    private const val CIS_SHA = "07d9b4d999852892102cf56ab7b94a6b0ceff204f5fde12c13ed980e4ec2141f"
    private val cisSizes = mapOf("pack.json" to 1931L, "tts_mel.ptl" to 26940195L,
        "backbone.pte" to 53380608L, "head.ptl" to 4962917L)
    private val cisSpeakers = mapOf("ru_aigul" to 1, "ru_albina" to 3, "ru_alexandr" to 5, "ru_alfia" to 7, "ru_alfia2" to 9, "ru_bogdan" to 12, "ru_dmitriy" to 14, "ru_ekaterina" to 16, "ru_vika" to 18, "ru_gamat" to 20, "ru_igor" to 22, "ru_karina" to 24, "ru_kejilgan" to 26, "ru_kermen" to 28, "ru_marat" to 31, "ru_miyau" to 33, "ru_nurgul" to 35, "ru_oksana" to 37, "ru_onaoy" to 39, "ru_ramilia" to 41, "ru_roman" to 43, "ru_safarhuja" to 45, "ru_saida" to 47, "ru_sibday" to 49, "ru_zara" to 51, "ru_zhadyra" to 53, "ru_zhazira" to 55, "ru_zinaida" to 57, "ru_eduard" to 58)
    private const val EXTRA_SHA="122ae0196d0b50f7e6f0659dd7fa854309ae256fcfdaecc68d69771e5f87a43d"
    private const val EXTRA_BYTES=80141313L
    private val extraSizes=mapOf("pack.json" to 1801L,"tts_mel.ptl" to 28314221L,"backbone.pte" to 53380480L,"head.ptl" to 4961893L)
    private val extraVoices=listOf("aidar","baya","kseniya","eugene","xenia","chulsky","anyanov","tovarisch","kazbek","grinberg","solokha","ponomarenko","ruslan","pavel","oleg","ivan","boris","dmitri","wp_gk_tramrunner","wp_muratov","ilya","olga")
    fun extra(context:Context)=com.brahmadeo.supertonic.tts.utils.AssetManager.getModelType(context)==com.brahmadeo.supertonic.tts.utils.AssetManager.SILERO_VOICES_MODEL
    fun cis(context: Context) = com.brahmadeo.supertonic.tts.utils.AssetManager.getModelType(context) == com.brahmadeo.supertonic.tts.utils.AssetManager.SILERO_CIS_MODEL
    fun voices(context: Context) = if(extra(context)) extraVoices else if (cis(context)) cisSpeakers.keys.toList() else ruVoices
    fun defaultVoice(context: Context) = if (cis(context)) "ru_alexandr" else "kseniya"
    private fun sha(context: Context) = if(extra(context)) EXTRA_SHA else if (cis(context)) CIS_SHA else RU_SHA
    private fun sizes(context: Context) = if(extra(context)) extraSizes else if (cis(context)) cisSizes else ruSizes
    private fun title(context: Context) = if(extra(context)) "Silero RU · 22 голоса" else if (cis(context)) "Silero CIS · 29 голосов" else "Silero v5.6"
    fun supported() = android.os.Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"
    // The RU folder keeps its v5.5 name: selected voice paths and book voices stay valid; the new SHA asks for v5.6.
    fun root(context: Context) = File(context.filesDir, if(extra(context)) "silero-ru-voices" else if (cis(context)) "silero-cis_ru" else "silero-v5_5_ru")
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
        val isExtra = extra(context)
        val isCis = !isExtra && cis(context)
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
            val url = if (isExtra) "https://github.com/davnozdu/supertonic-android/releases/download/silero-ru-voices-v1/ruvoice-pack-ru_voices.zip" else "$BASE/ruvoice-pack-${if (isCis) "cis_ru" else "ru-v5_6"}.zip"
            val expectedBytes = if (isExtra) EXTRA_BYTES else if (isCis) 85285099L else 85221248L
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
                val id = if (isCis) cisSpeakers.getValue(name) else index
                File(stage, "$name.json").writeText("{\"speaker\":$id}")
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
