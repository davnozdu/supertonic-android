package com.brahmadeo.supertonic.tts.llm

import android.content.Context
import com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache
import java.util.concurrent.Executors

/** Reading ahead for a reader that hands over one sentence at a time (KOReader with audiobook.koplugin). The plugin
 * sends through SmartBookProvider («prepare») the text from the place being read on (up to «Упреждение», the same
 * limit as Moon+'s queue) and the exact sentences it will send. Their paragraphs are prepared in the background by the
 * same LLM chain as Moon+'s (stress with its check, ё, punctuation, numbers, voices) in bigger, slower batches (half the
 * requests); a paragraph the LLM cannot do (no connection, LLM off) is read by the dictionaries, its voices guessed on
 * the phone for the whole paragraph ([LocalSpeakers]: a sentence alone loses the reply it continues). Each sentence then gets
 * its audio made ahead into the RAM cache ([ReaderAudioAhead.submitPrepared]) with the voice and rate of the reader's
 * own requests: when it comes, it plays at once, and reading goes on through a dropped connection while the buffer
 * lasts. A sentence not ready yet is still read at once (dictionaries): no pause is ever added. Everything is in RAM
 * and only while the plugin reads aloud. */
object KoreaderAhead {
    internal val caller = Any()
    private const val KEEP = 200
    private class Prepared(val aligned: SentenceAlign.Aligned, val plan: List<VoiceRoleText>, val llm: Boolean, val generation: Long,
                           val at: Long = android.os.SystemClock.elapsedRealtime())
    /** A paragraph the LLM could not do is asked again after this long (a dropped connection is not for good). */
    private const val RETRY_MS = 120_000L
    /** By the paragraph as the plugin sent it, oldest first. */
    private val prepared = LinkedHashMap<String, Prepared>()
    private val pending = LinkedHashSet<String>()
    private data class Job(val paragraph: String, val id: Long?, val generation: Long)
    private val jobs = LinkedHashMap<String, Job>()
    private var draining = false
    private var wanted = emptySet<String>()
    /** Sentences the plugin will send, in order, whose audio is not made yet. */
    private val upcoming = LinkedHashSet<String>()
    /** Sentences whose audio was asked for ahead, until the plugin's list no longer has them. */
    private val submitted = LinkedHashSet<String>()
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "KoreaderAhead").apply { isDaemon = true } }
    /** Audio ahead is queued here, not behind [worker]'s wait for the LLM (up to minutes): a page turn starts it at once. */
    private val audio = Executors.newSingleThreadExecutor { Thread(it, "KoreaderAheadAudio").apply { isDaemon = true } }
    private val cyrillic = Regex("[А-Яа-яЁё]")
    private val speakers = LocalSpeakers()
    /** The reader app (its requests teach the voice and the rate the ahead audio must have to be found in the cache). */
    @Volatile var readerUid = -1
    @Volatile private var readerVoice: String? = null
    @Volatile private var readerRate = 0f

    /** Докачать буфер: вызывается на каждый файловый запрос читалки, а не только на перелистывание страницы. */
    fun pump(context: Context) {
        if (queueReader) return
        val ctx = context.applicationContext
        audio.execute { runCatching { feedAudio(ctx) } }
    }

    /** The reader's own synthesis request: ahead audio is made with the same voice and rate. */
    fun observe(voiceName: String?, rate: Float) { readerVoice = voiceName; readerRate = rate }

    /** The text from the place being read on, and the sentences the reader will send (in order). */
    fun prepare(context: Context, text: String, sentences: List<String>) {
        val ctx = context.applicationContext
        val limit = LlmSettings.aheadChars(ctx)
        val paragraphs = mutableListOf<String>()
        var total = 0
        for (p in text.split('\n').map { it.trim() }.filter { it.length in 2..6000 && cyrillic.containsMatchIn(it) }.distinct()) {
            if (total > 0 && total + p.length > limit) break
            paragraphs += p; total += p.length
        }
        val generation = SpeechPreparationCache.generation
        val llm = LlmPreparation.enabled(ctx)
        val keep = paragraphs.toSet()
        // Cancellation is per paragraph, not per page: completed overlapping work remains reusable.
        LlmPreparation.retainTexts(caller, keep)
        val todo = synchronized(this) {
            wanted = keep
            val stale = jobs.filterValues { it.generation != generation }.keys.toList()
            stale.forEach { jobs.remove(it); pending.remove(it) }
            val removedPending = pending.retainAll(keep)
            if (stale.isNotEmpty() || removedPending) (this as java.lang.Object).notifyAll()
            jobs.keys.retainAll(keep)
            upcoming.clear()
            var chars = 0
            for (s in sentences) {
                if (chars + s.length > limit || upcoming.size >= 400) break
                chars += s.length; upcoming += s
            }
            val gone = submitted.filter { it !in upcoming }
            submitted.removeAll(gone.toSet())
            if (gone.isNotEmpty()) audio.execute { ReaderAudioAhead.drop(gone) }
            val now = android.os.SystemClock.elapsedRealtime()
            paragraphs.filter { p ->
                val old = prepared[p]
                p !in pending && (old == null || old.generation != generation || (llm && !old.llm && now - old.at > RETRY_MS))
            }.also { pending += it }
        }
        val added = ArrayList<Job>(todo.size)
        for (p in todo) {
            val handle = if (llm) runCatching { LlmPreparation.submit(ctx, caller, p) }.getOrNull() else null
            if (llm && handle == null) {
                synchronized(this) { pending.remove(p); (this as java.lang.Object).notifyAll() }
            } else {
                added += Job(p, handle, generation)
            }
        }
        synchronized(this) {
            for (job in added) if (job.paragraph in wanted) jobs[job.paragraph] = job
        }
        LlmPreparation.retainTexts(caller, synchronized(this) { wanted })
        startDrain(ctx)
        pump(ctx)
    }

    /** One drain task, rather than one unbounded executor task per page. Cloud stays serial/batched; audio is separate. */
    private fun startDrain(ctx: Context) {
        synchronized(this) { if (draining || jobs.isEmpty()) return; draining = true }
        worker.execute {
            while (true) {
                val job = synchronized(this) {
                    jobs.values.firstOrNull() ?: run { draining = false; null }
                } ?: break
                val paragraph = job.paragraph
                fun current() = synchronized(this) {
                    jobs[paragraph] === job && paragraph in wanted && job.generation == SpeechPreparationCache.generation
                }
                try {
                    if (!current()) continue
                    val result = job.id?.let { LlmPreparation.prepareResult(ctx, paragraph, it, timeoutMs = 120_000,
                        resubmit = false, roleWaitMs = 20_000, stillWanted = ::current) }
                    if (!current()) continue
                    val aligned = result?.takeIf { !it.fallback }?.let { SentenceAlign.Aligned(paragraph, it.text) }
                    val good = aligned != null && aligned.matchedShare >= 0.7
                    val value = if (good) Prepared(aligned!!, result!!.voicePlan, true, job.generation)
                        else Prepared(SentenceAlign.Aligned(paragraph, paragraph), localVoices(ctx, paragraph), false, job.generation)
                    synchronized(this) { if (current()) store(paragraph, value) }
                    pump(ctx)
                } catch (_: Exception) {
                } finally {
                    synchronized(this) {
                        if (jobs[paragraph] === job) { jobs.remove(paragraph); pending.remove(paragraph) }
                        // Waiters of [awaitParagraph]: the paragraph is ready (or gone).
                        (this as java.lang.Object).notifyAll()
                    }
                }
            }
        }
    }

    /** Ready paragraph is also used by queue pre-synthesis; never request the same sentence from the cloud again. */
    internal fun readySentence(text: String): PreparedSpeechText? = find(text)
    internal fun hasParagraph(text: String): Boolean = synchronized(this) {
        wanted.any { text.trim().length > 1 && text.trim() in it }
    }
    internal fun hasPendingParagraph(text: String): Boolean = synchronized(this) {
        pending.any { text.trim().length > 1 && text.trim() in it }
    }

    /** Waits (asleep, woken when a paragraph finishes) for the prepared [text] while its paragraph is still being
     * prepared; null when it is not pending, [maxMs] passed or [obsolete]. Replaces a 100 ms polling loop. */
    internal fun awaitParagraph(text: String, maxMs: Long, obsolete: () -> Boolean): PreparedSpeechText? {
        val until = android.os.SystemClock.elapsedRealtime() + maxMs
        while (true) {
            find(text)?.let { return it }
            if (obsolete()) return null
            synchronized(this) {
                if (!pending.any { text.trim().length > 1 && text.trim() in it }) return find(text)
                val left = until - android.os.SystemClock.elapsedRealtime()
                if (left <= 0L) return null
                (this as java.lang.Object).wait(minOf(left, 1000L))
            }
        }
    }

    /** Voices of a paragraph read without the LLM, guessed for the whole paragraph. A prepared book being read keeps its
     * own reply marking (the reader's sentences find it), so nothing is guessed then. */
    private fun localVoices(ctx: Context, paragraph: String): List<VoiceRoleText> {
        if (!LlmSettings.multiVoiceEnabled(ctx) || !com.brahmadeo.supertonic.tts.utils.AssetManager.isRussianModel(ctx)) return emptyList()
        if (com.brahmadeo.supertonic.tts.books.BookMatcher.recognised.value != null) return emptyList()
        return runCatching { speakers.plan(paragraph) }.getOrDefault(emptyList())
    }

    private fun store(paragraph: String, p: Prepared) = synchronized(this) {
        prepared.remove(paragraph)
        prepared[paragraph] = p
        while (prepared.size > KEEP) prepared.remove(prepared.keys.first())
    }

    /** Audio ahead for the upcoming sentences in order, as far as their paragraphs are ready. */
    /** The reader plays through the engine queue (sentence ids «q:»): its queued sentences get their audio early by
     * ReaderAudioAhead with the exact voice and rate of the request. Audio made here from the pages would be a
     * second synthesis of the same sentences on the same model, and it did not match the queue's keys. */
    @Volatile var queueReader = false

    private fun feedAudio(ctx: Context) {
        if (queueReader) return
        if (readerRate <= 0f) return // no request of the reader seen yet: its voice and rate are unknown
        while (true) {
            val next = synchronized(this) { upcoming.firstOrNull() } ?: return
            val ready = find(next)
            if (ready == null) {
                // Its paragraph is still with the LLM: keep the order. Found nowhere with nothing pending (a sentence over
                // a page break): it is made on demand, the rest goes on.
                if (synchronized(this) { pending.isNotEmpty() }) return
                synchronized(this) { upcoming.remove(next) }
                continue
            }
            // Голоса персонажей ещё не пришли: не тратим синтез на авторский вариант — эта же фраза потом
            // считалась бы заново с ролями. Подготовка абзаца уже ждёт роли, так что при следующей попытке они будут.
            if (com.brahmadeo.supertonic.tts.llm.LlmSettings.multiVoiceEnabled(ctx) && ready.voicePlan.isEmpty()) return
            synchronized(this) { upcoming.remove(next); submitted += next; while (submitted.size > 600) submitted.remove(submitted.first()) }
            runCatching { ReaderAudioAhead.submitPrepared(ctx, next, ready, readerVoice, readerRate) }
        }
    }

    private fun find(text: String): PreparedSpeechText? {
        val generation = SpeechPreparationCache.generation
        val candidates = synchronized(this) { prepared.values.filter { it.generation == generation }.reversed() }
        val words = SentenceAlign.tokens(text).map { it.bare }
        if (words.isEmpty()) return null
        var match: PreparedSpeechText? = null
        for (p in candidates) {
            val cut = p.aligned.cut(text, words) ?: continue
            if (cut.text.isBlank()) continue
            val hit = PreparedSpeechText(cut.text, p.llm, SentenceAlign.clipPlan(p.aligned.prepared, p.plan, cut))
            if (match != null && match != hit) return null
            match = hit
        }
        return match
    }

    /** The prepared form of a sentence the reader sends now (its audio was not made ahead): by the LLM, or by the
     * dictionaries with the voices guessed for its whole paragraph. Null: read as before (one sentence alone). */
    internal fun sentence(ctx: Context, text: String): PreparedSpeechText? =
        find(text)?.takeIf { it.llmProcessed || it.voicePlan.isNotEmpty() } ?: pendingSentence(ctx, text)

    /** A sentence whose paragraph is still with the LLM: read now by the dictionaries (voices guessed for its paragraph)
     * instead of a request of its own for the same words and a wait of up to 1.5 s for it. */
    private fun pendingSentence(ctx: Context, text: String): PreparedSpeechText? {
        val raw = text.trim()
        if (raw.length <= 1) return null
        val paragraph = synchronized(this) { pending.filter { raw in it }.singleOrNull() } ?: return null
        val aligned = SentenceAlign.Aligned(paragraph, paragraph)
        val cut = aligned.cut(text)?.takeIf { it.text.isNotBlank() } ?: return null
        val plan = if (LlmSettings.multiVoiceEnabled(ctx) && com.brahmadeo.supertonic.tts.utils.AssetManager.isRussianModel(ctx) &&
            com.brahmadeo.supertonic.tts.books.BookMatcher.recognised.value == null)
            runCatching { LocalSpeakers().plan(paragraph) }.getOrDefault(emptyList()) else emptyList()
        return PreparedSpeechText(cut.text, false, SentenceAlign.clipPlan(paragraph, plan, cut))
    }
}
