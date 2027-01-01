package com.brahmadeo.supertonic.tts.asr

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import com.brahmadeo.supertonic.tts.readers.RayaInstaller
import com.brahmadeo.supertonic.tts.utils.ResumableModelFile
import java.io.File

/** Распознавание речи на телефоне: GigaAM-Dev (дообучение GigaAM v4, MIT). Слышит русскую речь с пунктуацией, а английские
 * названия и термины пишет латиницей. Файл весов тот же, что у «Раи», считает его движок на C (cpp/gigaam). Скачивается только
 * по просьбе, загружается на вопрос и уходит из памяти через две минуты. */
object GigaAm {
    const val SAMPLE_RATE = 16000
    private const val NAME = "gigaam_dev_v4.gamc"
    private const val SIZE = 250_668_416L
    private const val SHA = "769ea872386bb1365bff867caabcb98066b2f6332c7f7c683e60206188277742"
    private const val URL = "https://github.com/davnozdu/raya/releases/download/models-1/$NAME"
    const val SIZE_MB = 251
    /** Два самых быстрых ядра: с четырьмя потоками медленные задерживают остальные (замер «Раи» на Snapdragon 8 Elite Gen 5). */
    private const val THREADS = 2
    /** Длиннее движку не дают: память внимания растёт с квадратом длины. */
    private const val PART = SAMPLE_RATE * 25

    private fun folder(context: Context) = File(context.applicationContext.noBackupFilesDir, "asr")
    private fun dir(context: Context) = File(folder(context), "gigaam-v4")
    private fun marker(context: Context) = File(dir(context), "verified")
    private fun own(context: Context) = marker(context).isFile && File(dir(context), NAME).length() == SIZE

    fun ready(context: Context) = own(context) || lent(context)?.let { it.close(); true } ?: false

    /** Модель «Раи», если она ею делится: второй копии на телефоне тогда не нужно. */
    private fun lent(context: Context): ParcelFileDescriptor? = runCatching {
        val authority = RayaInstaller.PACKAGE + ".speech"
        val owner = context.packageManager.resolveContentProvider(authority, 0)?.applicationInfo ?: return null
        if (owner.packageName != RayaInstaller.PACKAGE || !RayaInstaller.trusted(context, owner.uid)) return null
        context.contentResolver.openFileDescriptor(Uri.parse("content://$authority/$NAME"), "r")?.let { if (it.statSize == SIZE) it else { it.close(); null } }
    }.getOrNull()

    /** Скачивает с продолжением и проверяет; [progress] получает байты: сколько есть и сколько всего. */
    suspend fun download(context: Context, progress: (Long, Long) -> Unit) {
        val d = dir(context).apply { mkdirs() }
        ResumableModelFile.fetch(URL, File(d, NAME), SIZE, SHA) { got, _ -> progress(got, SIZE) }
        marker(context).writeText(SHA)
        File(folder(context), "gigaam-v3").deleteRecursively()
        progress(SIZE, SIZE)
    }

    fun delete(context: Context) { unload(); dir(context).deleteRecursively() }

    private var engine = 0L
    private var vocab: List<String> = emptyList()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val idle = Runnable { Thread({ unload() }, "gigaam-idle").start() }

    @Synchronized private fun unload() { if (engine != 0L) NativeGigaAm.close(engine); engine = 0L }

    /** Что сказано в [samples] (16 кГц моно, −1…1), со знаками препинания; пусто, если слов нет. */
    @Synchronized fun recognize(context: Context, samples: FloatArray): String {
        main.removeCallbacks(idle)
        try {
            if (engine == 0L) {
                vocab = context.assets.open("gigaam_vocab.txt").bufferedReader().use { r -> words(r.readText()) }
                val file = if (own(context)) ParcelFileDescriptor.open(File(dir(context), NAME), ParcelFileDescriptor.MODE_READ_ONLY) else lent(context)
                engine = file?.use { NativeGigaAm.open(it.fd, THREADS) } ?: 0L
                check(engine != 0L) { "Распознавание речи не открылось" }
            }
            return parts(samples, PART).map { text(checkNotNull(NativeGigaAm.hear(engine, it)) { "Речь не распознана" }, vocab) }.filter { it.isNotEmpty() }.joinToString(" ")
        } finally { main.postDelayed(idle, 120_000L) }
    }

    internal fun words(file: String) = file.lines().filter { it.isNotEmpty() }.map { it.substringBeforeLast(' ') }

    internal fun text(tokens: IntArray, vocab: List<String>): String = buildString {
        for (t in tokens) vocab.getOrNull(t)?.takeIf { !it.startsWith("<") }?.let { append(it) }
    }.replace('▁', ' ').replace(Regex(" +"), " ").trim()

    /** Длинная запись делится в самом тихом месте последней трети куска, чтобы не разрезать слово. */
    internal fun parts(x: FloatArray, most: Int): List<FloatArray> {
        if (x.size <= most) return if (x.size < SAMPLE_RATE / 10) emptyList() else listOf(x)
        val step = SAMPLE_RATE / 50; var at = most; var quiet = Float.MAX_VALUE
        for (i in most * 2 / 3 until most - 5 * step step step) {
            var e = 0f; for (k in i until i + 5 * step) e += x[k] * x[k]
            if (e < quiet) { quiet = e; at = i + 5 * step / 2 }
        }
        return listOf(x.copyOf(at)) + parts(x.copyOfRange(at, x.size), most)
    }
}

/** Движок в cpp/gigaam; вызовы по одному, их сторожит [GigaAm]. */
internal object NativeGigaAm {
    init { System.loadLibrary("mytts_gigaam") }
    external fun open(fd: Int, threads: Int): Long
    external fun hear(handle: Long, pcm: FloatArray): IntArray?
    external fun close(handle: Long)
}
