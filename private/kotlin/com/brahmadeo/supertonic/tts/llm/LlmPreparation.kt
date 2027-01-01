package com.brahmadeo.supertonic.tts.llm

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private typealias RoleRequest = (String, List<String>, String) -> List<List<VoiceRoleText>?>

/** Background preparation of text already submitted by any Android TTS client. */
object LlmPreparation {
    data class Result(val text: String, val provider: String, val elapsedMs: Long, val fallback: Boolean, val reason: String? = null, val voicePlan: List<VoiceRoleText> = emptyList(), val rolesReady: Boolean = false, val roleProvider: String? = null)
    private data class Entry(val id: Long, val caller: Any, val text: String, val input: String, val epoch: Long,
        val book: com.brahmadeo.supertonic.tts.books.BookMatcher.Position? = null,
        val future: CompletableFuture<Result> = CompletableFuture(), var processing: Boolean = false, var claimed: Boolean = false, @Volatile var cancelled: Boolean = false, @Volatile var textReady: Result? = null)
    private val lock = Any()
    private val entries = linkedMapOf<Long, Entry>()
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "LLM-preparation").apply { isDaemon = true } }
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "LLM-idle").apply { isDaemon = true } }
    private val running = AtomicBoolean(false)
    private val idleQueued = AtomicBoolean(false)
    private var nextId = 0L
    @Volatile private var context: Context? = null
    @Volatile private var epoch = 0L
    @Volatile private var activeBatch: List<Entry> = emptyList()
    private val cooldown = mutableMapOf<String, Long>() // Only the worker accesses this.
    private val appCaller = Any()
    private val preparedCache = LlmTextCache<LlmConfig>()
    private val playedResults = LlmResultCache<Result> { input, result -> input.length + result.text.length }
    private val roleContext = VoiceRoleContext()
    private data class RoleKey(val config: LlmConfig, val preceding: String, val texts: List<String>, val book: String? = null)
    private data class RoleCached(val routing: VoiceRoleRouting.Result, val time: Long)
    private val roleCache = linkedMapOf<RoleKey, RoleCached>()
    private val roleCooldown = mutableMapOf<String, Long>()
    private var roleCacheChars = 0
    private var ambiguousLocalYo: Set<String> = setOf("все","узнает","берет")
    private val russianNumbers = com.brahmadeo.supertonic.tts.utils.RussianNumberNormalizer()
    @Synchronized fun initialize(ctx: Context) {
        if (context != null) return
        context = ctx.applicationContext
        ambiguousLocalYo=runCatching { ctx.assets.open("tera_ambiguous_yo.txt").bufferedReader().use { it.readLines().toSet() } }.getOrDefault(ambiguousLocalYo)
        // One idle check queued at a time: a worker stuck in a model call must not collect them every 15 s.
        timer.scheduleWithFixedDelay({ context?.let { ctx -> if (idleQueued.compareAndSet(false, true))
            executor.execute { idleQueued.set(false); LlmProviders.unloadIfIdle(ctx) } } }, 15, 15, TimeUnit.SECONDS)
    }
    fun enabled(ctx: Context) = LlmSettings.enabled(ctx)
    fun settingsChanged() {
        synchronized(lock) { epoch++; entries.values.forEach { it.cancelled = true; it.future.cancel(false) }; entries.clear() }
        preparedCache.clear()
        playedResults.clear()
        roleContext.clear()
        forgetNames()
        synchronized(roleCache) { roleCache.clear(); roleCacheChars = 0 }
        LlmProviders.cancelActive()
        executor.execute { cooldown.clear(); roleCooldown.clear(); LlmProviders.unload() }
    }
    /** Names met in one book must not decide another ("Семёна взошли"). Android TTS gives no book id, so the
     * boundary is the client: another reader connection, or new text started in the app ([newAppText]). */
    @Volatile private var lastCaller: Any? = null
    private fun forgetNames() { com.brahmadeo.supertonic.tts.utils.RussianNames.forget(); NameStress.clear() }
    private fun newReader(caller: Any) { if (caller != appCaller && lastCaller != caller) { lastCaller = caller; forgetNames() } }
    fun newAppText() { lastCaller = appCaller; forgetNames() }
    fun submit(ctx: Context, caller: Any, text: String, flush: Boolean = false): Long? {
        if (flush) cancel(caller)
        initialize(ctx)
        if (text.length > 6000 || !enabled(ctx) || text.isBlank() || !text.any { it in 'А'..'я' || it == 'ё' || it == 'Ё' }) return null
        val input = com.brahmadeo.supertonic.tts.utils.LexiconManager.apply(text)
        newReader(caller)
        // Prepared book and section of THIS text (readers queue ahead): its characters go into the role request.
        val book = if (LlmSettings.multiVoiceEnabled(ctx)) com.brahmadeo.supertonic.tts.books.BookMatcher.feed(ctx, caller, text) else null
        val seenEpoch = epoch
        // Готовый текст книги: очередь не нужна вовсе — ни запроса, ни ожидания, ни проверки ударений облаком.
        val prepared = preparedResult(ctx, text, book)
        val reused = prepared ?: playedResults.get(input)
        val id = synchronized(lock) {
            // Bound copied text, even if a reader submits an entire book.
            while (entries.isNotEmpty() && (entries.size >= 512 || entries.values.sumOf { it.text.length } + text.length > 192_000)) {
                val victim = entries.values.firstOrNull { it.future.isDone || (!it.claimed && !it.processing) } ?: return null
                entries.remove(victim.id); victim.future.cancel(false)
            }
            val entry = Entry(++nextId, caller, text, input, epoch, book)
            // Settings changed between the cache read and here: the reused result is of the old configuration.
            if (reused != null && seenEpoch == epoch) { entry.textReady = reused; entry.future.complete(reused) }
            entries[entry.id] = entry
            entry.id
        }
        if (reused != null && seenEpoch == epoch) {
            // Keep role continuity for the next paragraph, as the worker would.
            roleContext.append(caller, listOf(if (reused.voicePlan.isEmpty()) reused.text else reused.voicePlan.joinToString("") { "[${it.role.name}]${it.text}" }))
            val what = if (reused.provider == "книга") "Готовый текст книги (очередь)" else "Reused played preparation"
            com.brahmadeo.supertonic.tts.utils.DiagLog.i("LlmPreparation", "$what chars=${text.length} provider=${reused.provider} roles=${reused.rolesReady} source=${SpeechTextTrace.fingerprint(text)}")
            return id
        }
        timer.schedule({ startWorker() }, 120, TimeUnit.MILLISECONDS)
        return id
    }
    /** Consume the latest result, not the immutable future completed before cloud recovery. */
    fun takeForPlayback(text: String): Result? = synchronized(lock) {
        val entry = entries.values.firstOrNull { it.text == text && !it.cancelled } ?: return@synchronized null
        val latest = entry.textReady ?: return@synchronized null
        if (!entry.future.isDone && !latest.rolesReady) return@synchronized null
        entries.remove(entry.id)
        remember(entry, latest)
        latest
    }
    /** Only complete LLM results: a dictionary fallback or pending roles must be retried later. */
    private fun remember(entry: Entry, result: Result) {
        val ctx = context ?: return
        if (result.fallback || !(result.rolesReady || !LlmSettings.multiVoiceEnabled(ctx))) return
        // Under the lock: settingsChanged() bumps the epoch under it before clearing, so a result of the old
        // settings is either cleared afterwards or not stored at all.
        synchronized(lock) { if (entry.epoch == epoch && !entry.cancelled) playedResults.put(entry.input, result) }
    }
    fun consumed(text: String) { synchronized(lock) {
        entries.values.firstOrNull { it.text == text }?.let {
            entries.remove(it.id); it.cancelled = true; it.future.cancel(false)
        }
    } }
    private fun release(entry: Entry) { synchronized(lock) {
        if (entries[entry.id] === entry) entries.remove(entry.id)
        if (!entry.future.isDone) { entry.cancelled = true; entry.future.cancel(false) }
    } }
    fun rejected(id: Long?) { synchronized(lock) { entries.remove(id)?.future?.cancel(false) } }
    /** Retire only paragraphs outside a reader's rolling window; keep overlapping context and other callers. */
    fun retainTexts(caller: Any, wanted: Set<String>) = synchronized(lock) {
        entries.values.filter { it.caller === caller && it.text !in wanted }.toList().forEach {
            entries.remove(it.id); it.cancelled = true; it.future.cancel(false)
        }
        activeBatch.filter { it.caller === caller && it.text !in wanted }.forEach {
            it.cancelled = true; it.future.cancel(false)
        }
    }
    private fun cancelLocked(caller: Any, clearContext: Boolean = true) {
        if (clearContext) roleContext.clear(caller)
        val keys = entries.values.filter { it.caller == caller }.map { it.id }
        keys.forEach { entries.remove(it)?.let { entry -> entry.cancelled = true; entry.future.cancel(false) } }
        // prepare() may already have removed a timed-out claimed entry.
        activeBatch.filter { it.caller == caller }.forEach { it.cancelled = true; it.future.cancel(false) }
    }
    fun cancel(caller: Any, clearContext: Boolean = true) {
        synchronized(lock) { cancelLocked(caller, clearContext) }
        val batch = activeBatch
        if (batch.any { it.caller == caller } && batch.all { it.future.isDone }) LlmProviders.cancelActive()
    }
    fun prefetch(ctx: Context, texts: List<String>): List<Long?> = texts.map { submit(ctx, appCaller, it) }
    fun cancelApp() = cancel(appCaller)
    fun pauseApp() = cancel(appCaller, clearContext = false)
    fun prepare(ctx: Context, text: String, id: Long? = null, timeoutMs: Long = 1500): String = prepareResult(ctx,text,id,timeoutMs).text
    private val readerStyle = ReaderQueueStyle()
    /** Texts of readers that hand over one sentence at a time, read at once by the dictionaries (bounded), with the
     * voice parts guessed on the phone ([LocalSpeakers]): no LLM, so no pause before the sentence. */
    private val directTexts = LinkedHashMap<String, List<VoiceRoleText>>()
    private val localSpeakers = LocalSpeakers()
    /** The last words a one-at-a-time reader sent: the context of the first words of its next text («Разметка реплик»). */
    private val readerRequestContext = ReaderRequestContext()
    fun clearReaderHistory(uid: Int) = readerRequestContext.clear(uid)
    const val DIRECT_KEY = "reader_direct_offline"
    /** [uid] sends one sentence at a time, each with QUEUE_FLUSH (Readest). */
    fun oneAtATime(uid: Int): Boolean = readerStyle.oneAtATime(uid)
    /** Records how app [uid] queues text; true when the text should not wait for the LLM («Не ждать LLM в читалках
     * без очереди», on by default): the app sends one utterance at a time, so nothing can be prepared ahead. */
    fun directReader(ctx: Context, caller: Any, uid: Int, text: String, flush: Boolean): Boolean {
        val before = readerRequestContext.record(uid, text)
        readerStyle.record(uid, flush)
        val roles = LlmSettings.multiVoiceEnabled(ctx) && com.brahmadeo.supertonic.tts.utils.AssetManager.isRussianModel(ctx)
        val direct = ctx.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE).getBoolean(DIRECT_KEY, true)
        if (!direct || !readerStyle.oneAtATime(uid)) {
            // Not recognised yet (the first sentences): still follow the dialogue, so a reply begun with a dash
            // keeps its speaker once the app is recognised. Apps that queue ahead (Moon+) use the LLM instead.
            if (direct && roles && !readerStyle.queues(uid)) {
                runCatching { synchronized(localSpeakers) { localSpeakers.plan(text) } }
            }
            return false
        }
        val plan = if (roles) runCatching {
            // The prepared book (if this text belongs to one): its characters and voices, its first-person choice.
            val position = com.brahmadeo.supertonic.tts.books.BookMatcher.feed(ctx, caller, text)
            val book = com.brahmadeo.supertonic.tts.books.BookVoices.context(ctx, position)
            val replies = position?.let { com.brahmadeo.supertonic.tts.books.BookLibrary.replies(ctx, it.book) }
            if (replies != null && replies.size > 0) {
                // «Разметка реплик»: every word's voice from the book; nothing found = narration, the author's.
                val marked = replies.resolve(text, before) { role, who -> book?.voiceOf(role, who) }
                com.brahmadeo.supertonic.tts.utils.DiagLog.i("MultiVoice", "Book replies found=${marked != null}")
                marked ?: listOf(VoiceRoleText(text, VoiceRole.AUTHOR, voice = book?.voiceOf(VoiceRole.AUTHOR, null)))
            } else {
                val cast = book?.cast?.characters.orEmpty().map { LocalSpeakers.Person(it.id, it.gender, it.forms + it.name) }
                synchronized(localSpeakers) { localSpeakers.plan(text, cast, book?.firstPerson ?: LlmSettings.firstPerson(ctx)) }
                    .map { part -> part.copy(voice = book?.voiceOf(part.role, part.character)) }
            }
        }.getOrElse { emptyList() } else emptyList()
        // Diagnostics (verbose only, no book text): the code points the line starts with and the roles found.
        com.brahmadeo.supertonic.tts.utils.DiagLog.i("MultiVoice", "Local roles lead=${text.take(2).map { "U+%04X".format(it.code) }} " +
            "roles=${plan.map { it.role.name.first().toString() + (it.character?.let { c -> ":$c" } ?: "") + "/" + it.text.length }} book=${plan.firstOrNull()?.voice != null}")
        synchronized(directTexts) { directTexts[text] = plan; while (directTexts.size > 32) directTexts.remove(directTexts.keys.first()) }
        return true
    }
    /** [resubmit]: false — an [id] no longer queued (evicted, cancelled) gives the dictionary result at once instead of a
     * new request (KoreaderAhead: the paragraph is not wanted any more). */
    fun prepareResult(ctx: Context, text: String, id: Long? = null, timeoutMs: Long = 1500, retainForPlayback: Boolean = false,
                      resubmit: Boolean = true, roleWaitMs: Long = -1L, stillWanted: (() -> Boolean)? = null): Result {
        synchronized(directTexts) { if (text in directTexts) directTexts.remove(text) else null }?.let { plan ->
            com.brahmadeo.supertonic.tts.utils.DiagLog.i("LlmPreparation", "Reader without a queue: dictionaries, no LLM wait chars=${text.length} voices=${plan.size}")
            return Result(text, "словарь", 0, true, "Читалка без очереди", voicePlan = plan, rolesReady = plan.isNotEmpty(), roleProvider = "local")
        }
        // Книга подготовлена целиком: текст с ударениями, ё и пунктуацией уже в файле, голоса — в разметке реплик.
        // Тогда нейросеть не нужна вовсе: ни запроса, ни ожидания.
        preparedResult(ctx, text)?.let { return it }
        if (!enabled(ctx)) return Result(text,"автономно",0,true)
        initialize(ctx)
        val entry = synchronized(lock) {
            (if (id != null) entries[id] else entries.values.firstOrNull { it.text == text && !it.claimed }
                ?: entries.values.firstOrNull { it.text == text })?.also { it.claimed = true }
        } ?: (if (id != null && !resubmit) null else submit(ctx, appCaller, text)?.let { token -> synchronized(lock) { entries[token]?.also { it.claimed = true } } })
        if (entry == null) return Result(text,"словарь",0,true,"Текст не принят в очередь LLM")
        startWorker()
        return try {
            val completed = if (stillWanted == null) entry.future.get(timeoutMs, TimeUnit.MILLISECONDS)
                else ReaderFutureWait.await(entry.future, timeoutMs, stillWanted)
            val result = entry.textReady ?: completed
            remember(entry, result)
            com.brahmadeo.supertonic.tts.utils.DiagLog.i("LlmPreparation", "Delivered chars=${text.length}, provider=${result.provider}, fallback=${result.fallback}, preparationMs=${result.elapsedMs}")
            com.brahmadeo.supertonic.tts.utils.DiagLog.i("LlmPreparation", "Text trace source=${SpeechTextTrace.fingerprint(text)} prepared=${SpeechTextTrace.fingerprint(result.text)} provider=${result.provider} fallback=${result.fallback}")
            if (!retainForPlayback) release(entry)
            result
        } catch (_: Exception) {
            if (stillWanted != null && !stillWanted()) {
                release(entry)
                return Result(text, "словарь", 0, true, "Текст покинул окно чтения")
            }
            entry.textReady?.takeIf { !entry.cancelled && !entry.future.isCancelled }?.let { ready ->
                // Голоса персонажей приходят на доли секунды позже текста. Если сразу отдать авторский голос, звук
                // посчитается ещё раз, когда роли доедут (второй раз — уже с ролями), и синтез идёт вдвое дольше.
                // Один раз ждём роли до секунды: первая, упреждающая копия станет правильной, а вторая возьмётся из кэша.
                var it = ready
                // Впрок (roleWaitMs >= 0) ждём роли долго — время есть. В обычном запросе — только один раз на фразу,
                // чтобы повторные копии не спотыкались на секунду.
                val waitMs = if (roleWaitMs >= 0L) roleWaitMs else if (roleWaitFirstSight(ctx, text)) 1_000L else 0L
                if (!it.rolesReady && waitMs > 0 && LlmSettings.multiVoiceEnabled(ctx)) {
                    val deadline = System.currentTimeMillis() + waitMs
                    while (System.currentTimeMillis() < deadline && !entry.cancelled && (stillWanted?.invoke() != false)) {
                        val now = entry.textReady
                        if (now != null && now.rolesReady) { it = now; break }
                        try { Thread.sleep(40) } catch (_: InterruptedException) { break }
                    }
                }
                Log.i("MultiVoice","Roles pending; delivering validated LLM text with author voice chars=${it.text.length} roles=${it.rolesReady}")
                if (!retainForPlayback) release(entry)
                return it
            }
            if (!retainForPlayback) release(entry)
            Log.w("LlmPreparation", "Preparation not ready within ${timeoutMs}ms; dictionary fallback chars=${text.length}")
            // Keep the future even if it completed just after get() timed out:
            // the background waiter can still consume the validated result.
            Result(text,"словарь",timeoutMs,true,"LLM не успела ответить")
        }
    }
    /** Готовый текст книги (PreparedText): ударения, ё и пунктуация посчитаны заранее при подготовке. Возвращает
     * null, если книга не узнана, файла нет или хотя бы одно предложение не совпало по буквам — тогда обычный путь. */
    /** Только готовый текст книги, без очереди и без облака: дёшево и можно спрашивать на каждом куске. */
    fun preparedOnly(ctx: Context, text: String, readerUid: Int? = null): Result? =
        preparedResult(ctx, text, before = readerUid?.let { readerRequestContext.take(it, text) }.orEmpty())

    private fun preparedResult(ctx: Context, text: String, known: com.brahmadeo.supertonic.tts.books.BookMatcher.Position? = null, before: List<String> = emptyList()): Result? {
        if (text.length > 6000 || !text.any { it in 'А'..'я' || it == 'ё' || it == 'Ё' }) return null
        val started = SystemClock.elapsedRealtime()
        var position = known ?: com.brahmadeo.supertonic.tts.books.BookMatcher.recognised.value
        var pkg = position?.let { runCatching { com.brahmadeo.supertonic.tts.books.BookLibrary.get(ctx, it.book) }.getOrNull() }
        var ready = pkg?.let { com.brahmadeo.supertonic.tts.books.PreparedText.prepare(it.prepared, text) }
        if (ready == null) {
            // Узнать книгу по отпечаткам короткий кусок читалки не может: в отпечаток идут первые 48 букв предложения,
            // а в короткой реплике их меньше. Тогда ищем текст в готовых текстах последних книг и берём ответ, только
            // если он ровно один — иначе непонятно, чья это книга, и фрагмент идёт обычным путём.
            val found = runCatching {
                com.brahmadeo.supertonic.tts.books.BookLibrary.list(ctx).take(4).mapNotNull { entry ->
                    val p = com.brahmadeo.supertonic.tts.books.BookLibrary.get(ctx, entry.id) ?: return@mapNotNull null
                    val r = com.brahmadeo.supertonic.tts.books.PreparedText.prepare(p.prepared, text) ?: return@mapNotNull null
                    Triple(entry, p, r)
                }
            }.getOrNull().orEmpty()
            val only = found.singleOrNull()
            if (only == null) {
                com.brahmadeo.supertonic.tts.utils.DiagLog.i("LlmPreparation",
                    "Готовый текст: книга не узнана chars=${text.length} найдено=${found.size}")
                return null
            }
            position = com.brahmadeo.supertonic.tts.books.BookMatcher.Position(only.first.id, only.second.sections.firstOrNull()?.id.orEmpty())
            pkg = only.second
            ready = only.third
            com.brahmadeo.supertonic.tts.utils.DiagLog.i("LlmPreparation",
                "Готовый текст: книга найдена по тексту book=${only.first.id} chars=${text.length}")
        }
        val start: com.brahmadeo.supertonic.tts.books.BookMatcher.Position = position!!
        val book = runCatching { com.brahmadeo.supertonic.tts.books.BookVoices.context(ctx, start) }.getOrNull()
        // The synthesis receives the prepared spelling, including stress marks and ё. Its plan must cover those
        // exact characters too; a plan over the incoming spelling is rejected by VoiceRolePlan.safe as a whole.
        val spoken = ready ?: return null
        val indexedPlan = if (book != null && LlmSettings.multiVoiceEnabled(ctx))
            pkg?.replies?.resolve(spoken, before) { role, who -> book.voiceOf(role, who) } else null
        var plan = indexedPlan ?: if (book != null && LlmSettings.multiVoiceEnabled(ctx))
            runCatching { bookRoles(ctx, book, listOf(spoken), before.joinToString(" "))?.firstOrNull() }.getOrNull()
        else null
        // Короткие куски читалки присылают без контекста: окна в 4 слова у начала куска не находятся, и вся реплика
        // осталась бы за автором. Локальные правила (тире, ремарки, очерёдность) закрывают такие места — без сети.
        if (indexedPlan == null && book != null && LlmSettings.multiVoiceEnabled(ctx) && plan.orEmpty().all { it.role == com.brahmadeo.supertonic.tts.llm.VoiceRole.AUTHOR }) {
            val local = runCatching {
                // Один экземпляр на всё чтение: очерёдность реплик (кто говорил в прошлом куске) важна для выбора.
                // Повествование от первого лица («я вошёл») читает рассказчик, а «— сказал я» — тоже он, а не персонаж.
                synchronized(localSpeakers) {
                    localSpeakers.plan(spoken,
                        book.cast.characters.map { com.brahmadeo.supertonic.tts.llm.LocalSpeakers.Person(it.id, it.gender, it.forms) },
                        firstPerson = com.brahmadeo.supertonic.tts.books.BookVoices.firstPerson(ctx, start.book)
                            ?: LlmSettings.firstPerson(ctx))
                }
            }.getOrNull()
            plan = com.brahmadeo.supertonic.tts.books.prepare.RoleMerge.merge(plan, local)
        }
        com.brahmadeo.supertonic.tts.utils.DiagLog.i("LlmPreparation",
            "Готовый текст книги: LLM не нужна chars=${text.length} book=${start.book} roles=${plan?.joinToString { it.role.name }}")
        val result = Result(spoken, "книга", SystemClock.elapsedRealtime() - started, false, "Готовый текст книги",
            voicePlan = plan.orEmpty(), rolesReady = plan != null, roleProvider = if (plan != null) "book" else null)
        // Если фрагмент уже стоит в очереди (её успели поставить до того, как книга была узнана), закрываем его
        // здесь же: иначе рабочий поток отправит тот же текст в облако и заплатит за это временем.
        synchronized(lock) {
            for (entry in entries.values) {
                if (entry.text != text || entry.processing) continue
                entry.textReady = result
                if (!entry.future.isDone) entry.future.complete(result)
            }
        }
        return result
    }

    /** Первое появление текста за последние 3 с: только тогда ждём роли, иначе упреждающая копия задерживала бы звук. */
    private val roleWaitSeen = HashMap<String, Long>()
    private fun roleWaitFirstSight(ctx: Context, text: String): Boolean {
        val now = System.currentTimeMillis()
        synchronized(roleWaitSeen) {
            if (roleWaitSeen.size > 64) roleWaitSeen.entries.removeAll { now - it.value > 60_000L }
            val last = roleWaitSeen[text]
            roleWaitSeen[text] = now
            return last == null || now - last > 3_000L
        }
    }

    /** Diagnostics (StressProbe): validated LLM text per source, before names, offline fill and arbitration. */
    @Volatile internal var probeRaw: MutableMap<String, String>? = null
    private val verifyPool = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "LLM-stress-check").apply { isDaemon = true } }
    /** [StressCheck]: RUAccent's dictionary and Silero Stress mark the batch; their disagreements and RUAccent's
     * homographs go to the LLM judge ([judge]: "local" = Gemma, otherwise the cloud provider). Returns the checked
     * texts and Silero's opinions (reused to fill unmarked words, so Silero runs once per batch). On a failed judge
     * the no-judge rule decides; on any other failure the LLM's own marks stay. */
    private fun stressVote(ctx: Context, c: LlmConfig, outputs: List<String>, sources: List<String>, judge: String,
                           bookNames: Set<String> = emptySet(), onJudge: ((String) -> Unit)? = null,
                           stopped: () -> Boolean): Pair<List<String>, List<String>?> = try {
        val started = SystemClock.elapsedRealtime()
        val silero = outputs.map { com.brahmadeo.supertonic.tts.local.RussianStressVote.silero(ctx, it) }
        val offlineMs = SystemClock.elapsedRealtime() - started
        val plan = com.brahmadeo.supertonic.tts.local.RussianStressVote.plan(ctx, outputs, silero, sources, cloud = judge != "local", bookNames = bookNames)
        val asked = plan.disputes.take(StressCheck.MAX_JUDGED)
        // Local Gemma does not judge: on the hard probe set it answered few disputes, mostly wrongly (59/71 against 61/71
        // for the dictionaries' rule), and it cost 1-3 s per paragraph. The no-judge rule decides (choices = null).
        var actualJudge: String? = null
        val choices: List<Int?>? = if (asked.isEmpty()) emptyList() else if (judge == "local" || !com.brahmadeo.supertonic.tts.utils.StressOptions.arbiter(ctx)) null else try {
            val first = StressCheck.items(asked, secondFirst = false)
            val second = StressCheck.items(asked, secondFirst = true)
            val (a, b) = if (judge == "local") {
                // One Gemma at a time: the two orders run one after the other.
                LlmProviders.verifyStressLocal(ctx, c, first, stopped) to LlmProviders.verifyStressLocal(ctx, c, second, stopped)
            } else {
                // The same provider judges by default: on «Идиот» ch. 1 it scored 34-36/42 key words against 33/42 for
                // a Gemini judge (hard set 63/71 both), and it needs no second key or extra requests to another service.
                val hasGemini = c.geminiKey.isNotBlank() && c.geminiModel.isNotBlank()
                val hasOllama = c.ollamaModel.isNotBlank()
                val judgeGemini = when (LlmProviders.verifierOverride) {
                    "GEMINI" -> hasGemini
                    "OLLAMA" -> !hasOllama
                    else -> judge == "gemini"
                }
                val judgeProvider = if (LlmProviders.verifierOverride in listOf("GEMINI", "OLLAMA")) { if (judgeGemini) "gemini" else "ollama" } else judge
                val reversed = verifyPool.submit<List<Int?>> { LlmProviders.verifyStress(c, second, judgeGemini, stopped, judgeProvider) }
                try {
                    (LlmProviders.verifyStress(c, first, judgeGemini, stopped, judgeProvider) to
                        reversed.get(30, TimeUnit.SECONDS)).also { actualJudge = judgeProvider }
                } finally { reversed.cancel(true) }
            }
            val n = plan.disputes.size
            List(2 * n) { i -> if (i < n) a.getOrNull(i) else b.getOrNull(i - n) }
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException || stopped()) throw e
            Log.w("LlmPreparation", "Stress judge failed: ${e.javaClass.simpleName}: ${e.message}; dictionaries decide"); null
        }
        val checked = StressCheck.resolve(plan, choices, com.brahmadeo.supertonic.tts.local.RussianStressVote.tie(ctx))
        if (choices?.any { it != null } == true) actualJudge?.let { onJudge?.invoke(it) }
        Log.i("LlmPreparation", "Stress vote judge=${if (asked.isEmpty()) "-" else if (judge == "local") "gemma" else if (choices == null) "off" else LlmProviders.lastVerifier} agreed=${plan.agreed} single=${plan.single} llmOnly=${plan.llmOnly} disputes=${plan.disputes.size} asked=${asked.size} secondChosen=${StressCheck.lastSecondChosen} tieBreaks=${StressCheck.lastTieBreaks} offlineMs=$offlineMs ms=${SystemClock.elapsedRealtime() - started}")
        checked to silero
    } catch (e: Exception) {
        if (e is java.util.concurrent.CancellationException) throw e
        Log.w("LlmPreparation", "Stress vote skipped: ${e.javaClass.simpleName}: ${e.message}")
        outputs to null
    }
    private val wordPattern = Regex("[+А-Яа-яЁё\u0301]+")
    /**
     * Готовый текст книги «сначала словари» (подготовка книги, [com.brahmadeo.supertonic.tts.books.prepare.PreparedMarking]):
     * та же цепочка, что при чтении локальной Gemma, но без запроса с текстом: имена из словаря имён, ё из Silero,
     * ударения ставят RUAccent и Silero, их расхождения и омографы решает облачный арбитр [judge] (короткие запросы
     * только по спорным словам), слова, которых не отметил никто, дописывает Silero. Замер на «Седьмой жертве»:
     * облако в готовом тексте меняло пунктуацию в 1 предложении из 463 — его работа здесь только ударения и ё.
     * Числа и знаки не трогаются: буквы на выходе те же, что на входе.
     */
    internal fun dictionaryFirst(ctx: Context, c: LlmConfig, texts: List<String>, judge: String,
                                 bookNames: Set<String> = emptySet(), onJudge: ((String) -> Unit)? = null,
                                 stopped: () -> Boolean = { false }): List<String> {
        initialize(ctx)
        val options = com.brahmadeo.supertonic.tts.utils.StressOptions
        val yoSilero = options.yoSilero(ctx)
        if (com.brahmadeo.supertonic.tts.ruaccent.RuAccent2.active(ctx)) {
            val out = texts.map { source ->
                val withNames = if (options.names(ctx)) com.brahmadeo.supertonic.tts.utils.RussianNames.restore(ctx, source, true, true, StressCheck.explicitOccurrences(source)) else source
                com.brahmadeo.supertonic.tts.ruaccent.RuAccent2.finish(ctx, source, withNames, yoSilero, bookNames)
            }
            if (out.none { it == null }) return out.map { it!! }
        }
        val named = texts.map { source ->
            val explicit = StressCheck.explicitOccurrences(source)
            val withNames = if (options.names(ctx)) com.brahmadeo.supertonic.tts.utils.RussianNames.restore(ctx, source, true, true, explicit) else source
            if (yoSilero) com.brahmadeo.supertonic.tts.utils.YoRestore.apply(withNames, ambiguousLocalYo, explicit) {
                com.brahmadeo.supertonic.tts.local.LocalRussianStress.yoForm(ctx, it) } else withNames
        }
        val (voted, opinions) = stressVote(ctx, c, named, texts, judge, bookNames, onJudge, stopped)
        return voted.mapIndexed { i, arbitrated ->
            val opinion = offlineMarks(ctx, arbitrated, opinions?.getOrNull(i))
            val safe = com.brahmadeo.supertonic.tts.utils.RussianYoPolicy.apply(arbitrated, opinion, yoSilero)
            MissingSpeechMarks.merge(arbitrated, safe, true, yoSilero, ambiguousLocalYo)
        }
    }
    /** Offline marks for [text]: the opinion already computed for this fragment when its words still line up with
     * the validated text, otherwise one fresh Silero pass. */
    private fun offlineMarks(ctx: Context, text: String, opinion: String?): String {
        if (opinion != null) {
            val a = wordPattern.findAll(text).map { it.value.replace("\u0301", "").replace("+", "").lowercase().replace('ё', 'е') }.toList()
            val b = wordPattern.findAll(opinion).map { it.value.replace("\u0301", "").replace("+", "").lowercase().replace('ё', 'е') }.toList()
            if (a == b) return opinion
        }
        return com.brahmadeo.supertonic.tts.utils.AccentDictionaryManager.apply(
            com.brahmadeo.supertonic.tts.local.LocalRussianStress.apply(ctx, StressCheck.unmarked(text)), "ru")
    }
    /** Opinions of the batch being accepted (cloud path), by request index. */
    @Volatile private var batchOpinions: List<String>? = null
    /** The cloud LLM's answers of the batch before the stress vote: names are learned only from its own marks. */
    @Volatile private var batchRaw: List<String>? = null
    /** Diagnostics: one reading batch through the production path (providers, validator, repair, names). */
    internal fun testBatch(ctx: Context, c: LlmConfig, texts: List<String>): List<Result> {
        initialize(ctx)
        // A probe compares prompts and providers on the same text: never answer it from the cache.
        return executor.submit<List<Result>> { preparedCache.clear(); process(ctx, c, texts, ignoreCooldown = true) }.get(180, TimeUnit.SECONDS)
    }
    fun test(ctx: Context, c: LlmConfig, text: String, traceSynthetic: Boolean = false): Result {
        initialize(ctx)
        // Use the same single worker as normal reading and idle unload.
        return executor.submit<Result> { process(ctx, c, listOf(text), ignoreCooldown = true, traceSynthetic = traceSynthetic).single() }.get(90, TimeUnit.SECONDS)
    }
    /** Private Activity probe: inject one cloud-role outage, exercise real Gemma and
     * the production scheduled recovery, then consume the latest queued result. */
    internal fun testRoleRecovery(ctx: Context, c: LlmConfig, text: String): Pair<Result, Result> {
        require(c.multiVoice && c.mode !in listOf(LlmMode.OFF, LlmMode.LOCAL))
        initialize(ctx)
        val probeEpoch = epoch
        val entry = synchronized(lock) {
            Entry(++nextId, Any(), text, text, probeEpoch, processing = true).also { entries[it.id] = it }
        }
        val outages = roleProviders(c).filter { it != "local" }.toMutableSet()
        var localCalls = 0
        val request: RoleRequest = { provider, parts, before ->
            if (provider != "local" && outages.remove(provider)) throw java.io.IOException("Synthetic role outage")
            if (provider == "local") localCalls++
            LlmProviders.voiceRoles(ctx, c, parts, before, provider)
        }
        try {
            val initial = executor.submit<Result> {
                val result = process(ctx, c, listOf(text), probeEpoch, ignoreCooldown = true,
                    roleRequest = request).single()
                entry.textReady = result; entry.future.complete(result)
                scheduleRoleRecovery(ctx, c, listOf(entry), "", probeEpoch, roleRequest = request)
                result
            }.get(90, TimeUnit.SECONDS)
            Log.i("SpeechCheck", "RECOVERY initialRoleProvider=${initial.roleProvider} ready=${initial.rolesReady} localCalls=$localCalls")
            if (LocalModelDownload.activeReady(ctx)) check(localCalls > 0) { "Local role fallback was not attempted" }
            val deadline = SystemClock.elapsedRealtime() + 65_000
            val preferred = roleProviders(c).first()
            while (SystemClock.elapsedRealtime() < deadline && probeEpoch == epoch) {
                val current = entry.textReady
                if (current?.rolesReady == true && current.roleProvider == preferred) break
                Thread.sleep(200)
            }
            check(entry.textReady?.roleProvider == preferred && entry.textReady?.rolesReady == true) { "Cloud roles did not recover" }
            val recovered = checkNotNull(takeForPlayback(text))
            check(VoiceRolePlan.safe(recovered.text, recovered.voicePlan) == recovered.voicePlan)
            check(entry.future.get().roleProvider == initial.roleProvider) // Immutable future stays old.
            Log.i("SpeechCheck", "RECOVERY PASSED initial=${initial.roleProvider} recovered=${recovered.roleProvider} latestConsumed=true roles=${recovered.voicePlan.map { it.role }.toSet()}")
            return initial to recovered
        } finally { release(entry) }
    }
    /** The batch being processed is KOReader's ahead text: longer deadlines (the worker is single-threaded). */
    @Volatile private var slowBatch = false
    private fun startWorker() {
        if (!running.compareAndSet(false, true)) return
        executor.execute {
            try {
                while (true) {
                    val batchEpoch = epoch
                    val ctx = context ?: return@execute
                    val config = LlmSettings.load(ctx)
                    // ~2400 chars return in ~5-8 s; 4000-char batches exceeded the cloud deadline
                    // on the device and put the provider into cooldown.
                    val batchLimit = if (config.mode == LlmMode.LOCAL) 1000 else 2400
                    var bulk = false
                    val batch = synchronized(lock) {
                        // Готовый текст книги в очередь не попадает: результат уже есть, запрос не нужен.
                        val first = entries.values.firstOrNull { !it.processing && !it.future.isDone && it.textReady == null } ?: return@execute
                        // KOReader's pages prepared ahead: nobody waits for them, so twice the text per request and
                        // a longer cloud deadline — half the requests to the provider.
                        bulk = first.caller === KoreaderAhead.caller && config.mode != LlmMode.LOCAL
                        val limit = if (bulk) batchLimit * 2 else batchLimit
                        var count = 0
                        // One batch = one book section: its characters go into the role request.
                        entries.values.filter { it.caller == first.caller && it.book == first.book && !it.processing && !it.future.isDone && it.textReady == null }
                            .takeWhile { count += it.text.length; count <= limit || count == it.text.length }
                            .onEach { it.processing = true }
                    }
                    activeBatch = batch
                    slowBatch = bulk
                    val preceding = roleContext.get(batch.first().caller)
                    val book = if (config.multiVoice) com.brahmadeo.supertonic.tts.books.BookVoices.context(ctx, batch.first().book) else null
                    val results = try { process(ctx, config, batch.map { it.input }, batchEpoch,
                        preceding = preceding, book = book,
                        onTextPrepared = { index, result -> if (batchEpoch == epoch) batch[index].textReady = result },
                        cancelled = { batch.all { it.cancelled } },
                        onPrepared = { index, result -> if (batchEpoch == epoch && !batch[index].cancelled) {
                            batch[index].textReady = result
                            batch[index].future.complete(result)
                        } }) } catch (e: Exception) {
                        Log.w("LlmPreparation", "Batch failed error=${e.javaClass.simpleName}; offline reading remains available")
                        batch.map { Result(it.input, "словарь", 0, true, "Ошибка фоновой обработки") }
                    } catch (e: LinkageError) {
                        Log.w("LlmPreparation", "Unsupported runtime; offline reading remains available")
                        batch.map { Result(it.input, "словарь", 0, true, "Среда выполнения недоступна") }
                    }
                    synchronized(lock) { if (batchEpoch == epoch && batch.any { !it.cancelled }) {
                        // Record processed roles too, so a continued quote can keep its voice.
                        roleContext.append(batch.first().caller, results.map { result ->
                            if (result.voicePlan.isEmpty()) result.text else result.voicePlan.joinToString("") { "[${it.role.name}]${it.text}" }
                        })
                    }
                    }
                    activeBatch = emptyList()
                    if (batchEpoch == epoch) {
                        batch.zip(results).forEach { (entry, result) ->
                            if (!entry.cancelled) { entry.textReady = result; entry.future.complete(result) }
                        }
                        if (com.brahmadeo.supertonic.tts.utils.AssetManager.isRussianModel(ctx) && needsRoleRecovery(config, results)) scheduleRoleRecovery(ctx, config, batch, preceding, batchEpoch)
                    }
                    else batch.forEach { it.future.cancel(false) }
                    return@execute
                }
            } finally {
                activeBatch = emptyList()
                running.set(false)
                if (synchronized(lock) { entries.values.any { !it.processing && !it.future.isDone } }) startWorker()
            }
        }
    }
    private fun connected(ctx: Context): Boolean = runCatching {
        val manager = ctx.getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork ?: return@runCatching false
        manager.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(false)
    private fun process(ctx: Context, c: LlmConfig, texts: List<String>, expectedEpoch: Long = epoch,
                        ignoreCooldown: Boolean = false, traceSynthetic: Boolean = false, preceding: String = "",
                        cancelled: () -> Boolean = { false }, onPrepared: (Int, Result) -> Unit = { _, _ -> },
                        onTextPrepared: (Int, Result) -> Unit = { _, _ -> }, roleRequest: RoleRequest? = null,
                        book: com.brahmadeo.supertonic.tts.books.BookContext? = null): List<Result> {
        val start = SystemClock.elapsedRealtime()
        val multi = c.multiVoice && c.mode != LlmMode.OFF && com.brahmadeo.supertonic.tts.utils.AssetManager.isRussianModel(ctx)
        val earlyRoles = mutableMapOf<Int, Result>()
        // A rejected word in one paragraph must not hold all accepted paragraphs
        // behind a slow local text retry (especially with the fast Silero engine).
        fun routeAcceptedBeforeRetry(partial: List<Result?>) {
            if (!multi || expectedEpoch != epoch || cancelled()) return
            val indices = partial.indices.filter { partial[it] != null && earlyRoles[it] == null }
            if (indices.isEmpty()) return
            val before = (preceding + "\n" + texts.take(indices.first()).joinToString("\n")).takeLast(1800)
            val routed = routeRoles(ctx,c,indices.map { partial[it]!! },before,expectedEpoch,ignoreCooldown,cancelled,book = book,
                resolved = { i, result -> if (result.rolesReady) { earlyRoles[indices[i]] = result; onPrepared(indices[i],result) } }, roleRequest = roleRequest)
            routed.forEachIndexed { i, result -> if (result.rolesReady) { earlyRoles[indices[i]] = result; onPrepared(indices[i],result) } }
        }
        val prepared = processText(ctx, c, texts, expectedEpoch, ignoreCooldown, traceSynthetic, cancelled,
            if (multi) onTextPrepared else onPrepared, beforeRetry = ::routeAcceptedBeforeRetry, bookNames = bookNames(book))
            .mapIndexed { i, result -> earlyRoles[i]?.takeIf { it.text == result.text } ?: result }
        if (!multi || expectedEpoch != epoch || cancelled()) return prepared
        val results = routeRoles(ctx, c, prepared, preceding, expectedEpoch, ignoreCooldown, cancelled, resolved = onPrepared, roleRequest = roleRequest, book = book)
            .map { it.copy(elapsedMs = SystemClock.elapsedRealtime() - start) }
        results.forEachIndexed { index, result -> onPrepared(index, result) }
        return results
    }
    private fun roleProviders(c: LlmConfig) = when (c.mode) {
        LlmMode.OFF -> emptyList()
        LlmMode.LOCAL -> listOf("local")
        LlmMode.OLLAMA -> listOf("ollama", "local")
        LlmMode.GEMINI -> listOf("gemini", "local")
        LlmMode.DEEPSEEK, LlmMode.APINEX, LlmMode.TOKENHARBOR, LlmMode.CUSTOM, LlmMode.CHATGPT, LlmMode.AUTO -> c.cloudOrder() + "local"
    }
    private fun needsRoleRecovery(c: LlmConfig, results: List<Result>): Boolean =
        c.multiVoice && c.mode !in listOf(LlmMode.OFF, LlmMode.LOCAL) && results.any {
            // Roles from the book's «Разметка реплик» are final: no cloud recovery for them.
            it.roleProvider != "book" && (!it.rolesReady || (c.mode != LlmMode.LOCAL && it.roleProvider != roleProviders(c).firstOrNull()))
        }
    private fun routeRoles(ctx: Context, c: LlmConfig, prepared: List<Result>, preceding: String,
                           expectedEpoch: Long, ignoreCooldown: Boolean, cancelled: () -> Boolean,
                           recovering: Boolean = false,
                           resolved: (Int, Result) -> Unit = { _, _ -> }, roleRequest: RoleRequest? = null,
                           book: com.brahmadeo.supertonic.tts.books.BookContext? = null): List<Result> {
        val texts = prepared.map { it.text }
        // «Разметка реплик» of the prepared book: every paragraph known (narration needs none) — no LLM for the roles.
        if (book != null && !recovering) bookRoles(ctx, book, texts, preceding)?.let { plans ->
            val results = prepared.mapIndexed { i, result -> result.copy(voicePlan = plans[i], rolesReady = true, roleProvider = "book") }
            results.forEachIndexed { i, r -> resolved(i, r) }
            Log.i("MultiVoice", "Prepared routing providers=[book] ready=${results.size}/${results.size} book=${book.book}/${book.section}")
            return results
        }
        val key = RoleKey(c, preceding, texts, book?.key)
        val now = SystemClock.elapsedRealtime()
        val deadline = now + 18_000
        val cloudDeadline = now + if (slowBatch) 45_000 else 9_000
        val cached = synchronized(roleCache) { roleCache[key] }?.takeIf {
            it.routing.providers.all { p -> p == roleProviders(c).firstOrNull() } || (!recovering && now - it.time < 30_000)
        }
        // Local inference was already attempted while preparing these paragraphs.
        // Repeating the same failed Gemma output every ten seconds burns CPU/GPU
        // without new context. Recovery probes the clouds; the next paragraph
        // still gets its normal local fallback, and valid existing roles survive.
        val routing = cached?.routing ?: VoiceRoleRouting.resolve(texts, roleProviders(c), preceding,
            available = { provider ->
                expectedEpoch == epoch && !cancelled() && SystemClock.elapsedRealtime() < (if(provider=="local") deadline else cloudDeadline) &&
                    (ignoreCooldown || now >= (roleCooldown[provider] ?: 0L)) &&
                    when (provider) {
                        "local" -> LocalModelDownload.activeReady(ctx)
                        else -> connected(ctx) && c.cloudReady(provider)
                    }
            }, request = { provider, parts, before ->
                check(expectedEpoch == epoch && !cancelled())
                roleRequest?.invoke(provider, parts, before) ?: LlmProviders.voiceRoles(ctx, c, parts, before, provider,
                    minOf(8000L, (if(provider=="local") deadline else cloudDeadline) - SystemClock.elapsedRealtime()).coerceAtLeast(1), book)
            }, failed = { provider, error ->
                val pause = if (Regex("API HTTP 402").containsMatchIn(error.message.orEmpty())) 30 * 60_000
                    else if (Regex("API HTTP 429").containsMatchIn(error.message.orEmpty()) || CloudErrors.accessDenied(error.message.orEmpty())) 60_000 else 10_000
                roleCooldown[provider] = SystemClock.elapsedRealtime() + pause
                Log.w("MultiVoice", "Role request failed provider=$provider error=${error.javaClass.simpleName}; trying next provider")
            }, resolved = { index, plan, provider ->
                if (expectedEpoch == epoch && !cancelled()) resolved(index,
                    prepared[index].copy(voicePlan = plan, rolesReady = true, roleProvider = provider))
            }, existing = if (recovering) null else VoiceRoleRouting.Result(
                prepared.map { if(it.rolesReady) it.voicePlan else null },prepared.map { it.roleProvider }), cloudRecovery = recovering)
        if (expectedEpoch != epoch || cancelled()) return prepared
        if (cached == null && routing.plans.all { it != null }) synchronized(roleCache) {
            val cost = texts.sumOf { it.length } + preceding.length
            roleCache.remove(key)?.let { roleCacheChars -= cost }
            while (roleCache.isNotEmpty() && (roleCache.size >= 64 || roleCacheChars + cost > 128_000)) {
                val old = roleCache.keys.first()
                roleCacheChars -= old.texts.sumOf { it.length } + old.preceding.length
                roleCache.remove(old)
            }
            roleCache[key] = RoleCached(routing, now); roleCacheChars += cost
        }
        val results = prepared.mapIndexed { i, result ->
            val plan = routing.plans[i]
            // A failed retry must never erase an existing validated voice plan.
            if (plan == null) result else result.copy(voicePlan = plan, rolesReady = true, roleProvider = routing.providers[i])
        }
        Log.i("MultiVoice", "Prepared routing providers=${results.map { it.roleProvider }.distinct()} ready=${results.count { it.rolesReady }}/${results.size} cache=${cached != null} recovery=$recovering roles=${results.flatMap { it.voicePlan }.groupingBy { it.role }.eachCount()}" +
            (if (book != null) " book=${book.book}/${book.section} characters=${results.flatMap { it.voicePlan }.mapNotNull { it.character }.groupingBy { it }.eachCount()}" else ""))
        return results
    }
    /** Voice plans of [texts] from the book's «Разметка реплик», or null when the book has none. A marked book never
     * asks the LLM for roles: a paragraph none of whose words is in the index is narration, read by the author. */
    private fun bookRoles(ctx: Context, book: com.brahmadeo.supertonic.tts.books.BookContext, texts: List<String>, preceding: String): List<List<VoiceRoleText>>? {
        val replies = com.brahmadeo.supertonic.tts.books.BookLibrary.replies(ctx, book.book)
        if (replies.size == 0) return null
        var before = com.brahmadeo.supertonic.tts.books.ReplyIndex.words(preceding).takeLast(com.brahmadeo.supertonic.tts.books.ReplyIndex.WINDOW - 1)
        return texts.map { text ->
            val plan = replies.resolve(text, before) { role, who -> book.voiceOf(role, who) }
                ?: listOf(VoiceRoleText(text, VoiceRole.AUTHOR, voice = book.voiceOf(VoiceRole.AUTHOR, null)))
            before = (before + com.brahmadeo.supertonic.tts.books.ReplyIndex.words(text)).takeLast(com.brahmadeo.supertonic.tts.books.ReplyIndex.WINDOW - 1)
            plan
        }
    }
    private fun scheduleRoleRecovery(ctx: Context, c: LlmConfig, batch: List<Entry>, preceding: String,
                                     expectedEpoch: Long, attempt: Int = 0, roleRequest: RoleRequest? = null) {
        timer.schedule({ executor.execute {
            if (expectedEpoch != epoch) return@execute
            val pending = synchronized(lock) { batch.filter { entries[it.id] === it && !it.cancelled && it.textReady != null } }
            if (pending.isEmpty()) return@execute
            val before = preceding + batch.takeWhile { it !== pending.first() }.joinToString("\n") { it.textReady?.text ?: it.input }
            val results = pending.map { it.textReady!! }
            val recovered = if (!connected(ctx) && results.all { it.rolesReady }) results else
                routeRoles(ctx, c, results, before.takeLast(1800), expectedEpoch, false,
                    book = com.brahmadeo.supertonic.tts.books.BookVoices.context(ctx, pending.first().book),
                    cancelled = { expectedEpoch != epoch || pending.all { it.cancelled } }, recovering = true, roleRequest = roleRequest)
            pending.zip(recovered).forEach { (entry, result) ->
                val accepted = synchronized(lock) {
                    if (expectedEpoch != epoch || entries[entry.id] !== entry || entry.cancelled) false
                    else { entry.textReady = result; true }
                }
                if (accepted && result.rolesReady) ReaderAudioAhead.refreshPrepared(ctx, entry.text, result)
            }
            if (needsRoleRecovery(c, recovered)) scheduleRoleRecovery(ctx, c, pending, before.takeLast(1800), expectedEpoch, attempt + 1, roleRequest)
            else Log.i("MultiVoice", "Cloud/local roles recovered in background fragments=${pending.size}; no cache clear required")
        } }, if (attempt == 0) 5 else 10, TimeUnit.SECONDS)
    }
    /** Word forms of the prepared book's characters (lowercase, ё as е): names even where a sentence starts. */
    private fun bookNames(book: com.brahmadeo.supertonic.tts.books.BookContext?): Set<String> =
        book?.cast?.characters.orEmpty().flatMap { ch -> (ch.forms + ch.name).flatMap { Regex("[А-Яа-яЁё]+").findAll(it).map { m -> m.value } } }
            .filter { w -> w.first().isUpperCase() && w.count { it.lowercaseChar() in "аеёиоуыэюя" } >= 2 }
            .map { it.lowercase().replace('ё', 'е') }.toSet()
    private fun processText(ctx: Context, c: LlmConfig, texts: List<String>, expectedEpoch: Long = epoch,
                        ignoreCooldown: Boolean = false, traceSynthetic: Boolean = false, cancelled: () -> Boolean = { false },
                        onPrepared: (Int, Result) -> Unit = { _, _ -> }, beforeRetry: (List<Result?>) -> Unit = {},
                        bookNames: Set<String> = emptySet()): List<Result> {
        val started = SystemClock.elapsedRealtime()
        val results = arrayOfNulls<Result>(texts.size)
        preparedCache.get(c, texts)?.let { cached ->
            if (expectedEpoch == epoch && !cancelled()) {
                cached.forEachIndexed { index, value -> if (value != null) {
                    val result = Result(value, "кэш", 0, false)
                    results[index] = result; onPrepared(index, result)
                } }
                Log.i("LlmPreparation", "Cache hit fragments=${cached.count { it != null }}/${texts.size}, chars=${texts.sumOf { it.length }}")
                if (results.all { it != null }) return results.map { it!! }
            }
        }
        var failure: String? = null
        // The LLM sees the text as it will be read: units, times, percents, phones, ordinal suffixes, Roman numerals
        // and abbreviations are spelled out first (they used to stay digits/letters and reach the voice unstressed:
        // "пять км", "Пётр I" through the English engine). Dates stay for prepareNumbers, which marks their spans.
        val numericInputs = texts.map { com.brahmadeo.supertonic.tts.foreign.ForeignText.prepareNumbers(
            com.brahmadeo.supertonic.tts.utils.RussianBookNormalizer.normalize(com.brahmadeo.supertonic.tts.utils.WordFixer.apply(ctx, it),
                expandNumbers = false, dates = false), russianNumbers) }
        val providerTexts = numericInputs.map { it.text }
        val providers = when (c.mode) {
            LlmMode.OFF -> emptyList()
            LlmMode.LOCAL -> listOf("local")
            LlmMode.OLLAMA -> listOf("ollama", "local")
            LlmMode.GEMINI -> listOf("gemini", "local")
            LlmMode.DEEPSEEK, LlmMode.APINEX, LlmMode.TOKENHARBOR, LlmMode.CUSTOM, LlmMode.CHATGPT, LlmMode.AUTO -> c.cloudOrder() + "local"
        }
        for (provider in providers) {
            if (results.any { it != null } && results.any { it == null }) beforeRetry(results.toList())
            if (expectedEpoch != epoch || cancelled()) break
            if (provider != "local" && !connected(ctx)) continue
            if (provider != "local" && !c.cloudReady(provider)) continue
            if (provider == "local" && !LocalModelDownload.activeReady(ctx)) continue
            // A cloud already accepted almost the whole batch: a 30-50 s Gemma retry of the last
            // few fragments would block the single worker and push later paragraphs to the
            // dictionary. Those few fragments use the offline fallback instead.
            val resolved = results.count { it != null }
            if (provider == "local" && resolved > 0 && results.size - resolved <= 3 && resolved * 5 >= results.size * 4) {
                Log.i("LlmPreparation", "Skipping local retry for ${results.size - resolved} fragment(s) after cloud success")
                continue
            }
            if (!ignoreCooldown && SystemClock.elapsedRealtime() < (cooldown[provider] ?: 0L)) {
                // The last provider pausing briefly must not flush the whole queue to the dictionary in seconds
                // (15 s of Gemma cooldown once turned ~7000 chars into dictionary text): wait for it instead.
                // Playback never waits on this: prepareResult() has its own timeout.
                val until = cooldown[provider] ?: 0L
                if (provider != providers.last() || until - SystemClock.elapsedRealtime() > 20_000) continue
                while (SystemClock.elapsedRealtime() < until && expectedEpoch == epoch && !cancelled()) Thread.sleep(200)
                if (expectedEpoch != epoch || cancelled()) break
            }
            val requestIndices = LlmRetryContext.indices(providerTexts, results.indices.filter { results[it] == null }, if (provider == "local") 1600 else 8000)
            val requestTexts = requestIndices.map { providerTexts[it] }
            if (requestTexts.sumOf { it.length } > if (provider == "local") 1600 else 8000) {
                failure = "Текст после раскрытия чисел превышает лимит LLM; используется словарь"
                continue // A large block must not put the provider into cooldown.
            }
            try {
                var accepted = 0
                val ra2 = com.brahmadeo.supertonic.tts.ruaccent.RuAccent2.active(ctx)
                fun accept(requestIndex: Int, proposed: String) {
                    if (expectedEpoch != epoch || cancelled()) return
                    val index = requestIndices[requestIndex]
                    if (results[index] != null) return
                    val source = requestTexts[requestIndex]
                    var rejection = "structure"
                    fun check(text: String, onReject: (String) -> Unit) = PreparedTextValidator.validate(source, text, c.punctuation, c.stress,
                        numericInputs[index].ranges, c.restoreYo, requireStress=provider!="local" && c.stress && !ra2, onReject)
                    // One rewritten word or misplaced mark must not send a whole, otherwise correct
                    // paragraph to the offline dictionary: repair only those words, then re-validate.
                    var validated = check(proposed) { rejection = it } ?: PreparedTextRepair.repair(source, proposed)?.let { fix ->
                        check(fix.text) {}?.also { Log.i("LlmPreparation", "Repaired fragment=$index, chars=${source.length}, provider=$provider, reason=$rejection, replacedWords=${fix.replacedWords}") }
                    }
                    if (traceSynthetic) Log.i("SpeechCheck","SYNTHETIC PROPOSAL provider=$provider: $proposed")
                    if (validated != null) {
                        // Names: learn from the cloud models (the small local one stresses them less reliably),
                        // then give a known name the LLM left unmarked the stress this book already uses.
                        probeRaw?.put(source, validated)
                        // Gemma's own ё only where a dictionary has it on that vowel (or the word is one of the
                        // context pairs все/всё, узнает/узнаёт): it wrote «телёфон».
                        if (provider == "local" && c.restoreYo && !ra2) {
                            com.brahmadeo.supertonic.tts.local.RussianStressVote.dictionaryReady(ctx) // loads RUAccent's dictionary
                            validated = StressCheck.confirmYo(source, validated) { e, yo ->
                                val yoVowel = yo.substring(0, yo.indexOf('ё') + 1).count { it in "аеёиоуыэюя" }
                                e in ambiguousLocalYo ||
                                    com.brahmadeo.supertonic.tts.local.LocalRussianStress.yoForm(ctx, e)?.replace("\u0301", "")?.lowercase() == yo ||
                                    StressJudgeDictionary.ordinal(e) == yoVowel
                            }
                        }
                        // Only the marks the LLM placed itself: a name the dictionaries filled in is not a second opinion.
                        if (c.stress && provider != "local") NameStress.learn(validated, batchRaw?.getOrNull(requestIndex)?.let { NameStress.marked(it) })
                        val learned = if (c.stress) NameStress.fill(validated) else validated
                        // Names (Семён, Пётр, Фёдор) from Wiktionary; ordinary words from Silero's safe ё table. Books
                        // typed without ё ("Семен", "черный") otherwise depended on the LLM noticing every one.
                        // The book's and the lexicon's own marks (by occurrence) stay as written.
                        val explicit = StressCheck.explicitOccurrences(source)
                        val options = com.brahmadeo.supertonic.tts.utils.StressOptions
                        val dictionaries = options.dictionaries(ctx)
                        val yoSilero = options.yoSilero(ctx)
                        val withNames = if (options.names(ctx)) com.brahmadeo.supertonic.tts.utils.RussianNames.restore(ctx, learned, true, true, explicit) else learned
                        // Gemma's path takes Silero's ё from its opinion below; without «Silero Stress» from the table.
                        val named = if (!ra2 && yoSilero && (provider != "local" || !options.silero(ctx))) com.brahmadeo.supertonic.tts.utils.YoRestore.apply(withNames, ambiguousLocalYo, explicit) {
                            com.brahmadeo.supertonic.tts.local.LocalRussianStress.yoForm(ctx, it) } else withNames
                        val decided = if (ra2) com.brahmadeo.supertonic.tts.ruaccent.RuAccent2.finish(ctx, source, named, yoSilero || c.restoreYo, bookNames) else null
                        val completed=decided ?: if(provider=="local" && (c.stress || dictionaries || c.restoreYo || yoSilero)) {
                            // Stress: RUAccent and Silero vote, Gemma judges their disagreements (as the cloud does).
                            // One Silero pass serves both the vote and the fill of words nobody marked.
                            val (voted,opinions)=if(dictionaries) stressVote(ctx,c,listOf(named),listOf(source),"local") { expectedEpoch != epoch || cancelled() } else listOf(named) to null
                            val offlineOpinion=opinions?.single() ?: offlineMarks(ctx,named,null)
                            val arbitrated=voted.single()
                            val safe=com.brahmadeo.supertonic.tts.utils.RussianYoPolicy.apply(arbitrated,offlineOpinion,yoSilero)
                            MissingSpeechMarks.merge(arbitrated,safe,c.stress || dictionaries,yoSilero,ambiguousLocalYo)
                        } else if (!c.stress && dictionaries) {
                            // No LLM stress: the dictionaries mark the accepted text (the LLM is only the arbiter, if on).
                            stressVote(ctx,c,listOf(named),listOf(source),provider) { expectedEpoch != epoch || cancelled() }.first.single()
                        } else if (c.stress) {
                            // A word the cloud LLM left unmarked used to reach the TTS model as a guess (eSpeak in
                            // Kokoro). The offline Silero Stress reads the whole sentence (context BERT for homographs,
                            // accentor for unknown words) and fills only those words; LLM marks and ё stay as they are.
                            MissingSpeechMarks.merge(named,offlineMarks(ctx,named,batchOpinions?.getOrNull(requestIndex)),stress=true,yo=false)
                        } else named
                        val supplemented=completed!=named
                        if (supplemented && provider!="local") Log.i("LlmPreparation","Cloud stress completed fragment=$index provider=$provider llmMarks=${named.count { it=='́' }} offlineAdded=${completed.count { it=='́' }-named.count { it=='́' }}")
                        if(provider=="local") com.brahmadeo.supertonic.tts.utils.DiagLog.i("LlmPreparation","Local supplement chars=${validated.length} llmEdited=${validated!=source} llmStress=${validated.count { it=='\u0301' }} llmYoAdded=${validated.count { it in "ёЁ" }-source.count { it in "ёЁ" }} changed=$supplemented; explicit LLM stress/yo retained")
                        val result = Result(completed, if(supplemented && provider=="local") "local+offline" else provider, SystemClock.elapsedRealtime()-started, false)
                        results[index] = result; accepted++
                        onPrepared(index, result)
                        if (provider == "local") preparedCache.put(c,texts,results.map { it?.text })
                    } else Log.w("LlmPreparation", "Rejected fragment=$index, chars=${source.length}, provider=$provider, reason=$rejection")
                }
                if (provider == "local") {
                    LlmProviders.local(ctx,c,requestTexts,deadlineMs=if(c.multiVoice) 12000 else 45000,onOutput=::accept)
                } else {
                    // The names dictionary first: on the same name it wins over what this book has learned.
                    val outputs=LlmProviders.cloud(c,requestTexts,provider=="gemini",if (c.stress) ((if (com.brahmadeo.supertonic.tts.utils.StressOptions.names(ctx)) com.brahmadeo.supertonic.tts.utils.RussianNames.hint(ctx, requestTexts) else emptyList()) +
                        NameStress.hint(requestTexts)).distinctBy { it.replace("\u0301", "").lowercase() }.take(60) else emptyList(), provider = provider, slow = slowBatch)
                    if (expectedEpoch != epoch || cancelled()) break // No judge requests for a cancelled batch.
                    val (checked, opinions) = if (c.stress && !ra2 && com.brahmadeo.supertonic.tts.utils.StressOptions.dictionaries(ctx)) stressVote(ctx,c,outputs,requestTexts,provider,bookNames) { expectedEpoch != epoch || cancelled() } else outputs to null
                    batchOpinions = opinions; batchRaw = outputs
                    try { checked.forEachIndexed { index,text -> accept(index,text) } } finally { batchOpinions = null; batchRaw = null }
                }
                if (expectedEpoch != epoch || cancelled()) break
                val elapsed = SystemClock.elapsedRealtime()-started
                Log.i("LlmPreparation", "Prepared fragments=$accepted/${texts.size}, requested=${requestIndices.size}, remaining=${results.count { it == null }}, chars=${texts.sumOf { it.length }}, provider=$provider, ms=$elapsed")
                if (expectedEpoch == epoch) preparedCache.put(c, texts, results.map { it?.text })
                if (results.all { it != null }) {
                    val complete = results.map { it!! }
                    // Cache only validated successes, retaining the whole context.
                    return complete
                }
                failure = "LLM изменила слова или вернула неправильные ударения в части фрагментов"
                if (accepted == 0 && results.all { it == null }) cooldown[provider] = SystemClock.elapsedRealtime() + 60_000
            } catch (e: Exception) {
                if (expectedEpoch != epoch || cancelled()) break
                val detail = e.message.orEmpty()
                failure = if (listOf("LLM ", "API HTTP", "Сначала ", "Выберите ", "Подготовка ").any { detail.startsWith(it) }) detail.take(180)
                    else e.javaClass.simpleName + (Regex("Status Code: \\d+").find(detail)?.value?.let { ": $it" } ?: "")
                // Network blips and timeouts recover quickly; only auth/quota errors need a long pause.
                // A slow local fragment is not an outage: Gemma stays available for the next batch.
                if (!(provider == "local" && failure.orEmpty().startsWith("LLM локальная: превышен лимит")))
                    cooldown[provider] = SystemClock.elapsedRealtime() +
                        (if (Regex("API HTTP 402").containsMatchIn(failure.orEmpty())) 30 * 60_000
                        else if (Regex("API HTTP 429").containsMatchIn(failure.orEmpty()) || CloudErrors.accessDenied(failure.orEmpty())) 60_000 else 15_000)
                Log.w("LlmPreparation", "Provider $provider failed: $failure; trying fallback")
            } catch (_: LinkageError) {
                failure = "Локальная среда выполнения не поддерживается"
                cooldown[provider] = SystemClock.elapsedRealtime() + 60_000
                Log.w("LlmPreparation", "Local runtime unsupported; dictionary fallback")
            }
        }
        return texts.mapIndexed { index, text -> results[index] ?: Result(text, "словарь", SystemClock.elapsedRealtime() - started, true,
            failure ?: "Нет готового провайдера: проверьте выбранную модель, ключ и скачивание Gemma") }
    }
}
