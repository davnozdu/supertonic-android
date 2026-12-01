package com.brahmadeo.supertonic.tts.gliner

import org.json.JSONArray
import org.json.JSONObject

/**
 * Персонажи и места книги, найденные на устройстве моделью GLiNER2.5 во время подготовки.
 *
 * Модель не решает, кто что говорит — она даёт имена с формами и тип места для каждого абзаца. Этого хватает,
 * чтобы 1) дать разметке реплик полный список персонажей с падежными формами (на «Бабуле» это поднимало точность
 * с 56 % до 94 %) и 2) подсказать разметке сцен, где происходит действие.
 */
object GlinerEntities {
    /** От одного персонажа: как называть в книге, сколько раз встретился и все встреченные формы. */
    data class Person(val name: String, val count: Int, val forms: List<String>, val key: String = name.lowercase().replace('ё', 'е'))
    data class Place(val name: String, val count: Int)

    data class Result(
        val persons: List<Person>,
        val places: List<Place>,
        /** Для каждого абзаца: индексы персонажей и тип места, если модель его назвала. */
        val paragraphs: List<Para>,
        val ms: Long,
        val chunks: Int,
        /** Каждая форма, которую модель пометила персоной (строчными, без фильтров), и сколько раз: по ней
         * локальный состав отличает людей от мест и названий ([com.brahmadeo.supertonic.tts.books.prepare.LocalCast]). */
        val personForms: Map<String, Int> = emptyMap(),
        /** Тип места абзаца по классификатору GLiNER (тем же проходом): номер абзаца → (код акустики, уверенность). */
        val placeTypes: Map<Int, Pair<String, Float>> = emptyMap(),
    ) {
        /** Доля упоминаний [forms] (форма → число), которые модель пометила персоной. */
        fun personShare(forms: Map<String, Int>): Double =
            forms.entries.sumOf { (f, n) -> minOf(n, personForms[f.lowercase()] ?: 0) }.toDouble() / maxOf(1, forms.values.sum())
        /** During extraction the lists hold keys; after [extract] they are indices into [persons] and [places]. */
        data class Para(val index: Int, val persons: List<String>, val place: String?)
    }

    /** Слова, которые модель охотно помечает как «персону», но персонажами не являются. */
    /** Предметы и части помещения: модель помечает их как «место», но сцену они не задают. */
    private val OBJECTS = setOf(
        "окно", "окна", "окне", "ковер", "ковре", "кресло", "кресле", "кресла", "капкан", "капкане",
        "стол", "столе", "стул", "стуле", "кровать", "кровати", "бутылка", "стакан", "сигарета", "чемодан",
        "дверь", "двери", "стена", "стене", "пол", "полу", "потолок", "зеркало", "телефон", "книга", "письмо",
        "деньги", "оружие", "пистолет", "бумаги", "чемодане", "кресла-качалки",
    )
    private val NOISE = setOf(
        "я", "он", "она", "они", "мы", "ты", "вы", "оно", "его", "её", "ее", "их", "мой", "моя", "мои",
        "кто-то", "кто-то ещё", "человек", "люди", "мужчина", "женщина", "девушка", "парень", "старик",
        "старуха", "голос", "бог", "господи", "чёрт", "черт", "мафия", "крестный отец", "госпожа", "господин",
    )

    /**
     * Прогоняет модель по абзацам и собирает персонажей и места.
     * [paragraphs] — тексты в порядке книги; [progress] вызывается после каждого абзаца.
     */
    fun extract(
        extractor: GlinerExtractor,
        paragraphs: List<String>,
        /** Приводит слово к начальной форме («Кресснера» → «кресснер»); null — словарь не знает это слово. */
        normalizer: (String) -> String? = { null },
        progress: (Int, Int) -> Unit = { _, _ -> },
        /** Имена, которые персонажами не считаем: автор книги (сортированные слова в любом порядке). */
        excludePersons: Set<String> = emptySet(),
        /** Сырые ответы модели блоками по [Checkpoint.BLOCK] абзацев: прерванная подготовка продолжает с места. */
        checkpoint: Checkpoint? = null,
    ): Result {
        val started = System.currentTimeMillis()
        val persons = LinkedHashMap<String, MutablePerson>()
        // «Донни» и «Донни Браско» — один человек: имя без фамилии ведёт к уже известной полной форме
        val aliases = HashMap<String, String>()
        val placeCounts = LinkedHashMap<String, Int>()
        val personForms = HashMap<String, Int>()
        val placeTypes = HashMap<Int, Pair<String, Float>>()
        val classCodes = if (extractor.classes == GlinerExtractor.PLACE_LABELS) GlinerExtractor.PLACE_CODES else extractor.classes
        val perParagraph = ArrayList<Result.Para>(paragraphs.size)
        var chunks = 0
        var block: List<Raw>? = null
        val fresh = ArrayList<Raw>(Checkpoint.BLOCK)
        for ((index, text) in paragraphs.withIndex()) {
            val inBlock = index % Checkpoint.BLOCK
            if (inBlock == 0) {
                val size = minOf(Checkpoint.BLOCK, paragraphs.size - index)
                block = checkpoint?.load(index / Checkpoint.BLOCK)?.takeIf { it.size == size }
                fresh.clear()
            }
            val raw = block?.get(inBlock) ?: Raw(
                runCatching { extractor.extract(text) }.getOrDefault(emptyList()), extractor.lastChunks, extractor.lastClass?.copyOf()
            ).also { r ->
                fresh += r
                if (inBlock + 1 == minOf(Checkpoint.BLOCK, paragraphs.size - index + inBlock)) checkpoint?.save(index / Checkpoint.BLOCK, fresh.toList())
            }
            val entities = raw.entities
            chunks += raw.chunks
            val personKeys = ArrayList<String>(2)
            var placeKey: String? = null
            for (entity in entities) {
                when (entity.field) {
                    "персона" -> {
                        val surface = entity.text.trim(',', '.', '—', '«', '»', '(', ')', '!', '?', ':', ';', ' ').trim()
                        if (surface.length < 2) continue
                        personForms.merge(surface.lowercase(), 1, Int::plus)
                        if (surface.lowercase() in NOISE) continue
                        // имена и фамилии пишутся с заглавной; строчные слова модель тоже помечает, но это не персонаж
                        if (!surface.first().isUpperCase()) continue
                        if (excludePersons.isNotEmpty() && sortKey(surface) in excludePersons) continue
                        val words = surface.split(' ').filter { it.isNotBlank() }
                        val key = if (words.size == 1) {
                            // алиас ищется и по падежной форме «Левше» → алиас «левша»
                            val low = words[0].lowercase().replace('ё', 'е')
                            (aliases[low]
                                ?: aliases.entries.firstOrNull { samePerson(it.key, low) }?.value)
                                ?.takeIf { it in persons }
                                ?: personKey(surface, persons.keys, normalizer)
                        }
                        else personKey(surface, persons.keys, normalizer).also {
                            // полное имя запоминаем и по имени: дальше одиночное «Донни» попадёт в того же человека
                            val first = words.first().lowercase().replace('ё', 'е')
                            if (first.length >= 4 && first != it) aliases.putIfAbsent(first, it)
                        }
                        val entry = persons.getOrPut(key) { MutablePerson(surface) }
                        entry.count++
                        entry.forms.add(surface)
                        entry.formsCount[surface] = (entry.formsCount[surface] ?: 0) + 1
                        if (key !in personKeys) personKeys += key
                    }
                    "место" -> {
                        val surface = entity.text.lowercase().trim()
                        if (surface.length < 4 || surface in OBJECTS) continue
                        if (placeKey == null) {
                            placeKey = surface
                            placeCounts[surface] = (placeCounts[surface] ?: 0) + 1
                        }
                    }
                }
            }
            if (personKeys.isNotEmpty() || placeKey != null) perParagraph.add(Result.Para(index, personKeys, placeKey))
            raw.probs?.let { probs ->
                val best = probs.indices.maxByOrNull { probs[it] }
                if (best != null) placeTypes[index] = classCodes.getOrElse(best) { "" } to probs[best]
            }
            progress(index + 1, paragraphs.size)
        }
        // Имя, ставшее алиасом позже, уже успело завести собственную запись: сводим её к полной форме
        // («Левша» и «Левша Руджеро» — один человек).
        val merged = HashMap<String, String>()
        for ((alias, target) in aliases) {
            val from = persons[alias] ?: continue
            if (alias == target || target !in persons) continue
            val to = persons.getValue(target)
            to.count += from.count
            to.forms.addAll(from.forms)
            for ((form, n) in from.formsCount) to.formsCount[form] = (to.formsCount[form] ?: 0) + n
            persons.remove(alias)
            merged[alias] = target
        }
        // «Джек Потрошитель» и «Попрыгунчик Джек» — тот же человек, что «Джек»: записи, у которых есть общая форма,
        // сливаем в самую частую (иначе в карточке два «Джека»).
        joinSharedForms(persons, merged)
        // место не может быть персонажем — ни сам, ни в падежной форме: модель охотно помечает «Марсии» как место
        val personWords = HashSet<String>(persons.keys)
        for (entry in persons.values) for (form in entry.forms) personWords += form.lowercase().replace('ё', 'е')
        placeCounts.keys.retainAll { it !in personWords }
        // одиночное упоминание почти всегда шум («какой-то господин»), в каст идут те, кто встречается дважды
        val keptKeys = persons.entries.filter { it.value.count >= MIN_MENTIONS }.map { it.key }
        val personIndex = keptKeys.withIndex().associate { it.value to it.index }
        val personsOut = keptKeys.map { key ->
            val entry = persons.getValue(key)
            val display = entry.display()
            val forms = listOf(display) + entry.forms.filter { it != display }.take(MAX_FORMS_PER_PERSON - 1)
            Person(display, entry.count, forms, key)
        }
        val sortedPlaces = placeCounts.entries.sortedByDescending { it.value }.map { Place(it.key, it.value) }
        val placeIndex = sortedPlaces.withIndex().associate { it.value.name to it.index }
        val paragraphsOut = perParagraph.mapNotNull { para ->
            // ключи остаются ключами; в индексы их переводит toJson, когда пишет файл книги
            val mapped = para.persons.map { merged[it] ?: it }.filter { it in personIndex }.distinct()
            val where = para.place?.takeIf { it in placeIndex }
            if (mapped.isEmpty() && where == null) null else Result.Para(para.index, mapped, where)
        }
        return Result(personsOut, sortedPlaces, paragraphsOut, System.currentTimeMillis() - started, chunks, personForms, placeTypes)
    }

    /** Падежные окончания: только они позволяют считать две формы одним человеком. */
    private val ENDINGS = setOf(
        "", "а", "я", "у", "ю", "е", "и", "ы", "о", "ой", "ей", "ом", "ем",
        "ам", "ям", "ах", "ях", "ов", "ев", "ью", "ия", "ие", "ии", "ию",
    )

    /**
     * Ключ персонажа: начальная форма из словаря, иначе склейка с уже известной формой по падежному окончанию —
     * «Кресснер» и «Кресснера» это один человек. У составного имени опора на последнее слово: «Джозеф Доминик
     * Пистоне» и «Пистоне» — один человек.
     */
    /** «Стивен Кинг» и «Кинг Стивен» — одно и то же имя: слова по порядку не важны. */
    fun sortKey(name: String): String = name.lowercase().replace('ё', 'е')
        .split(' ').filter { it.isNotBlank() }.sorted().joinToString(" ")

    private fun personKey(surface: String, known: Set<String>, normalizer: (String) -> String?): String {
        val words = surface.split(' ').filter { it.isNotBlank() }
        val base = if (words.size > 1) words.last() else surface
        normalizer(base)?.let { lemma -> return lemma.lowercase().replace('ё', 'е') }
        val lower = base.lowercase().replace('ё', 'е')
        val direct = known.firstOrNull { it == lower }
        if (direct != null) return direct
        return known.filter { other -> samePerson(other, lower) }.minByOrNull { it.length } ?: lower
    }

    /** Одна основа не короче четырёх букв, а всё, чем слова различаются, — только падежные окончания. */
    private fun samePerson(a: String, b: String): Boolean {
        var common = 0
        while (common < a.length && common < b.length && a[common] == b[common]) common++
        if (common < 4) return false
        return a.substring(common) in ENDINGS && b.substring(common) in ENDINGS
    }

    /** Сливает записи с общей формой в самую частую. Обход по копии: склейка удаляет записи из [persons], а прямой обход
     * изменяемой LinkedHashMap падал с ConcurrentModificationException (11 ноября: «Идиот» — 10 минут GLiNER впустую). */
    internal fun joinSharedForms(persons: LinkedHashMap<String, MutablePerson>, merged: HashMap<String, String>) {
        val words = HashMap<String, String>() // форма → ключ, где впервые встретилась
        val union = HashMap<String, String>()
        fun root(k: String): String {
            var cur = k
            while (union[cur]?.let { it != cur } == true) cur = union[cur]!!
            return cur
        }
        for ((key, person) in persons.entries.toList()) {
            union.putIfAbsent(key, key)
            val forms = (person.formsCount.keys + person.forms).map { it.lowercase().replace('ё', 'е') }
            for (form in forms) {
                val owner = words[form] ?: run { words[form] = key; key }
                if (owner == key) continue
                val a = root(key)
                val b = root(owner)
                if (a == b) continue
                val big = if ((persons[a]?.count ?: 0) >= (persons[b]?.count ?: 0)) a else b
                val small = if (big == a) b else a
                persons[big]?.let { to ->
                    persons[small]?.let { from ->
                        to.count += from.count
                        to.forms.addAll(from.forms)
                        for ((form2, n) in from.formsCount) to.formsCount[form2] = (to.formsCount[form2] ?: 0) + n
                    }
                    persons.remove(small)
                }
                union[small] = big
                for (m in merged.keys.toList()) if (merged[m] == small) merged[m] = big
                merged[small] = big
            }
        }
    }

    internal class MutablePerson(var name: String) {
        var count = 0
        val forms = LinkedHashSet<String>()
        val formsCount = LinkedHashMap<String, Int>()

        /** Как называть персонажа в книге: самая частая форма, при равенстве — самая короткая («Марсия», не «Марсии»). */
        fun display(): String = formsCount.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key.length })
            .firstOrNull()?.key ?: name
    }

    /** Компактная запись для book.json: без неё карточка книги осталась бы без персонажей. */
    fun toJson(result: Result): JSONObject = JSONObject().apply {
        put("algorithm", "gliner2.5")
        put("model_sha256", GlinerModel.SHA256)
        put("ms", result.ms)
        put("persons", JSONArray().apply {
            for (p in result.persons) put(JSONObject().apply {
                put("name", p.name)
                put("count", p.count)
                put("forms", JSONArray(p.forms))
            })
        })
        put("places", JSONArray().apply {
            for (p in result.places.take(MAX_PLACES)) put(JSONObject().apply {
                put("name", p.name)
                put("count", p.count)
            })
        })
        val personIndex = HashMap<String, Int>(result.persons.size * 2).apply {
            result.persons.forEachIndexed { idx, p ->
                put(p.key, idx)
                putIfAbsent(p.name.lowercase(), idx)
            }
        }
        val placeIndex = result.places.withIndex().associate { it.value.name to it.index }
        put("paragraphs", JSONArray().apply {
            for (para in result.paragraphs.take(MAX_PARAGRAPHS)) {
                val who = para.persons.mapNotNull { personIndex[it] }
                val where = para.place?.let { placeIndex[it] } ?: -1
                if (who.isEmpty() && where < 0) continue
                put(JSONArray().apply {
                    put(para.index)
                    put(JSONArray(who))
                    put(where)
                })
            }
        })
    }

    /** Ответ модели по одному абзацу — всё, что извлечение берёт из [GlinerExtractor]. */
    class Raw(val entities: List<GlinerExtractor.Entity>, val chunks: Int, val probs: FloatArray?)

    /** Где хранить сырые ответы блоками; null из [load] — блока нет, модель считает его заново. */
    interface Checkpoint {
        fun load(block: Int): List<Raw>?
        fun save(block: Int, raws: List<Raw>)
        companion object { const val BLOCK = 500 }
    }

    fun rawJson(raws: List<Raw>): JSONArray = JSONArray().apply {
        for (r in raws) put(JSONArray().apply {
            put(JSONArray().apply { for (e in r.entities) put(JSONArray().put(e.field).put(e.text).put(e.score.toDouble()).put(e.charStart).put(e.charEnd)) })
            put(r.chunks)
            put(r.probs?.let { p -> JSONArray().apply { for (v in p) put(v.toDouble()) } } ?: JSONObject.NULL)
        })
    }

    fun rawFromJson(json: JSONArray): List<Raw>? = runCatching {
        List(json.length()) { i ->
            val r = json.getJSONArray(i)
            val es = r.getJSONArray(0)
            Raw(List(es.length()) { k -> es.getJSONArray(k).let { e ->
                GlinerExtractor.Entity(e.getString(0), e.getString(1), e.getDouble(2).toFloat(), e.getInt(3), e.getInt(4)) } },
                r.getInt(1),
                if (r.isNull(2)) null else r.getJSONArray(2).let { p -> FloatArray(p.length()) { p.getDouble(it).toFloat() } })
        }
    }.getOrNull()

    /** Версия формата кэша [cacheJson]: поднимать, когда меняется извлечение или склейка (старый кэш тогда не берётся). */
    const val CACHE_VERSION = 1

    /** Весь результат без сокращений — для кэша подготовки книги (повторная подготовка того же текста не тратит
     * ~10 минут CPU на «Идиота» заново). В отличие от [toJson], сохраняет формы-персоны и типы мест. */
    fun cacheJson(result: Result): JSONObject = JSONObject().apply {
        put("version", CACHE_VERSION)
        put("ms", result.ms)
        put("chunks", result.chunks)
        put("persons", JSONArray().apply {
            for (p in result.persons) put(JSONObject().put("name", p.name).put("count", p.count).put("forms", JSONArray(p.forms)))
        })
        put("places", JSONArray().apply { for (p in result.places) put(JSONArray().put(p.name).put(p.count)) })
        put("paragraphs", JSONArray().apply {
            for (para in result.paragraphs) put(JSONArray().put(para.index).put(JSONArray(para.persons)).put(para.place ?: JSONObject.NULL))
        })
        put("person_forms", JSONObject().apply { for ((k, v) in result.personForms) put(k, v) })
        put("place_types", JSONObject().apply {
            for ((k, v) in result.placeTypes) put(k.toString(), JSONArray().put(v.first).put(v.second.toDouble()))
        })
    }

    /** Обратно из [cacheJson]; null — чужая версия или испорченный файл. */
    fun fromCacheJson(json: JSONObject): Result? = runCatching {
        if (json.optInt("version") != CACHE_VERSION) return null
        val persons = json.getJSONArray("persons").let { a -> List(a.length()) { i ->
            val o = a.getJSONObject(i)
            Person(o.getString("name"), o.getInt("count"), o.getJSONArray("forms").let { f -> List(f.length()) { f.getString(it) } })
        } }
        val places = json.getJSONArray("places").let { a -> List(a.length()) { i -> a.getJSONArray(i).let { Place(it.getString(0), it.getInt(1)) } } }
        val paragraphs = json.getJSONArray("paragraphs").let { a -> List(a.length()) { i ->
            val x = a.getJSONArray(i)
            Result.Para(x.getInt(0), x.getJSONArray(1).let { p -> List(p.length()) { p.getString(it) } }, if (x.isNull(2)) null else x.getString(2))
        } }
        val forms = json.getJSONObject("person_forms").let { o -> o.keys().asSequence().associateWith { o.getInt(it) } }
        val types = json.getJSONObject("place_types").let { o -> o.keys().asSequence().associate { k ->
            k.toInt() to o.getJSONArray(k).let { it.getString(0) to it.getDouble(1).toFloat() }
        } }
        Result(persons, places, paragraphs, json.getLong("ms"), json.getInt("chunks"), forms, types)
    }.getOrNull()

    /** Имена для запроса разметки реплик: «Имя (форма, форма)». */
    fun castLines(result: Result): List<String> = result.persons.map { p ->
        if (p.forms.size <= 1) p.name else p.name + " (" + p.forms.take(MAX_FORMS_PER_PERSON - 1).joinToString(", ") + ")"
    }

    private const val MIN_MENTIONS = 2
    private const val MAX_FORMS_PER_PERSON = 6
    private const val MAX_PLACES = 120
    private const val MAX_PARAGRAPHS = 20_000
}
