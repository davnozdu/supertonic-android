package com.brahmadeo.supertonic.tts.pocket

import android.content.Context
import android.util.Log

/**
 * Голоса Shtorm книги заранее. При первой реплике каждого голоса модель готовит его образец (кэш .emb/.kv в
 * shtorm-pocket-v2/…/.cache) — несколько секунд; если звук наперёд не успел, читалка в это время ждёт («заедает»
 * на первой реплике каждого персонажа). После подготовки или импорта книги и после «Расставить голоса» каждый её
 * голос Shtorm один раз произносит короткое «А.» в фоне: кэш голоса остаётся на диске, при чтении задержки нет.
 * Синтез — с приоритетом упреждения: он уступает живому чтению ([com.brahmadeo.supertonic.tts.SupertonicTTS]).
 */
object PocketVoiceWarmup {
    private const val TAG = "PocketWarmup"
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "PocketWarmup").apply {
        isDaemon = true; priority = Thread.MIN_PRIORITY } }

    /** Прогреть голоса книги [book] в фоне (через [delayMs], чтобы не мешать концу подготовки). */
    fun later(context: Context, book: Long, delayMs: Long = 3000) {
        val ctx = context.applicationContext
        worker.execute { runCatching { Thread.sleep(delayMs); warm(ctx, book) }.onFailure { Log.w(TAG, "warmup: ${it.javaClass.simpleName}") } }
    }

    private fun warm(ctx: Context, book: Long) {
        val pkg = com.brahmadeo.supertonic.tts.books.BookLibrary.get(ctx, book) ?: return
        val B = com.brahmadeo.supertonic.tts.books.BookVoices
        val refs = LinkedHashSet<String>()
        runCatching { refs += B.author(ctx, book) }
        for (i in pkg.casts.indices) runCatching {
            val a = B.assignment(ctx, book, pkg, i)
            refs += a.characters.values; a.male?.let(refs::add); a.female?.let(refs::add)
        }
        val files = refs.mapNotNull { ref ->
            val parsed = com.brahmadeo.supertonic.tts.books.BookVoiceRef.parse(ref)
            if (parsed != null && parsed.model != com.brahmadeo.supertonic.tts.utils.AssetManager.POCKET_MODEL) return@mapNotNull null
            com.brahmadeo.supertonic.tts.books.BookVoiceCatalog.file(ctx, ref)
                ?.takeIf { com.brahmadeo.supertonic.tts.books.BookVoiceCatalog.modelForFile(ctx, it.absolutePath) == com.brahmadeo.supertonic.tts.utils.AssetManager.POCKET_MODEL }
        }.distinctBy { it.absolutePath }
        if (files.isEmpty()) return
        val started = android.os.SystemClock.elapsedRealtime()
        var done = 0
        for (file in files) {
            // Чтение идёт и упреждение ждёт модель — прогрев не встаёт в очередь перед ним.
            val ok = runCatching { com.brahmadeo.supertonic.tts.SupertonicTTS.generateAudio("А.", "ru", file.absolutePath, 1f, 0f, 5, 1f, null,
                preparationGeneration = com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache.generation, skipDictionary = true) }.getOrNull()
            if (ok != null) done++
        }
        Log.i(TAG, "Голоса книги прогреты: $done за ${android.os.SystemClock.elapsedRealtime() - started} мс")
    }
}
