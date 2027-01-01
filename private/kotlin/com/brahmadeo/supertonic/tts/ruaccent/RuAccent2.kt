package com.brahmadeo.supertonic.tts.ruaccent

import android.content.Context
import android.net.ConnectivityManager
import android.os.SystemClock
import android.util.Log
import com.brahmadeo.supertonic.tts.utils.ModelDownloadForeground
import com.brahmadeo.supertonic.tts.utils.ResumableModelFile
import com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache
import com.brahmadeo.supertonic.tts.utils.StressOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext

/** RUAccent 2.0 на телефоне: ударения, ё и омографы одной моделью вместо Silero Stress, словаря RUAccent 1.x и
 * облачного арбитра. По умолчанию medium, скачивается сама по безлимитной сети; small и large — только когда их
 * выбрали. Пока файлов нет (или модель не запустилась), работает прежняя схема. docs/ruaccent-2.md. */
object RuAccent2 {
    private const val TAG = "RuAccent2"
    private const val BASE = "https://github.com/davnozdu/supertonic-android/releases/download/ruaccent-v2/"

    class Pack(val name: String, val size: Long, val sha: String)
    enum class Tier(val id: String, val title: String, val about: String, val pack: Pack) {
        SMALL("small", "Маленькая", "Скачать 38 МБ. Самая быстрая, чуть чаще ошибается в омографах.",
            Pack("small", 37_873_505L, "f8aa3eee6eabf451083100eebf76193ab0adab0224fcbadf850e401db835d04d")),
        MEDIUM("medium", "Средняя · по умолчанию", "Скачать 45 МБ. Лучшее сочетание точности и расхода батареи.",
            Pack("medium", 44_877_553L, "1baa019164590f6d1719872186e9b1c71297e825bdf45ef0224b2987b3c3223f")),
        LARGE("large", "Большая", "Скачать 168 МБ. Точность почти как у средней, а процессора нужно примерно в 4 раза больше и около 210 МБ памяти.",
            Pack("large", 168_451_435L, "4074197d4356bb54a393e6dd6ddc7e526a4db267540d1ceb0e5dfca574048c66"))
    }
    private val COMMON = Pack("common", 8_339_822L, "6b0c8056401fc012af107fa923a4661d3c7b567bc12a82d10b7118d6ab53ce7e")
    const val OFF = "off"

    /** Проба (StressProbe): другая модель на один прогон, "off" — прежняя схема; настройки не меняются. */
    @Volatile var override: String? = null

    private fun root(ctx: Context) = File(ctx.filesDir, "ruaccent2-v1")
    private fun dir(ctx: Context, p: Pack) = File(root(ctx), p.name)
    private fun ready(ctx: Context, p: Pack) = File(dir(ctx, p), "ok").let { it.isFile && it.readText() == p.sha }
    fun ready(ctx: Context, tier: Tier) = ready(ctx, COMMON) && ready(ctx, tier.pack)

    /** Выбранная модель; null — выбрана прежняя схема. */
    fun choice(ctx: Context): Tier? {
        val id = override ?: ctx.applicationContext.getSharedPreferences("SupertonicPrefs", 0).getString(StressOptions.RUACCENT2, null) ?: Tier.MEDIUM.id
        return if (id == OFF) null else Tier.entries.firstOrNull { it.id == id } ?: Tier.MEDIUM
    }

    private var engine: AccentEngine? = null
    private var loaded: Tier? = null
    /** Модель, которая не запустилась в этом процессе: до перезапуска работает прежняя схема. */
    @Volatile private var broken: Tier? = null
    @Volatile private var confirmed: Tier? = null
    private var lastUsed = 0L
    private val cache = object : LinkedHashMap<String, String>(128, .75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, String>?) = size > 512
    }

    /** Модель выбрана, скачана и работает. Недостающую сама ставит на скачивание (не ждёт). */
    fun active(ctx: Context): Boolean {
        val tier = choice(ctx) ?: return false
        if (tier == broken) return false
        if (tier == confirmed) return true
        if (ready(ctx, tier)) { confirmed = tier; return true }
        ensure(ctx, tier)
        return false
    }

    @Synchronized private fun engine(ctx: Context): AccentEngine? {
        val tier = choice(ctx) ?: return null
        if (!active(ctx)) return null
        lastUsed = SystemClock.elapsedRealtime()
        engine?.takeIf { loaded == tier }?.let { return it }
        unload()
        return try {
            val started = SystemClock.elapsedRealtime()
            AccentEngine(dir(ctx, COMMON), dir(ctx, tier.pack)).also {
                engine = it; loaded = tier
                Log.i(TAG, "Loaded ${tier.id} ms=${SystemClock.elapsedRealtime() - started}")
            }
        } catch (t: Throwable) { failed(tier, t); null }
    }

    private fun failed(tier: Tier, t: Throwable) {
        broken = tier; unload()
        Log.e(TAG, "${tier.id} failed; the previous chain stays until restart", t)
    }

    @Synchronized fun clearCache() { cache.clear() }
    @Synchronized fun unload() {
        engine?.close(); if (engine != null) Log.i(TAG, "Unloaded")
        engine = null; loaded = null; cache.clear()
    }

    init {
        Executors.newSingleThreadScheduledExecutor { Thread(it, "RuAccent2Idle").apply { isDaemon = true } }
            .scheduleWithFixedDelay({ synchronized(this) { if (engine != null && SystemClock.elapsedRealtime() - lastUsed > 120_000) unload() } }, 30, 30, TimeUnit.SECONDS)
    }

    /** [text] с ударениями (U+0301) и ё; знаки, уже стоящие в тексте, сохраняются. null — RUAccent 2 не работает. */
    @Synchronized fun mark(ctx: Context, text: String, yo: Boolean = StressOptions.yoSilero(ctx)): String? {
        val e = engine(ctx) ?: return null
        val key = (if (yo) "ё" else "е") + text
        cache[key]?.let { return it }
        val started = SystemClock.elapsedRealtime()
        return try {
            AccentMerge.render(text, e.words(text), yo).also {
                cache[key] = it; lastUsed = SystemClock.elapsedRealtime()
                com.brahmadeo.supertonic.tts.utils.DiagLog.i(TAG, "chars=${text.length} ms=${lastUsed - started}")
            }
        } catch (t: Throwable) { failed(loaded ?: Tier.MEDIUM, t); null }
    }

    /** Текст после LLM (или словаря имён): ударения и ё решает RUAccent 2, от LLM остаются только имена, которых он не
     * знает. Знаки самой книги [source] не меняются. null — RUAccent 2 не работает. */
    @Synchronized fun finish(ctx: Context, source: String, text: String, yo: Boolean, bookNames: Set<String> = emptySet()): String? {
        val e = engine(ctx) ?: return null
        return try { AccentMerge.finish(source, text, yo, bookNames, e::words) } catch (t: Throwable) { failed(loaded ?: Tier.MEDIUM, t); null }
    }

    /** Есть ли словоформа в словаре RUAccent 2 (строчными); null — он не работает. */
    @Synchronized fun known(ctx: Context, word: String): Boolean? = engine(ctx)?.known(word)

    // Скачивание
    private val lock = Mutex()
    private val background = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "RuAccent2Download").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    @Volatile private var retryAt = 0L

    private fun ensure(ctx: Context, tier: Tier) {
        if (SystemClock.elapsedRealtime() < retryAt || background.get()) return
        val metered = runCatching { (ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).isActiveNetworkMetered }.getOrDefault(true)
        if (metered || !background.compareAndSet(false, true)) { retryAt = SystemClock.elapsedRealtime() + 60_000; return }
        val app = ctx.applicationContext
        worker.execute {
            try { runBlocking { install(app, tier) { _, _ -> } } } catch (t: Throwable) {
                retryAt = SystemClock.elapsedRealtime() + 600_000
                Log.w(TAG, "Download failed: ${t.javaClass.simpleName}: ${t.message}; retried later")
            } finally { background.set(false) }
        }
    }

    /** Явное скачивание из настроек или вместе с голосовой моделью. */
    suspend fun download(ctx: Context, tier: Tier, progress: (String, Float) -> Unit) =
        ModelDownloadForeground.run(ctx) { withContext(Dispatchers.IO) { install(ctx.applicationContext, tier, progress) } }

    /** Ресурсы ударений для новой установки: выбранная RUAccent 2, а при выборе прежней схемы — Silero Stress. */
    suspend fun downloadBase(ctx: Context, progress: (String, Float) -> Unit) {
        val tier = choice(ctx)
        if (tier == null) com.brahmadeo.supertonic.tts.local.LocalRussianAssets.download(ctx, progress)
        else if (!baseReady(ctx)) download(ctx, tier, progress)
    }

    /** Телефону есть чем ставить ударения. */
    fun baseReady(ctx: Context) = com.brahmadeo.supertonic.tts.local.LocalRussianAssets.ready(ctx) || Tier.entries.any { ready(ctx, it) }

    private suspend fun install(ctx: Context, tier: Tier, progress: (String, Float) -> Unit) = lock.withLock {
        if (ready(ctx, tier)) return@withLock
        val packs = listOf(COMMON, tier.pack).filter { !ready(ctx, it) }
        val total = packs.sumOf { it.size }; var before = 0L
        root(ctx).mkdirs()
        check(root(ctx).usableSpace > total * 3) { "Мало свободного места: нужно ${total * 3 / 1048576} МБ" }
        for (p in packs) {
            val zip = File(root(ctx), "${p.name}.zip")
            ResumableModelFile.fetch("${BASE}ruaccent2-${p.name}-v1.zip", zip, p.size, p.sha) { got, _ ->
                progress("RUAccent 2.0: ${(before + got) / 1048576} из ${total / 1048576} МБ", (before + got).toFloat() / total * .95f)
            }
            progress("RUAccent 2.0: распаковка", .96f)
            val stage = File(root(ctx), "${p.name}.part"); stage.deleteRecursively(); check(stage.mkdirs())
            try {
                ZipInputStream(zip.inputStream().buffered()).use { z ->
                    while (true) {
                        coroutineContext.ensureActive()
                        val e = z.nextEntry ?: break
                        check(Regex("[A-Za-z0-9.]+").matches(e.name) && ".." !in e.name) { "Неожиданный файл в архиве" }
                        File(stage, e.name).outputStream().use { z.copyTo(it, 1 shl 16) }
                    }
                }
                File(stage, "ok").writeText(p.sha)
                dir(ctx, p).deleteRecursively(); check(stage.renameTo(dir(ctx, p))) { "Не удалось сохранить файлы RUAccent 2.0" }
            } finally { stage.deleteRecursively() }
            zip.delete(); before += p.size
        }
        Log.i(TAG, "Installed ${tier.id}")
        progress("RUAccent 2.0 готова", 1f)
        // Уже подготовленный прежней схемой текст размечается заново.
        if (choice(ctx) == tier) SpeechPreparationCache.clear()
    }

    /** Удаляет скачанную модель, которая сейчас не выбрана. */
    @Synchronized fun delete(ctx: Context, tier: Tier) { if (choice(ctx) != tier && loaded != tier) dir(ctx, tier.pack).deleteRecursively() }
}
