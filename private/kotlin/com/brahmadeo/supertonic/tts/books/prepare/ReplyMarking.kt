package com.brahmadeo.supertonic.tts.books.prepare

import com.brahmadeo.supertonic.tts.books.BookContext
import com.brahmadeo.supertonic.tts.books.BookPackage
import com.brahmadeo.supertonic.tts.books.ReplyIndex
import com.brahmadeo.supertonic.tts.llm.VoiceRoleProtocol
import com.brahmadeo.supertonic.tts.llm.VoiceRoleText
import org.json.JSONArray
import org.json.JSONObject

/** «Разметка реплик» of a prepared book: the reading-time role request ([VoiceRoleProtocol]) over the dialogue
 * paragraphs of each section, with that section's characters, in batches of [BATCH_CHARS]; the voices of every word go
 * into a [ReplyIndex]. Narration paragraphs need no request (the author reads them) but still feed the word window.
 * On «Идиот» (711 k characters of dialogue): 158 requests, ~8 minutes, 99 % of the dialogue paragraphs marked. */
internal object ReplyMarking {
    /** Замер на книге в 224 абзаца: блок 12 абзацев — 85 %, 30 — 90 %, 60 и больше — 94–98 %, и повтор промпта
     * на каждом блоке дороже. 16 000 знаков это примерно 100 абзацев: плато точности при разумном времени ответа. */
    const val BATCH_CHARS = 16_000
    private const val CONTEXT_CHARS = 1200
    /** Narration between two lines up to this length goes into the request: it names who speaks («ответил он»). */
    private const val GAP_CHARS = 1500
    private val firstPersonWord = Regex("(?iu)(?<![\\p{L}])(я|мне|меня|мной|мой|моя|моё|мое|мои|моего|моей|моих)(?![\\p{L}])")
    private val speechReport = Regex("(?iu)(?<![\\p{L}])(?:сказал[аи]?|говорил[аи]?|говорит|ответил[аи]?|спросил[аи]?|прошептал[аи]?|шепнул[аи]?|проговорил[аи]?|произн[её]с(?:ла|ли)?|воскликнул[аи]?|добавил[аи]?|повторил[аи]?|крикнул[аи]?|предупредил[аи]?)(?![\\p{L}])")

    /** A speech tag can introduce recalled words without any typographic dash/quotes. The LLM decides the ranges. */
    internal fun mayHaveSpeech(text: String) = ReplyIndex.isDialogue(text) || speechReport.containsMatchIn(text)

    /** A section narrated in the first person: «я» in a third or more of its narration paragraphs. */
    fun firstPerson(texts: List<String>): Boolean {
        val narration = texts.filter { !ReplyIndex.isDialogue(it) && it.length > 40 }
        return narration.size >= 3 && narration.count { firstPersonWord.containsMatchIn(it) } * 3 >= narration.size
    }

    data class Batch(val section: String, val paragraphs: List<Int>, val prompt: String)
    data class Result(val replies: JSONObject, val marked: Int, val failed: Int, val words: Int)

    /** The requests, in reading order. */
    fun batches(sections: List<EpubBook.Section>, paragraphs: List<EpubBook.Paragraph>, pkg: BookPackage): List<Batch> {
        val out = mutableListOf<Batch>()
        for ((index, section) in sections.withIndex()) {
            val cast = enriched(pkg.castOf(section.id) ?: BookPackage.Cast(emptyList(), emptyList(), emptyList()), pkg.entities)
            val context = BookContext(0, section.id, cast, emptyMap())
            val inSection = paragraphs.indices.filter { paragraphs[it].section == index }
            val firstPerson = firstPerson(inSection.map { paragraphs[it].text })
            // Each request: lines with the narration between them (when short), so the model sees who speaks.
            val groups = mutableListOf<MutableList<Int>>()
            var current: MutableList<Int>? = null
            var pending = mutableListOf<Int>()         // narration after the last line of the current group
            for (i in inSection) {
                val text = paragraphs[i].text
                if (!mayHaveSpeech(text)) { if (current != null) pending += i; continue }
                val size = current?.sumOf { paragraphs[it].text.length } ?: 0
                val gap = pending.sumOf { paragraphs[it].text.length }
                if (current == null || gap > GAP_CHARS || size + gap + text.length > BATCH_CHARS) {
                    current = mutableListOf(i); groups += current
                } else { current.addAll(pending); current.add(i) }
                pending = mutableListOf()
            }
            for (g in groups) {
                val before = g.first().let { first -> inSection.filter { it < first }.reversed()
                    .fold("") { acc, k -> if (acc.length >= CONTEXT_CHARS) acc else paragraphs[k].text + "\n" + acc }.takeLast(CONTEXT_CHARS) }
                out += Batch(section.id, g, VoiceRoleProtocol.prompt(g.map { paragraphs[it].text }, before, context, firstPerson))
            }
        }
        return out
    }

    /**
     * Добавляет персонажам падежные формы, найденные на устройстве при подготовке: замер на книге в 224 абзаца
     * дал 98,2 % с формами против 94,6 % без них.
     */
    private fun enriched(cast: BookPackage.Cast, entities: List<BookPackage.Entity>): BookPackage.Cast {
        if (entities.isEmpty()) return cast
        return cast.copy(characters = cast.characters.map { ch ->
            val known = (listOf(ch.name) + ch.forms).map { it.lowercase().replace('ё', 'е') }.toSet()
            val extra = entities.filter { entity ->
                entity.name.lowercase().replace('ё', 'е') in known ||
                    entity.forms.any { it.lowercase().replace('ё', 'е') in known }
            }.flatMap { it.forms }
            if (extra.isEmpty()) ch else ch.copy(forms = (ch.forms + extra).distinct())
        })
    }

    /** Складывает разметку модели и локальных правил (см. [RoleMerge]). */
    fun merge(model: List<VoiceRoleText>?, local: List<VoiceRoleText>?): List<VoiceRoleText>? = RoleMerge.merge(model, local)

    /** Формирует context_before для абзаца [first]: если предыдущие абзацы главы уже размечены ([plans]), добавляет
     * короткую пометку говорящего ([male:id] / [female]), чтобы при переходе через границу 16k-пачки сохранялась
     * непрерывность диалога. */
    private fun contextBefore(paragraphs: List<EpubBook.Paragraph>, plans: Array<List<VoiceRoleText>?>, first: Int): String {
        if (first <= 0) return ""
        val sec = paragraphs[first].section
        val parts = ArrayList<String>()
        var len = 0
        for (k in first - 1 downTo 0) {
            if (paragraphs[k].section != sec) break
            val plan = plans[k]
            val line = if (plan == null || plan.all { it.role == com.brahmadeo.supertonic.tts.llm.VoiceRole.AUTHOR }) {
                paragraphs[k].text
            } else {
                val speakers = plan.filter { it.role != com.brahmadeo.supertonic.tts.llm.VoiceRole.AUTHOR }
                    .map { part ->
                        val role = if (part.role == com.brahmadeo.supertonic.tts.llm.VoiceRole.MALE) "male" else "female"
                        if (part.character != null) "$role:${part.character}" else role
                    }.distinct()
                "[${speakers.joinToString(",")}] ${paragraphs[k].text}"
            }
            parts += line
            len += line.length + 1
            if (len >= CONTEXT_CHARS) break
        }
        return parts.asReversed().joinToString("\n").takeLast(CONTEXT_CHARS)
    }

    /** Модель разметила реплики, но не назвала ни одного говорящего, хотя ремарки пакета прямо называют персонажей
     * («сказала Анна»): тогда все реплики читает общий голос «мужчина»/«женщина» — разные персонажи звучат одинаково.
     * Один повторный запрос с подсказкой; принимается, только если в нём есть имена. null — ответ остаётся прежним. */
    private fun renamed(batch: Batch, sent: Batch, result: List<List<VoiceRoleText>?>, texts: List<String>,
                        cast: BookPackage.Cast, style: DialogueStyle, ask: (Batch) -> String): List<List<VoiceRoleText>?>? {
        if (cast.characters.isEmpty()) return null
        val speech = result.filterNotNull().flatten().filter { it.role != com.brahmadeo.supertonic.tts.llm.VoiceRole.AUTHOR }
        if (speech.size < UNNAMED_MIN_LINES || speech.any { it.character != null }) return null
        val persons = cast.characters.map { ReplyAnchors.Person(it.id, it.gender, it.forms + it.name) }
        if (texts.count { ReplyAnchors.of(it, persons, style).speaker != null } < UNNAMED_MIN_ANCHORS) return null
        val prompt = runCatching { JSONObject(sent.prompt).put("review", UNNAMED_HINT).toString() }.getOrNull() ?: return null
        val again = runCatching {
            VoiceRoleProtocol.parseValidated(ask(sent.copy(prompt = prompt)), texts, BookContext(0, batch.section, cast, emptyMap()))
        }.getOrElse { e -> if (e is java.util.concurrent.CancellationException) throw e; return null }
        // Повтор не должен терять реплики: абзац без ответа берётся из первого ответа.
        val merged = again.mapIndexed { k, plan -> plan ?: result[k] }
        return merged.takeIf { m -> m.filterNotNull().flatten().any { it.character != null } }
    }

    private const val UNNAMED_MIN_LINES = 6
    private const val UNNAMED_MIN_ANCHORS = 2
    private const val UNNAMED_HINT = "В прошлом ответе ни у одной реплики не был указан speaker, хотя в ремарках этого " +
        "фрагмента говорящие названы по имени. Для каждой реплики, где говорящий из characters ясен по ремарке, по " +
        "обращению или по очерёдности диалога двух собеседников, укажи speaker = id. Эпизодическим лицам без id speaker " +
        "не указывай; реплики рассказчика оставь author. Верни диапазоны исходных units, не переписывай текст."

    /** Runs [batches] through [ask] (one at a time; an answer that cannot be parsed counts its paragraphs as failed). */
    fun mark(paragraphs: List<EpubBook.Paragraph>, batches: List<Batch>, pkg: BookPackage, ask: (Batch) -> String,
             progress: (Int, Int) -> Unit = { _, _ -> }, check: () -> Unit = {}): Result {
        val plans = arrayOfNulls<List<VoiceRoleText>>(paragraphs.size)
        val castCache = HashMap<String, BookPackage.Cast>()
        fun castOf(section: String): BookPackage.Cast = castCache.getOrPut(section) {
            enriched(pkg.castOf(section) ?: BookPackage.Cast(emptyList(), emptyList(), emptyList()), pkg.entities)
        }
        val fpCache = HashMap<Int, Boolean>()
        fun isFirstPerson(sectionIndex: Int): Boolean = fpCache.getOrPut(sectionIndex) {
            firstPerson(paragraphs.filter { it.section == sectionIndex }.map { it.text })
        }
        var marked = 0; var failed = 0; var unnamedRetried = 0
        // Оформление реплик определяется один раз по всей книге: тире, дефис или кавычки.
        val style = DialogueStyle.detect(paragraphs.map { it.text })
        com.brahmadeo.supertonic.tts.utils.DiagLog.i("Books", "Оформление реплик: ${style.describe()}")
        val queue = ArrayDeque<Batch>(batches)
        var doneBatches = 0
        var totalBatches = batches.size
        while (queue.isNotEmpty()) {
            val batch = queue.removeFirst()
            check(); progress(doneBatches, totalBatches)
            val texts = batch.paragraphs.map { paragraphs[it].text }
            val cast = castOf(batch.section)
            val firstIdx = batch.paragraphs.first()
            val hasTaggedBefore = (0 until firstIdx).any { paragraphs[it].section == paragraphs[firstIdx].section && plans[it] != null }
            val prompt = if (hasTaggedBefore) {
                runCatching {
                    JSONObject(batch.prompt).put("context_before", contextBefore(paragraphs, plans, firstIdx)).toString()
                }.getOrDefault(batch.prompt)
            } else batch.prompt
            val effectiveBatch = if (prompt === batch.prompt) batch else batch.copy(prompt = prompt)
            var split = false
            val result = runCatching { VoiceRoleProtocol.parseValidated(ask(effectiveBatch), texts, BookContext(0, batch.section, cast, emptyMap())).toMutableList() }
                .getOrElse { e ->
                    if (e is java.util.concurrent.CancellationException) throw e
                    if (e is com.brahmadeo.supertonic.tts.llm.LlmProviders.CloudOutputLimitException && batch.paragraphs.size > 1) {
                        val mid = batch.paragraphs.size / 2
                        val secIdx = paragraphs[firstIdx].section
                        val ctx = BookContext(0, batch.section, cast, emptyMap())
                        val fp = isFirstPerson(secIdx)
                        val right = batch.paragraphs.subList(mid, batch.paragraphs.size)
                        val left = batch.paragraphs.subList(0, mid)
                        queue.addFirst(Batch(batch.section, right, VoiceRoleProtocol.prompt(right.map { paragraphs[it].text }, contextBefore(paragraphs, plans, right.first()), ctx, fp)))
                        queue.addFirst(Batch(batch.section, left, VoiceRoleProtocol.prompt(left.map { paragraphs[it].text }, contextBefore(paragraphs, plans, left.first()), ctx, fp)))
                        totalBatches++
                        split = true
                    }
                    MutableList<List<VoiceRoleText>?>(texts.size) { null }
                }
            if (split) continue
            val named = renamed(batch, effectiveBatch, result, texts, cast, style, ask)
            if (named != null) { result.indices.forEach { result[it] = named[it] }; unnamedRetried++ }
            doneBatches++
            // Narration sent along for context is the author's anyway: only the lines are kept and counted.
            for ((k, plan) in result.withIndex()) {
                val i = batch.paragraphs[k]
                if (!mayHaveSpeech(paragraphs[i].text)) continue
                if (plan == null) failed++ else { marked++; plans[i] = plan }
            }
        }
        // In a large dialogue batch a model can overlook recalled speech without dashes, even with an explicit
        // speech tag. Review only those otherwise-author paragraphs in isolation, retaining the preceding context.
        // This remains an LLM decision: indirect speech must not be turned into a character's line by a regexp.
        val review = paragraphs.indices.filter { i ->
            !ReplyIndex.isDialogue(paragraphs[i].text) && speechReport.containsMatchIn(paragraphs[i].text) &&
                plans[i]?.all { it.role == com.brahmadeo.supertonic.tts.llm.VoiceRole.AUTHOR } == true
        }
        for ((n, i) in review.withIndex()) {
            check(); progress(totalBatches + n, totalBatches + review.size)
            val p = paragraphs[i]
            val section = pkg.sections.getOrNull(p.section)?.id ?: continue
            val cast = castOf(section)
            val context = BookContext(0, section, cast, emptyMap())
            val before = contextBefore(paragraphs, plans, i)
            val firstPerson = isFirstPerson(p.section)
            val prompt = JSONObject(VoiceRoleProtocol.prompt(listOf(p.text), before, context, firstPerson))
                .put("review", "Проверь отдельно слова персонажа без тире и кавычек. Ремарка вроде «сказала она» или «сказал Иван» может стоять внутри вспоминаемой прямой речи: слова перед ремаркой и её продолжение принадлежат говорящему, сама ремарка и окружающее повествование — автору. First_person относится только к рассказчику, не к другим персонажам в его воспоминаниях. Если это косвенная речь или пересказ, оставь author. Верни диапазоны исходных units, не переписывай текст.")
                .toString()
            val corrected = runCatching {
                VoiceRoleProtocol.parseValidated(ask(Batch(section, listOf(i), prompt)), listOf(p.text), context).singleOrNull()
            }.getOrElse { e -> if (e is java.util.concurrent.CancellationException) throw e; null }
            if (corrected != null) plans[i] = corrected
        }
        progress(totalBatches + review.size, totalBatches + review.size)
        if (unnamedRetried > 0) com.brahmadeo.supertonic.tts.utils.DiagLog.i("Books",
            "Разметка: пакетов без имён говорящих переспрошено и принято — $unnamedRetried")
        // Опоры ремарок без модели (ReplyAnchors: «— …, — сказала Марсия»; на замере 100 % точности): ответ облака,
        // противоречащий ремарке, облако перепроверяет с подсказкой; названный в ремарке говорящий побеждает.
        var anchorAsked = 0; var anchorFixed = 0; var anchorForced = 0; var anchorFilled = 0
        for (i in paragraphs.indices) {
            val p = paragraphs[i]
            if (!ReplyIndex.isDialogue(p.text) || plans[i] == null) continue
            val section = pkg.sections.getOrNull(p.section)?.id ?: continue
            val cast = castOf(section).takeIf { it.characters.isNotEmpty() } ?: continue
            val persons = cast.characters.map { ReplyAnchors.Person(it.id, it.gender, it.forms + it.name) }
            val anchor = ReplyAnchors.of(p.text, persons, style)
            // Облако дало реплику «мужчина/женщина» без имени, а ремарка прямо называет говорящего того же пола:
            // имя ставится сразу, без запроса. Иначе все такие реплики читает один общий голос «прочих».
            val filled = ReplyAnchors.fillUnnamed(plans[i]!!, anchor, persons)
            if (filled != null) { plans[i] = filled; anchorFilled++; continue }
            if (!ReplyAnchors.conflicts(plans[i], anchor, persons)) continue
            check(); anchorAsked++
            val context = BookContext(0, section, cast, emptyMap())
            val before = contextBefore(paragraphs, plans, i)
            val firstPerson = isFirstPerson(p.section)
            val prompt = JSONObject(VoiceRoleProtocol.prompt(listOf(p.text), before, context, firstPerson))
                .put("review", ReplyAnchors.hint(anchor, cast.characters.associate { it.id to it.name })).toString()
            val corrected = runCatching {
                VoiceRoleProtocol.parseValidated(ask(Batch(section, listOf(i), prompt)), listOf(p.text), context).singleOrNull()
            }.getOrElse { e -> if (e is java.util.concurrent.CancellationException) throw e; null }
            if (corrected != null && !ReplyAnchors.conflicts(corrected, anchor, persons)) { plans[i] = corrected; anchorFixed++ }
            else if (anchor.speaker != null) { plans[i] = ReplyAnchors.enforce(corrected ?: plans[i]!!, anchor, persons); anchorForced++ }
        }
        if (anchorAsked > 0 || anchorFilled > 0) com.brahmadeo.supertonic.tts.utils.DiagLog.i("Books",
            "Опоры ремарок: имя по ремарке $anchorFilled, перепроверено $anchorAsked, исправлено облаком $anchorFixed, по ремарке $anchorForced")
        // Local rules supply missing model answers only. A validated AUTHOR span may be a first-person
        // narrator or an inline remark; overriding it also loses same-gender character identities.
        val local = com.brahmadeo.supertonic.tts.llm.LocalSpeakers()
        // «Я» в повествовании: тогда «— сказал я» — автор, а не персонаж (как и при чтении без книги).
        val sectionsFirstPerson = HashMap<Int, Boolean>()
        for (p in paragraphs) sectionsFirstPerson.getOrPut(p.section) { isFirstPerson(p.section) }
        // Книга от первого лица: реплики рассказчика читает голос рассказчика, а не отдельный персонаж. Модель
        // делает это непоследовательно («— сказал я» — автор, а короткий ответ без ремарки — уже персонаж).
        // Ремарки по всей книге, а не по части состава: рассказчик «я» своим именем в ремарках не назван нигде.
        // Иначе герой вставного письма или рассказа («я» в трети абзацев главы) в части, где у него нет ремарок,
        // принимается за рассказчика и теряет свой голос.
        val bookSpeakers = ReplyRepair.bookSpeakers(pkg.casts)
        for ((s, fp) in sectionsFirstPerson) {
            if (!fp) continue
            val cast = pkg.sections.getOrNull(s)?.id?.let { castOf(it) } ?: continue
            val rows = paragraphs.indices.filter { paragraphs[it].section == s }
            val narrator = ReplyRepair.narrator(bookSpeakers, rows.map { plans[it] },
                cast.characters.associate { it.id to it.gender }, ReplyRepair.narratorGender(rows.map { paragraphs[it].text })) ?: continue
            var fixed = 0
            for (i in rows) ReplyRepair.toNarrator(plans[i], narrator)?.let { plans[i] = it; fixed++ }
            com.brahmadeo.supertonic.tts.utils.DiagLog.i("Books",
                "Первое лицо: реплики рассказчика «$narrator» отданы рассказчику в $fixed абзацах")
        }
        // Продолжение ремарки до нового тире — автор, а не персонаж («— говорила Анна, идя по дорожке.»).
        var tails = 0
        for (i in paragraphs.indices) ReplyRepair.remarkTail(paragraphs[i].text, plans[i])?.let { plans[i] = it; tails++ }
        if (tails > 0) com.brahmadeo.supertonic.tts.utils.DiagLog.i("Books", "Разметка: продолжений ремарки отдано автору — $tails")
        // Вторая цитата после внутренней ремарки — тому же говорящему, что и первая.
        var repaired = 0
        for (i in paragraphs.indices) ReplyRepair.afterRemark(paragraphs[i].text, plans[i])?.let { plans[i] = it; repaired++ }
        if (repaired > 0) com.brahmadeo.supertonic.tts.utils.DiagLog.i("Books", "Разметка: продолжений реплики после ремарки — $repaired")
        var section = -1
        val builder = ReplyIndex.Companion.Builder()
        for ((i, p) in paragraphs.withIndex()) {
            if (p.section != section) { section = p.section; local.reset() }
            val cast = pkg.sections.getOrNull(p.section)?.id?.let { castOf(it) }
            val persons = cast?.characters?.map {
                com.brahmadeo.supertonic.tts.llm.LocalSpeakers.Person(it.id, it.gender, it.forms)
            }.orEmpty()
            val localPlan = if (ReplyIndex.isDialogue(p.text)) runCatching {
                local.plan(p.text, persons, sectionsFirstPerson[p.section] ?: false)
            }.getOrNull() else null
            builder.add(p.text, merge(plans[i], localPlan))
        }
        com.brahmadeo.supertonic.tts.utils.DiagLog.i("Books",
            "Разметка: абзацев=${paragraphs.size} размечено=$marked без_ответа=$failed окон=${builder.size} спорных=${builder.clashes} " +
            "с_первым_лицом=${sectionsFirstPerson.count { it.value }}")
        val (codes, index) = builder.export()
        return Result(JSONObject().put("algorithm", ReplyIndex.ALGORITHM).put("codes", JSONArray(codes)).put("index", index),
            marked, failed, builder.size)
    }
}
