package com.brahmadeo.supertonic.tts.cards

import org.json.JSONArray
import org.json.JSONObject

/** Кто говорит: «[голос: женский]», «[голос: мужской 2]» или имя голоса: «[голос: Игорь]». Действует до следующей метки голоса. */
data class CardSpeaker(val kind: Kind?, val name: String = "", /** 0 — без номера. */ val number: Int = 0) {
    /** [ages]: возраст голоса из разметки Skaz, лучший первым. */
    enum class Kind(val label: String, val sex: String, val ages: List<String>) {
        MAN("мужской", "m", listOf("adult", "mature", "young")), WOMAN("женский", "f", listOf("adult", "mature", "young")),
        LAD("парень", "m", listOf("young", "teen")), LASS("девушка", "f", listOf("young", "teen")),
        BOY("мальчик", "m", listOf("child")), GIRL("девочка", "f", listOf("child")),
        GRANDPA("дедушка", "m", listOf("elderly", "mature")), GRANDMA("бабушка", "f", listOf("elderly", "mature"))
    }
    val label get() = (kind?.label ?: name) + if (number > 0) " $number" else ""

    companion object {
        private val form = Regex("\\s*(?:голос|voice)\\s*:\\s*(\\p{L}[\\p{L}\\p{M} ._-]{0,39}?)(?:\\s+([1-9]))?\\s*", RegexOption.IGNORE_CASE)
        fun of(tag: String): CardSpeaker? = form.matchEntire(tag)?.let { m ->
            val name = m.groupValues[1].trim(); val number = m.groupValues[2].toIntOrNull() ?: 0
            val kind = Kind.entries.firstOrNull { it.label == name.lowercase() }
            if (kind != null) CardSpeaker(kind, "", if (number == 1) 0 else number) else CardSpeaker(null, name.replaceFirstChar { it.uppercase() }, number)
        }
        /** Слово из ответа модели: участник записи, а если их не называли — только вид, не имя. */
        fun known(value: String, people: List<CardPerson> = emptyList()) =
            of("голос: ${value.removePrefix("голос:").trim()}")?.takeIf { s -> if (people.isEmpty()) s.kind != null else people.any { it.speaker == s } }
        fun tag(s: CardSpeaker) = "[голос: ${s.label}]"
        fun list() = Kind.entries.joinToString(", ") { it.label }

        /** Общие правила для «написать» и «расставить». */
        const val RULES = """Голоса. Метка [голос: …] ставится перед словами того, кто их говорит, и действует до следующей такой метки.
- Первым говорит тот, от кого поздравление: пол и возраст бери из текста и фактов, иначе по имени. Ничего не известно — начни без метки.
- Поздравляют несколько человек (семья, дети, коллеги, друзья) — раздай им слова по смыслу: каждый говорит о своём, коротко, а конец — быстрыми репликами по очереди.
- Говорит один — основной текст его, но хотя бы одна-две короткие реплики в 2–6 слов отдай другим голосам: гость поддакивает или шутит в ответ, в конце кто-то подхватывает «За друзей!», «С праздником!», «Горько!». Новых фактов в этих репликах нет.
- Голоса, которых нет в фактах, — гости. Они только подхватывают праздник: не называют себя родными, не говорят «мам» или «мы, твои дети», ничего о себе не рассказывают.
- Второй человек того же вида — с номером: «женский 2». Больше четырёх голосов не нужно. Не делай из каждого предложения новый голос.
- Один голос на весь текст — только для личного признания, извинения и печального повода."""
    }
}

/** Участник записи, которого назвал человек: «Мама», «Ребёнок 2». [voice]: выбранный голос или образец; пусто — подобрать по [kind].
 * [note]: что и как он говорит, для нейросети. */
data class CardPerson(val name: String, val kind: CardSpeaker.Kind, val voice: String = "", val note: String = "",
                      /** Как голос назывался в списке. */ val title: String = "") {
    val speaker get() = CardSpeaker.of("голос: $name")
    fun json() = JSONObject().put("name", name).put("kind", kind.label).put("voice", voice).put("note", note).put("title", title)

    companion object {
        const val MAX = 8
        private val guesses = listOf("бабул|бабуш|прабаб|тёщ|тещ|свекров" to CardSpeaker.Kind.GRANDMA, "дедул|дедуш|прадед|тест|свёкор|свекор" to CardSpeaker.Kind.GRANDPA,
            "мам|жен|тёт|тет|сестр|невест|подруг|коллега ж" to CardSpeaker.Kind.WOMAN, "дочк|доч|внучк|девоч" to CardSpeaker.Kind.GIRL,
            "сын|внук|мальч|реб" to CardSpeaker.Kind.BOY).map { (words, kind) -> Regex("^(?:$words)") to kind }
        /** По слову родства; иначе мужской. */
        fun guess(name: String) = name.trim().lowercase().let { n -> CardSpeaker.Kind.entries.firstOrNull { it.label == n } ?: guesses.firstOrNull { it.first.containsMatchIn(n) }?.second ?: CardSpeaker.Kind.MAN }
        /** Имя, которое можно поставить в метку: буквы, пробелы и номер в конце. */
        fun clean(name: String) = name.replace(Regex("[^\\p{L}\\p{M} 0-9-]"), "").replace(Regex("\\s+"), " ").trim().take(30)
        /** «Ребёнок» → «Ребёнок 1», следующий — «Ребёнок 2»; остальные получают номер, только когда имя уже занято. */
        fun free(name: String, taken: List<CardPerson>): String {
            fun busy(n: String) = taken.any { it.speaker == CardSpeaker.of("голос: $n") }
            if (!name.startsWith("Ребёнок") && !busy(name)) return name
            return (if (name.startsWith("Ребёнок")) 1..9 else 2..9).map { "$name $it" }.firstOrNull { !busy(it) } ?: "$name 9"
        }
        fun of(a: JSONArray?): List<CardPerson> = (0 until (a?.length() ?: 0)).mapNotNull { a!!.optJSONObject(it) }.mapNotNull { o ->
            val name = clean(o.optString("name"))
            CardPerson(name, CardSpeaker.Kind.entries.firstOrNull { it.label == o.optString("kind") } ?: guess(name), o.optString("voice").trim().take(260), o.optString("note").trim().take(300), o.optString("title").take(100))
                .takeIf { it.speaker != null }
        }.distinctBy { it.speaker }.take(MAX)
        /** Состав для нейросети: чужих голосов не добавлять. */
        fun rules(people: List<CardPerson>) = buildString {
            appendLine("Голоса. Записывают ровно эти люди, других голосов нет. Каждый говорит хотя бы одну фразу, своими словами по характеру и возрасту, живо, по очереди:")
            for (p in people) appendLine("- ${p.name} (${p.kind.label})${if (p.note.isBlank()) "" else ": ${p.note}"}")
            append("Метка [голос: имя] ставится перед словами говорящего и действует до следующей такой метки. Имя пиши точно как в списке. С метки голоса начинается весь текст.")
        }
    }
}
