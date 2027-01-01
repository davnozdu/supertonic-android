package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.util.Log
import com.brahmadeo.supertonic.tts.R
import com.brahmadeo.supertonic.tts.tera.TeraStressDictionary
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

object AssetManager {
    private const val TAG = "AssetManager"
    const val MODEL_VERSION = "v3"

    const val DEFAULT_MODEL = "teratts_v2"
    const val TERA_MODEL = "teratts_v2"
    const val POCKET_MODEL = "shtorm_pocket_ru"
    const val KOKORO_MODEL = "kokoro_ru_v2"
    const val SILERO_MODEL = "silero_v5_5_ru"
    /** Removed in 5.0.10 (Silero v5.5 voice packs); a stored choice falls back to [SILERO_MODEL]. */
    private val REMOVED_SILERO = setOf("silero_cis_ru", "silero_ru_voices")
    private const val TERA_REVISION = "f05ea799094571a3553904a555df3834fb0b963b"
    private const val TERA_BASE_URL = "https://huggingface.co/TeraSpace/TeraTTSv2/resolve/$TERA_REVISION"
    private const val TERA_DICTIONARY_URL =
        "https://github.com/davnozdu/supertonic-dictionaries/releases/download/russian-v1.1"
    val TERA_VOICES = com.brahmadeo.supertonic.tts.tera.TeraVoices.names

    fun isPocket(context: Context): Boolean = getModelType(context) == POCKET_MODEL
    fun isKokoro(context: Context): Boolean = getModelType(context) == KOKORO_MODEL
    /** Model-picker entry; Kokoro's Q8 / full-precision package is a setting of the one Kokoro model. */
    fun modelChoice(context: Context): String = getModelType(context)
    fun russianVoices(context: Context): List<String> = HiddenVoices.filter(context, getModelType(context), allRussianVoices(context))
    /** Every voice of the model, hidden ones included (see [HiddenVoices]). */
    fun allRussianVoices(context: Context): List<String> = when {
        isKokoro(context) -> com.brahmadeo.supertonic.tts.kokoro.KokoroDownload.voices
        isPocket(context) -> com.brahmadeo.supertonic.tts.pocket.PocketVoices.installed(context)
        isSilero(context) -> com.brahmadeo.supertonic.tts.silero.SileroDownload.voices(context)
        else -> teraVoices(context)
    }
    /** Built-in Tera voices plus the user's imported ones. */
    fun teraVoices(context: Context): List<String> = TERA_VOICES + com.brahmadeo.supertonic.tts.tera.TeraVoiceLibrary.installed(context) +
        com.brahmadeo.supertonic.tts.tera.TeraCustomVoices.installed(context)
    fun isTera(context: Context): Boolean = getModelType(context) == TERA_MODEL
    fun isSilero(context: Context): Boolean = getModelType(context) == SILERO_MODEL
    fun isRussianModel(context: Context): Boolean = isTera(context) || isSilero(context) || isPocket(context) || isKokoro(context)

    /** Голос по образцу живёт в Shtorm. Его могут попросить по имени («Рая», KOReader) при любой выбранной модели:
     * тогда эту речь ведёт Shtorm, выбор модели не меняется. */
    fun ownRecording(context: Context, selected: String): File? {
        val name = File(selected).name.removeSuffix(".json")
        if (isPocket(context) || !com.brahmadeo.supertonic.tts.pocket.PocketCustomVoices.isCustom(name)) return null
        if (name !in com.brahmadeo.supertonic.tts.pocket.PocketCustomVoices.installed(context) || name in allRussianVoices(context)) return null
        return com.brahmadeo.supertonic.tts.books.BookVoiceCatalog.file(context, "$POCKET_MODEL::$name")
    }
    fun voiceFile(context: Context, selected: String): File {
        ownRecording(context, selected)?.let { return it }
        val base = File(context.filesDir, MODEL_VERSION)
        if (isKokoro(context)) return com.brahmadeo.supertonic.tts.kokoro.KokoroDownload.voiceFile(context, selected)
        if (isPocket(context)) return com.brahmadeo.supertonic.tts.pocket.PocketVoices.voiceFile(context,selected)
        if (isSilero(context)) {
            val name = File(selected).name.removeSuffix(".json")
                .takeIf { it in com.brahmadeo.supertonic.tts.silero.SileroDownload.voices(context) } ?: com.brahmadeo.supertonic.tts.silero.SileroDownload.defaultVoice(context)
            return File(com.brahmadeo.supertonic.tts.silero.SileroDownload.root(context), "$name.json")
        }
        com.brahmadeo.supertonic.tts.tera.TeraVoices.ensureInstalled(context)
        val name = File(selected).name.removeSuffix(".json")
        if (com.brahmadeo.supertonic.tts.tera.TeraVoiceLibrary.isLibrary(name) && name in com.brahmadeo.supertonic.tts.tera.TeraVoiceLibrary.installed(context))
            return File(com.brahmadeo.supertonic.tts.tera.TeraVoiceLibrary.root(context), "$name/style_ttl.npy")
        val voice = name
            .takeIf { it in TERA_VOICES || (com.brahmadeo.supertonic.tts.tera.TeraCustomVoices.isCustom(it) && it in com.brahmadeo.supertonic.tts.tera.TeraCustomVoices.installed(context)) } ?: "ru_f1"
        return File(base, "tera/styles/$voice/style_ttl.npy")
    }

    /** Models the app can still run. The original Supertonic ONNX presets were removed in 5.0.10. */
    private val MODELS = setOf(TERA_MODEL, POCKET_MODEL, KOKORO_MODEL, SILERO_MODEL)

    fun getModelType(context: Context): String {
        val stored = context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE)
            .getString("selected_model", DEFAULT_MODEL) ?: DEFAULT_MODEL
        return if (stored in MODELS) stored else DEFAULT_MODEL
    }

    /** A removed Supertonic preset falls back to Tera; its files (filesDir/v3/onnx, voice_styles) are deleted once. */
    fun migrateRemovedModels(context: Context) {
        val prefs = context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE)
        val stored = prefs.getString("selected_model", null)
        val base = File(context.filesDir, MODEL_VERSION)
        val leftovers = (listOf(File(base, "onnx"), File(base, "voice_styles")) +
            com.brahmadeo.supertonic.tts.silero.SileroDownload.removedRoots.flatMap { name ->
                listOf(name, "$name.part", "$name.old", "$name.download.zip").map { File(context.filesDir, it) } }).filter { it.exists() }
        if ((stored == null || stored in MODELS) && leftovers.isEmpty() && !prefs.contains("last_downloaded_native_model")) return
        leftovers.forEach { it.deleteRecursively() }
        prefs.edit().apply {
            // A voice of a removed Silero pack (ru_roman …) is not in v5.6: voiceFile() then takes kseniya.
            if (stored != null && stored !in MODELS) putString("selected_model", if (stored in REMOVED_SILERO) SILERO_MODEL else DEFAULT_MODEL)
            remove("last_downloaded_native_model")
            if (prefs.getString("last_downloaded_model", null).let { it != null && it !in MODELS }) remove("last_downloaded_model")
        }.apply()
        Log.i(TAG, "Removed Supertonic model leftovers: selected=$stored files=${leftovers.size}")
    }

    fun setModelType(context: Context, type: String) {
        com.brahmadeo.supertonic.tts.llm.ReaderAudioAhead.cancel()
        com.brahmadeo.supertonic.tts.SupertonicTTS.setCancelled(true)
        context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE)
            .edit().putString("selected_model", type).apply()
    }

    /** @param localPath path under filesDir/v3/ (Tera keeps its own tera/ directory). */
    private data class AssetFile(val remoteName: String, val localPath: String, val baseUrl: String)

    private fun getFilesForModel(modelType: String): List<AssetFile> =
        when (modelType) {
            TERA_MODEL -> {
                val paths = listOf(
                    "models/duration_predictor.onnx", "models/text_encoder.onnx",
                    "models/sampler_distilled_cfg3_8step.onnx", "models/vocoder.onnx",
                    "unicode_indexer.json",
                    "ruaccent/dictionary/yo_words.json.gz"
                ) + TERA_VOICES.flatMap { voice ->
                    listOf("styles/$voice/style_dp.npy", "styles/$voice/style_ttl.npy")
                }
                paths.map { AssetFile(it, "tera/$it", TERA_BASE_URL) } +
                    AssetFile("tera_accents.sacc", "tera/accents.sacc", TERA_DICTIONARY_URL)
            }
            else -> emptyList()
        }

    fun isReady(context: Context): Boolean {
        if (isTera(context)) com.brahmadeo.supertonic.tts.tera.TeraVoices.ensureInstalled(context)
        if (isRussianModel(context) && !com.brahmadeo.supertonic.tts.ruaccent.RuAccent2.baseReady(context)) return false
        if (isKokoro(context)) return com.brahmadeo.supertonic.tts.kokoro.KokoroDownload.ready(context)
        if (isPocket(context)) return com.brahmadeo.supertonic.tts.pocket.PocketDownload.ready(context)
        if (isSilero(context)) return com.brahmadeo.supertonic.tts.silero.SileroDownload.supported() &&
            com.brahmadeo.supertonic.tts.silero.SileroDownload.ready(context)
        val baseDir = File(context.filesDir, MODEL_VERSION)
        if (!baseDir.exists()) return false
        return getFilesForModel(TERA_MODEL).all { File(baseDir, it.localPath).exists() } &&
            BinaryAccentDictionary.looksLikeSacc(TeraStressDictionary.databaseFile(File(baseDir, "tera")))
    }

    suspend fun download(context: Context, onProgress: (String, Float) -> Unit) = ModelDownloadForeground.run(context) {
        downloadInForeground(context,onProgress)
    }
    private suspend fun downloadInForeground(context: Context, onProgress: (String, Float) -> Unit) {
        if (isKokoro(context)) {
            com.brahmadeo.supertonic.tts.kokoro.KokoroDownload.download(context) { status, value -> onProgress(status, value * .9f) }
            com.brahmadeo.supertonic.tts.ruaccent.RuAccent2.downloadBase(context) { status, value -> onProgress(status, .9f + value * .1f) }
            val prefs = context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE)
            // Only an explicit "full precision" choice fetches the extra ~620 MB.
            if (prefs.contains("kokoro_full_precision") && prefs.getBoolean("kokoro_full_precision", false))
                com.brahmadeo.supertonic.tts.kokoro.KokoroDownload.downloadFull(context, onProgress)
            return
        }
        if (isPocket(context)) {
            com.brahmadeo.supertonic.tts.pocket.PocketDownload.download(context) { status,value -> onProgress(status,value*.9f) }
            com.brahmadeo.supertonic.tts.ruaccent.RuAccent2.downloadBase(context) { status,value -> onProgress(status,.9f+value*.1f) }
            return
        }
        if (isSilero(context)) {
            com.brahmadeo.supertonic.tts.silero.SileroDownload.download(context) { status, value -> onProgress(status, value * .7f) }
            com.brahmadeo.supertonic.tts.ruaccent.RuAccent2.downloadBase(context) { status, value -> onProgress(status, .7f + value * .3f) }
            return
        }
        val modelType = TERA_MODEL
        com.brahmadeo.supertonic.tts.tera.TeraVoices.ensureInstalled(context)
        val files = getFilesForModel(modelType)

        withContext(Dispatchers.IO) {
            val baseDir = File(context.filesDir, MODEL_VERSION)
            if (!baseDir.exists()) baseDir.mkdirs()

            val prefs = context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE)
            // Up to 4 files in flight simultaneously — big files like
            // vector_estimator.onnx (~64 MB) and vocoder.onnx (~97 MB) used
            // to download serially after every small voice JSON. Parallel
            // saturates the GitHub Releases CDN and the device's bandwidth,
            // typically 2-3x faster end-to-end on a healthy connection.
            val sema = Semaphore(4)
            val finished = AtomicInteger(0)
            coroutineScope {
                files.map { asset ->
                    async {
                        sema.withPermit {
                            val targetFile = File(baseDir, asset.localPath)
                            if (!targetFile.exists()) {
                                targetFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
                                val url = "${asset.baseUrl}/${asset.remoteName}"
                                val partFile = File(targetFile.absolutePath + ".part")
                                try {
                                    Log.d(TAG, "Downloading $url -> ${targetFile.absolutePath}")
                                    run {
                                        partFile.delete()
                                        val connection = URL(url).openConnection().apply {
                                            connectTimeout = 15000
                                            readTimeout = 30000
                                        }
                                        try {
                                            connection.getInputStream().use { input -> FileOutputStream(partFile).use { output ->
                                                val buffer=ByteArray(65536)
                                                while(true) {
                                                    coroutineContext.ensureActive()
                                                    val count=input.read(buffer); if(count<0) break
                                                    output.write(buffer,0,count)
                                                }
                                            } }
                                            val size=connection.contentLengthLong
                                            check(size < 0 || partFile.length() == size) { "Неполная загрузка ${asset.remoteName}" }
                                        } finally { (connection as? java.net.HttpURLConnection)?.disconnect() }
                                    }
                                    coroutineContext.ensureActive()
                                    check(partFile.length() > 0 && partFile.renameTo(targetFile)) {
                                        "Не удалось завершить загрузку ${asset.remoteName}"
                                    }
                                } catch (e: Exception) {
                                    Log.e(TAG, "Failed to download ${asset.remoteName}", e)
                                    partFile.delete()
                                    throw e
                                }
                            }
                        }
                        val n = finished.incrementAndGet()
                        val downloadShare = if (modelType == TERA_MODEL) 0.9f else 1f
                        onProgress(context.getString(R.string.download_file_status, asset.localPath), n.toFloat() / files.size * downloadShare)
                    }
                }.awaitAll()
            }
            if (modelType == TERA_MODEL) {
                val teraRoot = File(baseDir, "tera")
                if (!BinaryAccentDictionary.looksLikeSacc(TeraStressDictionary.databaseFile(teraRoot))) {
                    // Existing interrupted installs may still have the old JSON.
                    // New installs download the ready-to-use binary from GitHub.
                    onProgress(context.getString(R.string.download_index_status), 0.95f)
                    TeraStressDictionary.prepare(teraRoot)
                }
            }
            
            if (modelType == TERA_MODEL) com.brahmadeo.supertonic.tts.ruaccent.RuAccent2.downloadBase(context, onProgress)
            prefs.edit().putString("last_downloaded_model", modelType).apply()
            onProgress(context.getString(R.string.download_ready_status), 1.0f)
        }
    }

    fun delete(context: Context) {
        if (isKokoro(context)) {
            com.brahmadeo.supertonic.tts.kokoro.KokoroDownload.root(context).deleteRecursively()
            return
        }
        if (isPocket(context)) {
            com.brahmadeo.supertonic.tts.pocket.PocketDownload.root(context).deleteRecursively()
            return
        }
        if (isSilero(context)) {
            com.brahmadeo.supertonic.tts.silero.SileroDownload.root(context).deleteRecursively()
            return
        }
        val baseDir = File(context.filesDir, MODEL_VERSION)
        if (baseDir.exists()) {
            baseDir.deleteRecursively()
        }
        context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE)
            .edit().remove("last_downloaded_model").apply()
    }

    fun cleanupOldVersions(context: Context) {
        listOf("v1", "v2").forEach { old ->
            val dir = File(context.filesDir, old)
            if (dir.exists()) {
                Log.i(TAG, "Cleaning up legacy model dir: $old")
                dir.deleteRecursively()
            }
        }
    }
}
