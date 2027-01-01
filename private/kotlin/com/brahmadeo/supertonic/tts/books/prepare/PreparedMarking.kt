package com.brahmadeo.supertonic.tts.books.prepare

import android.content.Context
import com.brahmadeo.supertonic.tts.books.BookFingerprint
import com.brahmadeo.supertonic.tts.books.PreparedText
import com.brahmadeo.supertonic.tts.llm.LlmProviders
import com.brahmadeo.supertonic.tts.llm.PreparedTextValidator
import java.io.File

/** Готовит текст книги заранее: те же ударения, ё и пунктуация, что при чтении, но посчитанные один раз при
 * подготовке и записанные в файл книги ([PreparedText]). Пакеты по [CHARS] знаков — как на чтении, поэтому
 * результат совпадает. Каждый пакет кэшируется по своему тексту: повторная подготовка ничего не пересчитывает.
 * Сбой облака не портит книгу: что успело посчитаться, то и попадёт в файл, остальное при чтении пойдёт обычным
 * путём — облаком, если оно есть, или словарями. */
object PreparedMarking {
    private const val CHARS = 2400
    data class Result(val paragraphs: Int, val sentences: Int, val failed: Int,
                      /** Отпечаток предложения → готовый текст: идёт в book.json. */
                      val store: Map<Long, String>)

    internal fun mark(ctx: Context, plan: BookPreparationPlan, source: BookPreparation.Source,
             folder: File, cancel: LlmProviders.CloudCancellation, startedAt: Long,
             bookNames: Set<String> = emptySet(),
             progress: (stage: String, done: Int, all: Int) -> Unit): Result {
        val paragraphs = plan.paragraphs.filter { it.text.isNotBlank() }
        if (paragraphs.isEmpty()) return Result(0, 0, 0, emptyMap())
        val batches = batch(paragraphs.map { it.text })
        // «Сначала на телефоне»: словари ставят ударения и ё, облако — только арбитр спорных слов (без запроса с текстом).
        val dictionaryFirst = ctx.getSharedPreferences("book_preparation", 0).getBoolean(BookPreparation.LOCAL_FIRST, true) &&
            com.brahmadeo.supertonic.tts.utils.StressOptions.dictionaries(ctx)
        // Имена, которых нет в словарях (и фамилии персонажей книги, даже если они омонимичны словарным словам), —
        // один короткий облачный запрос на книгу («добор»), дальше по всей книге.
        val names = if (dictionaryFirst) {
            progress("Готовый текст: ударения имён", 0, paragraphs.size)
            BookNameStress.ask(ctx, paragraphs.map { it.text }, folder, source, cancel, bookNames)
        } else emptyMap()
        val store = HashMap<Long, String>(paragraphs.size * 4)
        var done = 0
        var sentences = 0
        var failed = 0
        for (batch in batches) {
            cancel.check()
            progress("Готовый текст", done, paragraphs.size)
            val pairs = try {
                val prepared = if (dictionaryFirst) local(ctx, batch, folder, source, cancel, names, bookNames) else prepare(batch, folder, source, cancel)
                // Та же проверка, что на чтении: слова, числа, кавычки и скобки на месте, авторские точки, запятые,
                // тире и многоточия не потеряны (модель может добавить, но не убрать), ударения есть.
                batch.zip(prepared).mapNotNull { (a, b) ->
                    val checked = PreparedTextValidator.validate(a, b) ?: return@mapNotNull null
                    if (BookFingerprint.letters(a) == BookFingerprint.letters(checked)) a to checked else null
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Облако недоступно (лимит, сеть): не пропускаем абзацы, а ставим подготовку на паузу.
                if (BookPreparation.outage(e)) throw BookPreparation.pauseOr(e)
                failed += batch.size
                emptyList()
            }
            for ((source, prepared) in pairs) for ((hash, value) in PreparedText.pairs(source, prepared)) {
                if (store.put(hash, value) == null) sentences++
            }
            done += batch.size
        }
        progress("Готовый текст", paragraphs.size, paragraphs.size)
        return Result(paragraphs.size, sentences, failed, store)
    }

    /** Пакеты не длиннее [CHARS]: одно и то же деление и при повторной подготовке, и при дозаписи. */
    private fun batch(texts: List<String>): List<List<String>> {
        val out = mutableListOf<List<String>>()
        var current = mutableListOf<String>()
        var size = 0
        for (t in texts) {
            if (current.isNotEmpty() && size + t.length > CHARS) { out += current; current = mutableListOf(); size = 0 }
            current += t; size += t.length
        }
        if (current.isNotEmpty()) out += current
        return out
    }

    /** Пакет «сначала словари» ([com.brahmadeo.supertonic.tts.llm.LlmPreparation.dictionaryFirst]); кэш отдельный от
     * облачной разметки. Сбой арбитра не останавливает книгу: спорные слова решает правило словарей. */
    private fun local(ctx: Context, batch: List<String>, folder: File, source: BookPreparation.Source,
                      cancel: LlmProviders.CloudCancellation, names: Map<String, String>,
                      bookNames: Set<String> = emptySet()): List<String> {
        val namesKey = names.toSortedMap().entries.joinToString("|") { "${it.key}=${it.value}" }
        val key = BookPreparationPlan.hash(("dict-text-v2\n${if (com.brahmadeo.supertonic.tts.ruaccent.RuAccent2.active(ctx)) "ra2-${com.brahmadeo.supertonic.tts.ruaccent.RuAccent2.choice(ctx)?.id}\n" else ""}${source.label}\n$namesKey\n" + batch.joinToString("\u0000")).toByteArray()).take(32)
        val cache = File(folder, "dtext.$key.json")
        if (cache.isFile) {
            val lines = runCatching { cache.readLines() }.getOrDefault(emptyList())
            if (lines.size == batch.size) return lines.also { source.answered(null) }
        }
        val prepared = com.brahmadeo.supertonic.tts.llm.LlmPreparation.dictionaryFirst(ctx, source.withThinking(false).config, batch,
            source.provider, bookNames = bookNames, onJudge = source::answered) { cancel.isCancelled }
            .map { BookNameStress.apply(it, names) }
        cancel.check()
        runCatching {
            val tmp = File(folder, "${cache.name}.tmp")
            tmp.writeText(prepared.joinToString("\n") { it.replace("\n", " ") })
            if (!tmp.renameTo(cache)) { tmp.copyTo(cache, overwrite = true); tmp.delete() }
        }
        return prepared
    }

    /** Кэш ответа по самому тексту пакета: та же книга и модель — ни одного лишнего запроса. */
    private fun prepare(batch: List<String>, folder: File, source: BookPreparation.Source,
                        cancel: LlmProviders.CloudCancellation): List<String> {
        val key = BookPreparationPlan.hash(("prep-text\n${source.label}\n" + batch.joinToString("\u0000")).toByteArray()).take(32)
        val cache = File(folder, "text.$key.json")
        if (cache.isFile) {
            val lines = runCatching { cache.readLines() }.getOrDefault(emptyList())
            if (lines.size == batch.size) return lines.also { source.answered(null) }
        }
        // Без размышления (как при чтении — решение пользователя) и с нормальным для подготовки книги сроком: срок
        // «быстрого» пути (8 с + 4 мс на знак) размышляющая модель не успевала, соединение рвалось («Socket closed»).
        val prepared = LlmProviders.cloud(source.withThinking(false).config, batch, source.gemini, provider = source.provider,
            slow = true, deadlineMs = 180_000L)
        cancel.check()
        source.answered()
        runCatching {
            val tmp = File(folder, "${cache.name}.tmp")
            tmp.writeText(prepared.joinToString("\n") { it.replace("\n", " ") })
            if (!tmp.renameTo(cache)) { tmp.copyTo(cache, overwrite = true); tmp.delete() }
        }
        return prepared
    }
}
