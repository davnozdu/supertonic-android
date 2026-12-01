package com.brahmadeo.supertonic.tts.books.prepare

import org.json.JSONArray
import org.json.JSONObject

/**
 * «Сначала на телефоне»: состав персонажей одной части книги, собранный без облака, в том же JSON, что отвечает
 * облако ([CastPrompts] main). В [CastPipeline] это первый голос: облако отвечает тем же промптом, и если его
 * группировка совпала с локальной, голосование решено одним облачным запросом; иначе ещё один ответ и большинство.
 * Без облака книга получает этот состав, а не «все в прочих».
 *
 * Правила (осторожные: сомнение — отдельный персонаж или «прочие», решит облако):
 * - персонажи только из имён: обращения без имени, семьи, описания («черномазый») и автор книги — в «прочие»;
 * - сначала склейка, потом решение «человек ли это» по всей группе: группа без реплик, которую GLiNER почти
 *   не считает человеком ([personShare] — доля упоминаний, помеченных персоной), или упомянутая один раз, —
 *   в «прочие»; редкая форма уверенного персонажа («Малхолланд» при «Кристофере Малхолланде») остаётся;
 * - одиночное имя или фамилия клеится к единственному многословному имени с этим словом (или к явно
 *   преобладающему, [DOMINANT]); если таких имён несколько примерно поровну («Иван» при «Иван Федорович» и
 *   «Иван Петрович») — не клеится; одно отчество не клеит
 *   (братья и сёстры с одним отчеством);
 * - два многословных имени клеятся, если одно целиком входит в другое или у них два общих слова.
 */
object LocalCast {
    /** Ниже этой доли упоминаний «человеком по GLiNER» кандидат без ремарок не персонаж. */
    const val MIN_PERSON_SHARE = 0.25
    /** Одиночное имя клеится к владельцу, который упомянут хотя бы во столько раз чаще всех остальных вместе. */
    const val DOMINANT = 3
    /** Группа без реплик и с меньшим числом упоминаний — не персонаж, а упоминание. */
    const val MIN_MENTIONS = 2

    private fun sortedWords(s: String) = s.lowercase().replace('ё', 'е').split(' ', '-').filter { it.isNotBlank() }.sorted().joinToString(" ")

    fun propose(r: BookPreparationPlan.Request, author: String = "", personShare: (NameCandidates.Candidate) -> Double? = { null }): JSONObject {
        // Автор книги («Стивен Кинг», «Кинг Стивен») — не персонаж: слова в любом порядке.
        val authorKey = sortedWords(author)
        val names = r.candidates.filter { c -> c.kind == "name" && !c.descriptor && (authorKey.isEmpty() || sortedWords(c.key) != authorKey) }
        val words = names.associateWith { it.key.split(' ').filter { w -> w.isNotBlank() } }
        val parent = HashMap<String, String>().apply { names.forEach { put(it.id, it.id) } }
        fun root(x: String): String { var y = x; while (parent[y] != y) { parent[y] = parent.getValue(parent.getValue(y)); y = parent.getValue(y) }; return y }
        fun union(a: String, b: String) { val ra = root(a); val rb = root(b); if (ra != rb) parent[ra] = rb }

        val multi = names.filter { words.getValue(it).size > 1 }
        // Многословные: одно входит в другое («лев николаевич» ⊂ «лев николаевич мышкин») или два общих слова.
        for (i in multi.indices) for (j in i + 1 until multi.size) {
            val a = words.getValue(multi[i]).toSet(); val b = words.getValue(multi[j]).toSet()
            if (a.containsAll(b) || b.containsAll(a) || (a intersect b).size >= 2) union(multi[i].id, multi[j].id)
        }
        // Одиночные: к единственному владельцу слова среди многословных (после их склейки).
        for (c in names) {
            val w = words.getValue(c)
            if (w.size != 1) continue
            val onlyPatronymic = (c.roles["Patr"] ?: 0) > 0 && (c.roles["Name"] ?: 0) == 0 && (c.roles["Surn"] ?: 0) == 0
            if (onlyPatronymic) continue
            // Владельцы — уже склеенные группы многословных имён с этим словом, с их упоминаниями.
            val owners = multi.filter { w[0] in words.getValue(it) }.groupBy { root(it.id) }
                .mapValues { (_, g) -> g.sumOf { it.count } }.entries.sortedByDescending { it.value }
            if (owners.isEmpty()) continue
            // Единственный владелец или явно преобладающий (втрое чаще всех прочих вместе: «Левша Руджеро» при
            // случайном «Левша Конте»); иначе слово неоднозначно и остаётся отдельно.
            val rest = owners.drop(1).sumOf { it.value }
            if (owners.size == 1 || owners[0].value >= DOMINANT * rest) union(c.id, owners[0].key)
        }

        // Кто человек, решается по всей группе после склейки: редкая форма («Малхолланд») остаётся, если группа —
        // уверенный человек. Группа без реплик, упомянутая один раз («Наполеон» для сравнения), — в «прочие».
        val groups = names.groupBy { root(it.id) }.values
            .filter { g ->
                val mentions = g.sumOf { it.count }
                if (g.any { it.speaker > 0 }) return@filter true
                if (mentions < MIN_MENTIONS) return@filter false
                val shares = g.mapNotNull { c -> personShare(c)?.let { it * c.count } }
                shares.isEmpty() || shares.sum() / mentions >= MIN_PERSON_SHARE
            }
            .map { members -> members.sortedWith(compareByDescending<NameCandidates.Candidate> { it.key.split(' ').size }.thenByDescending { it.count }) }
            .sortedByDescending { g -> g.sumOf { it.count + 3 * it.speaker } }
        val usedIds = HashSet<String>()
        val characters = JSONArray()
        for (g in groups) {
            val main = g.first()
            val gender = g.map { it.genderSource() }.filter { it.first != "?" }
                .groupingBy { it.first }.eachCount().maxByOrNull { it.value }?.key ?: "?"
            var id = slug(main.display).ifEmpty { "person" }
            val base = id; var n = 2
            while (!usedIds.add(id)) id = "${base}_${n++}"
            // Первым — самый надёжный кандидат (самое частое имя), как требует промпт облака.
            val refs = g.sortedByDescending { it.count }.map { it.id }
            characters.put(JSONObject().put("id", id).put("name", main.display).put("gender", gender).put("candidates", JSONArray(refs)))
        }
        val placed = groups.flatten().map { it.id }.toSet()
        return JSONObject().put("characters", characters).put("other", JSONArray(r.candidates.map { it.id }.filter { it !in placed }))
            .put("local", true)
    }

    private val LATIN = mapOf('а' to "a", 'б' to "b", 'в' to "v", 'г' to "g", 'д' to "d", 'е' to "e", 'ё' to "e", 'ж' to "zh", 'з' to "z",
        'и' to "i", 'й' to "y", 'к' to "k", 'л' to "l", 'м' to "m", 'н' to "n", 'о' to "o", 'п' to "p", 'р' to "r", 'с' to "s", 'т' to "t",
        'у' to "u", 'ф' to "f", 'х' to "kh", 'ц' to "ts", 'ч' to "ch", 'ш' to "sh", 'щ' to "shch", 'ъ' to "", 'ы' to "y", 'ь' to "",
        'э' to "e", 'ю' to "yu", 'я' to "ya")

    /** Латинский идентификатор персонажа из имени: «Настасья Филипповна» → nastasya_filippovna. */
    fun slug(name: String): String = buildString {
        for (ch in name.lowercase()) when {
            ch in LATIN -> append(LATIN.getValue(ch))
            ch in 'a'..'z' || ch in '0'..'9' -> append(ch)
            else -> if (isNotEmpty() && last() != '_') append('_')
        }
    }.trim('_').take(40)
}
