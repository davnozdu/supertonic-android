package com.brahmadeo.supertonic.tts.books.prepare

import com.brahmadeo.supertonic.tts.llm.VoiceRole
import com.brahmadeo.supertonic.tts.llm.VoiceRoleText

/**
 * Две правки разметки реплик, которые не зависят от книги и её персонажей (только структура реплик и текст):
 *
 * 1. Книга от первого лица. Рассказчик говорит «я», поэтому в ремарках его никто не называет говорящим
 *    («— сказал Ларри» в такой книге не пишут), и модель то отдаёт его реплики автору, то заводит для них
 *    отдельного персонажа — один человек начинает звучать двумя голосами. Рассказчик узнаётся так: его ни
 *    разу не назвали говорящим в ремарке, а реплик модель размечает у него заметно больше, чем у любого
 *    другого персонажа с тем же признаком. Тогда всё, что модель отдала этому персонажу, читает голос
 *    рассказчика.
 *
 * 2. Вторая цитата после внутренней ремарки («— Выдержит! — ответила она уверенно. — Я легче тебя!»)
 *    принадлежит тому же говорящему, что и первая: модель иногда оставляет продолжение автору, и тогда
 *    посреди реплики звучит другой голос.
 *
 * Обе правки только переносят уже размеченные слова: текст не переписывается, разбиение остаётся прежним.
 */
object ReplyRepair {

    /** Глаголы речи, которыми в русской прозе вводят ремарку. Нужны, чтобы отличить ремарку от повествования. */
    private val speech = Regex("(?iu)\\b(?:сказал|сказала|сказали|говорил|говорила|проговорил|проговорила|произнёс|произнесла|" +
        "промолвил|промолвила|пробормотал|пробормотала|пробурчал|пробурчала|прошептал|прошептала|шепнул|шепнула|" +
        "крикнул|крикнула|закричал|закричала|воскликнул|воскликнула|спросил|спросила|ответил|ответила|" +
        "заметил|заметила|возразил|возразила|добавил|добавила|продолжил|продолжила|перебил|перебила|" +
        "повторил|повторила|усмехнулся|усмехнулась|улыбнулся|улыбнулась|вздохнул|вздохнула|" +
        "буркнул|буркнула|парировал|парировала|позвал|позвала|писал|писала|процедил|процедила|" +
        "рявкнул|рявкнула|отозвался|отозвалась|подхватил|подхватила|спохватился|спохватилась)\\b")

    /**
     * Кто из персонажей — рассказчик книги от первого лица, или null, когда это не определить.
     *
     * [speakers]: сколько раз персонажа назвали говорящим в ремарке (у рассказчика всегда 0 — он говорит «я»).
     * [plans]: разметки всех абзацев раздела.
     */
    /** Пол рассказчика по прошедшему времени после «я» («я подошёл» / «я подошла»): известен, только если таких мест
     * не меньше 10 и один род преобладает впятеро («Карниз»: 121 м / 1 ж; «Земляничная весна»: 29 / 0). */
    fun narratorGender(texts: List<String>): String? {
        var m = 0; var f = 0
        for (t in texts) for (x in firstPersonVerb.findAll(t)) if (x.groupValues[2] == "ла" || x.groupValues[2] == "лась") f++ else m++
        return when { m + f < 10 -> null; m >= 5 * f -> "m"; f >= 5 * m -> "f"; else -> null }
    }
    private val firstPersonVerb = Regex("(?iu)(?<![\\p{L}])я(?:\\s+[а-яё]+){0,2}?\\s+([а-яё]+?)(л|ла|лся|лась)(?![\\p{L}])")

    /** [genders]: пол персонажей; [narratorGender]: пол рассказчика по тексту — персонаж другого пола рассказчиком быть
     * не может («Карниз»: реплики Марсии отдавались рассказчику Стэну). */
    /** Remarks («— сказал X») of each character summed over all parts of the book's cast. */
    fun bookSpeakers(casts: List<com.brahmadeo.supertonic.tts.books.BookPackage.Cast>): Map<String, Int> {
        val out = HashMap<String, Int>()
        for (c in casts) for (ch in c.characters) out.merge(ch.id, ch.speaker, Int::plus)
        return out
    }

    fun narrator(speakers: Map<String, Int>, plans: List<List<VoiceRoleText>?>,
                 genders: Map<String, String> = emptyMap(), narratorGender: String? = null): String? {
        val count = LinkedHashMap<String, Int>()
        for (plan in plans) for (part in plan.orEmpty()) {
            if (part.role == VoiceRole.AUTHOR) continue
            val who = part.character?.takeIf { it.isNotBlank() } ?: continue
            count[who] = (count[who] ?: 0) + 1
        }
        val candidates = count.entries.filter { (speakers[it.key] ?: 0) == 0 }
            .filter { narratorGender == null || genders[it.key] !in listOf("m", "f") || genders[it.key] == narratorGender }
            .sortedByDescending { it.value }
        val best = candidates.firstOrNull() ?: return null
        if (best.value < 2) return null
        // Двое «неназванных» с равным числом реплик — это не рассказчик, а неизвестно что: не угадываем.
        val runner = candidates.getOrNull(1)
        if (runner != null && best.value < runner.value * 2) return null
        return best.key
    }

    /** Все реплики персонажа [id] отдаются рассказчику; null — менять нечего. */
    fun toNarrator(plan: List<VoiceRoleText>?, id: String): List<VoiceRoleText>? {
        plan ?: return null
        if (plan.none { it.character == id && it.role != VoiceRole.AUTHOR }) return null
        return plan.map { part ->
            if (part.character == id && part.role != VoiceRole.AUTHOR) VoiceRoleText(part.text, VoiceRole.AUTHOR) else part
        }
    }

    /**
     * Продолжение ремарки — голосом автора. В абзаце-диалоге (начинается с тире) прямая речь после ремарки
     * возобновляется только новым тире: «— Как хорошо! — говорила Анна, идя по дорожке. — Посидим?». Если голос
     * персонажа начат сразу после авторской части без тире или кавычки, всё до ближайшего тире — слова автора
     * (облако иногда относит «идя по дорожке» к реплике). null — менять нечего.
     */
    fun remarkTail(text: String, plan: List<VoiceRoleText>?): List<VoiceRoleText>? {
        plan ?: return null
        if (plan.size < 2) return null
        val head = text.trimStart()
        if (head.isEmpty() || head[0] !in DASHES) return null
        val out = ArrayList<VoiceRoleText>(plan.size + 1)
        var changed = false
        for (part in plan) {
            val previous = out.lastOrNull()
            val lead = part.text.trimStart()
            if (part.role == VoiceRole.AUTHOR || previous == null || previous.role != VoiceRole.AUTHOR ||
                lead.isEmpty() || lead[0] in DASHES || lead[0] in OPENERS) { out += part; continue }
            val cut = dashAt(part.text)
            val narration = if (cut < 0) part.text else part.text.substring(0, cut)
            out[out.size - 1] = VoiceRoleText(previous.text + narration, VoiceRole.AUTHOR, previous.character, previous.voice)
            if (cut >= 0) out += VoiceRoleText(part.text.substring(cut), part.role, part.character, part.voice)
            changed = true
        }
        if (!changed) return null
        return out.takeIf { parts -> parts.joinToString("") { it.text } == text }
    }

    private const val DASHES = "—–-"
    private const val OPENERS = "«„\"“"

    /** Index of the first speech dash (an em/en dash, or a hyphen between spaces) after a space; -1 if none. */
    private fun dashAt(chunk: String): Int {
        for (i in 1 until chunk.length) {
            val c = chunk[i]
            if (!chunk[i - 1].isWhitespace()) continue
            if (c == '—' || c == '–' || (c == '-' && i + 1 < chunk.length && chunk[i + 1].isWhitespace())) return i
        }
        return -1
    }

    /**
     * Вторая (и дальнейшие) цитаты после внутренней ремарки в том же абзаце — голосом первого говорящего.
     * Меняем только часть ремарки ПОСЛЕ тире, когда она сама уже кончилась: перед тире стоит законченное
     * предложение с глаголом речи, а после — слова без глагола речи (значит, это продолжение реплики, а не
     * новая ремарка и не повествование).
     */
    fun afterRemark(text: String, plan: List<VoiceRoleText>?): List<VoiceRoleText>? {
        plan ?: return null
        if (plan.size < 2) return null
        val head = text.trimStart()
        if (head.isEmpty() || (head[0] != '—' && head[0] != '–' && head[0] != '-')) return null
        val out = ArrayList<VoiceRoleText>(plan.size + 2)
        var speaker: VoiceRoleText? = null
        var changed = false
        for (part in plan) {
            if (part.role != VoiceRole.AUTHOR) {
                if (part.character != null) speaker = part
                out += part
                continue
            }
            val previous = speaker
            if (previous == null) { out += part; continue }
            val split = splitAfterRemark(part.text)
            if (split == null) { out += part; continue }
            out += VoiceRoleText(split.first, VoiceRole.AUTHOR)
            out += VoiceRoleText(split.second, previous.role, previous.character, previous.voice)
            changed = true
        }
        if (!changed) return null
        return out.takeIf { parts -> parts.joinToString("") { it.text } == text }
    }

    /** «— ремарка. — Продолжение» → («— ремарка.», «— Продолжение»), иначе null. */
    private fun splitAfterRemark(chunk: String): Pair<String, String>? {
        var i = 1
        while (i < chunk.length) {
            val c = chunk[i]
            val dash = c == '—' || c == '–' || (c == '-' && chunk[i - 1].isWhitespace() && i + 1 < chunk.length && chunk[i + 1].isWhitespace())
            if (!dash) { i++; continue }
            val before = chunk.substring(0, i)
            val after = chunk.substring(i)
            val beforeTrim = before.trimEnd()
            val speechAfter = after.trimStart('—', '–', '-', ' ')
            if (beforeTrim.isNotEmpty() && beforeTrim.last() in ".!?…" && speech.containsMatchIn(beforeTrim) &&
                speechAfter.length > 1 && !speech.containsMatchIn(after) && ':' !in speechAfter) {
                val first = speechAfter.first()
                // Речь начинается с заглавной буквы или с кавычки; строчное слово после тире — это повествование.
                if (first.isUpperCase() || first == '«' || first == '„' || first == '"') return before to after
            }
            i++
        }
        return null
    }
}
