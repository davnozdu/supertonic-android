package com.brahmadeo.supertonic.tts.books.prepare

import com.brahmadeo.supertonic.tts.llm.VoiceRole
import com.brahmadeo.supertonic.tts.llm.VoiceRoleText

/**
 * Опоры разметки реплик из самой ремарки, без модели: «— …, — сказала Марсия» → говорит Марсия, женщина.
 * Замер на 338 репликах с облачной разметкой (4 книги + «Идиот», гл. 1–2): кто говорит — покрытие 7 %, точность
 * 100 %; пол по прошедшему времени глагола речи — покрытие 22 %, точность 100 %. Ответ облака, противоречащий
 * опоре, перепроверяется облаком с подсказкой ([ReplyMarking]); названный в ремарке говорящий побеждает.
 */
object ReplyAnchors {
    data class Person(val id: String, val gender: String, val forms: List<String>)
    /** [speaker]: id персонажа, названного в ремарке; [gender]: "m"/"f" по глаголу речи. */
    data class Anchor(val speaker: String?, val gender: String?) { val empty get() = speaker == null && gender == null }

    private const val STEMS = "сказа|спроси|ответи|прошепта|шепну|крикну|закрича|воскликну|вскрича|проговори|произнес|произнёс|" +
        "добави|повтори|пробормота|замети|возрази|подтверди|переби|продолжа|отозва|буркну|промолви|молви|поясни|объясни|" +
        "согласи|спрашива|отвеча|крича|шепта|бормота|усмехну|рассмея|вздохну|процеди|выдохну|позва|окликну|приказа|попроси|" +
        "предложи|сообщи|объяви"
    private val verb = Regex("(?iu)(?<![\\p{L}])(?:$STEMS)\\p{L}*?(л|ла|ло|ли|лся|лась)(?![\\p{L}])")
    private val nameAfter = Regex("(?u)(?<![\\p{L}])(?:$STEMS)\\p{L}*?(?:л|ла|лся|лась)\\s+([А-ЯЁ][а-яё-]+)")
    private val nameBefore = Regex("(?u)([А-ЯЁ][а-яё-]+)\\s+(?:\\p{L}+\\s+)?(?:$STEMS)\\p{L}*?(?:л|ла|лся|лась)(?![\\p{L}])")
    private val dash = Regex("\\s—\\s")

    /** Ремарки абзаца: куски между тире после реплики (нечётные части «— реплика — ремарка — реплика»). */
    fun remarks(text: String, style: DialogueStyle = DialogueStyle.DASH): String {
        // Любое тире реплики («—», «–», «―», «--», дефис с пробелами) приводится к одному виду.
        val t = DASH_LEAD.replaceFirst(DASH_INSIDE.replace(text, " — "), "—")
        val parts = dash.split(t)
        if (parts.size > 1) return parts.filterIndexed { i, _ -> i % 2 == 1 }.joinToString(" ")
        // Реплики в кавычках без тире: «Иди», сказал Иван. Ремарка — всё вне кавычек, но только у абзаца,
        // который начинается с кавычки, и только в книге, где так оформлены реплики (иначе вывеска «…» в
        // повествовании дала бы ложную ремарку).
        if (style.kind == DialogueStyle.Kind.QUOTES && QUOTE_LEAD.containsMatchIn(t)) {
            val outside = QUOTED.replace(t, " ").trim()
            if (outside.length < t.trim().length) return outside
        }
        return ""
    }
    private val DASH_LEAD = Regex("^[\\s\\p{Z}]*(?:--?|[‐‑‒–—―−])(?=[\\s\\p{Z}])")
    private val DASH_INSIDE = Regex("(?<=\\S)[\\s\\p{Z}]+(?:--?|[‐‒–—―−])[\\s\\p{Z}]+")
    private val QUOTE_LEAD = Regex("^[\\s\\p{Z}]*[«„“\"]")
    private val QUOTED = Regex("«[^«»]*»|„[^„“”]*[“”]|“[^“”]*”|\"[^\"]*\"")

    fun of(text: String, cast: List<Person>, style: DialogueStyle = DialogueStyle.DASH): Anchor {
        val r = remarks(text, style)
        if (r.isBlank()) return Anchor(null, null)
        val gender = verb.find(r)?.groupValues?.get(1)?.let { if (it == "ла" || it == "лась") "f" else if (it == "л" || it == "лся") "m" else null }
        val speaker = sequenceOf(nameAfter, nameBefore).mapNotNull { rx -> rx.find(r)?.groupValues?.get(1)?.let { owner(it, cast) } }.firstOrNull()
        return Anchor(speaker, gender)
    }

    private fun key(s: String) = s.lowercase().replace('ё', 'е')
    /** Персонаж, у которого есть эта форма (целиком или словом формы); несколько — неизвестно. */
    fun owner(word: String, cast: List<Person>): String? {
        val w = key(word)
        val hits = cast.filter { p -> p.forms.any { f -> key(f) == w || w in key(f).split(' ') } }.map { it.id }.distinct()
        return hits.singleOrNull()
    }

    /** Ответ облака противоречит опоре: говорит не тот, кто назван, или пол говорящих не тот. */
    fun conflicts(plan: List<VoiceRoleText>?, anchor: Anchor, cast: List<Person>): Boolean {
        if (plan == null || anchor.empty) return false
        val speaking = plan.filter { it.role != VoiceRole.AUTHOR }
        if (anchor.speaker != null) return speaking.isEmpty() || speaking.any { it.character != null && it.character != anchor.speaker }
        val g = anchor.gender ?: return false
        if (speaking.isEmpty()) return false
        return speaking.all { s ->
            val sg = s.character?.let { id -> cast.firstOrNull { it.id == id }?.gender } ?: if (s.role == VoiceRole.FEMALE) "f" else "m"
            sg in listOf("m", "f") && sg != g
        }
    }

    /** Модель отдала реплики полу без имени, а ремарка прямо называет говорящего этого пола: имя ставится на
     * безымянные реплики этого пола (роль модели не меняется; именованные реплики и автор не трогаются).
     * null — нечего дополнять. */
    fun fillUnnamed(plan: List<VoiceRoleText>, anchor: Anchor, cast: List<Person>): List<VoiceRoleText>? {
        val id = anchor.speaker ?: return null
        val person = cast.firstOrNull { it.id == id } ?: return null
        val role = when (person.gender) { "f" -> VoiceRole.FEMALE; "m" -> VoiceRole.MALE; else -> return null }
        val speaking = plan.filter { it.role != VoiceRole.AUTHOR }
        // Только когда модель не назвала никого: иначе в абзаце может быть второй говорящий.
        if (speaking.isEmpty() || speaking.any { it.character != null || it.role != role }) return null
        return plan.map { if (it.role == role) it.copy(character = id, voice = null) else it }
    }

    /** Реплики абзаца отдаются названному в ремарке персонажу (роль — по его полу); ремарки остаются автору. */
    fun enforce(plan: List<VoiceRoleText>, anchor: Anchor, cast: List<Person>): List<VoiceRoleText> {
        val id = anchor.speaker ?: return plan
        val person = cast.firstOrNull { it.id == id } ?: return plan
        val role = if (person.gender == "f") VoiceRole.FEMALE else VoiceRole.MALE
        return plan.map { if (it.role == VoiceRole.AUTHOR) it else it.copy(role = role, character = id, voice = null) }
    }

    /** Подсказка облаку при перепроверке. */
    fun hint(anchor: Anchor, names: Map<String, String>): String = buildString {
        append("Проверь, кто произносит реплики этого абзаца. В ремарке автора ")
        if (anchor.speaker != null) append("прямо назван говорящий: ${names[anchor.speaker] ?: anchor.speaker}")
        else append("глагол речи стоит в ${if (anchor.gender == "f") "женском" else "мужском"} роде — говорит ${if (anchor.gender == "f") "женщина" else "мужчина"}")
        append(". Ремарка и повествование — автору. Верни диапазоны исходных units, не переписывай текст.")
    }
}
