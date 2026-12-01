package com.brahmadeo.supertonic.tts.llm

import com.brahmadeo.supertonic.tts.books.BookPackage

/**
 * «Где кто стоит» в авторском тексте: «Анна сидела напротив», «за его спиной стоял Пётр», «слева от меня сидела
 * мать», «я сел рядом с Верой», «Пётр стоял у двери». Слушатель — в центре сцены (он же рассказчик «я»), поэтому
 * такие слова прямо задают направление голоса: спереди, сзади, сбоку, у двери за спиной, в дальнем углу.
 *
 * Правила консервативные и общие для любой книги: нужна поза или место в том же предложении (сидел, стоял, лежал,
 * устроился, оказался…), отрицание/условие/воспоминание отменяют ([VoiceEffects.Turns.certain]); «Напротив, …»
 * как вводное слово не считается. Кто стоит — имя из состава главы в предложении, «я/мы» (тогда место получает
 * второй человек: «я сел напротив Анны» → Анна спереди), иначе говорящий соседней реплики.
 */
object StagePositions {
    enum class Where { FRONT, BEHIND, LEFT, RIGHT, BESIDE, SPOT, DOOR }

    /** Anchor of the phrase: the listener («напротив меня», nothing), another person, or a thing («у окна»). */
    sealed class Anchor {
        object Me : Anchor()
        data class Person(val key: String?) : Anchor()   // key == null: «него/неё» nobody can be resolved to
        object Thing : Anchor()
    }

    /** [key] stands [where] relative to [anchor]; [narrator] — «я» stands there (the anchor person gets the place). */
    data class Spec(val key: String, val where: Where, val anchor: Anchor, val narrator: Boolean = false)

    /** A resolved place: angle in degrees (−180…180, 0 straight ahead), distance factor as in [VoiceEffects.Move.near]. */
    data class Place(val key: String, val angle: Float, val near: Float)

    const val NARRATOR = "\u0000я"

    private const val L = "\\p{L}"
    private fun rx(p: String) = Regex("(?<![$L])(?:$p)(?![$L])")
    private val anchorWord = "(?:\\s+(?<a>[$L-]+))?"
    private val patterns: List<Pair<Regex, Where>> = listOf(
        rx("напротив(?!\\s*[,—:])$anchorWord") to Where.FRONT,
        rx("лицом к\\s+(?:лицу\\s+(?:с|со)\\s+)?(?<a>[$L-]+)") to Where.FRONT,
        rx("перед\\s+(?<a>[$L-]+)") to Where.FRONT,
        rx("за\\s+(?:(?<p>его|её|ее|моей|нашей|их|твоей|вашей)\\s+)?спиной(?:\\s+(?:у\\s+)?(?<a>[$L-]+))?") to Where.BEHIND,
        rx("позади$anchorWord") to Where.BEHIND,
        rx("сзади(?:\\s+(?:от\\s+)?(?<a>[$L-]+))?") to Where.BEHIND,
        rx("(?:слева|по левую руку|по левую сторону|с левой стороны)(?:\\s+(?:от|у)\\s+(?<a>[$L-]+))?") to Where.LEFT,
        rx("(?:справа|по правую руку|по правую сторону|с правой стороны)(?:\\s+(?:от|у)\\s+(?<a>[$L-]+))?") to Where.RIGHT,
        rx("(?:рядом|бок о бок)(?:\\s+(?:с|со)\\s+(?<a>[$L-]+))?") to Where.BESIDE,
        rx("(?:возле|подле|около|близ)\\s+(?<a>[$L-]+)") to Where.BESIDE,
        rx("в (?:дальнем |самом |тёмном |темном |другом )?углу|в глубине|в другом конце|поодаль|в стороне|в отдалении|" +
            "(?:у|возле|около|подле) (?:окна|окошка|стены|камина|печи|печки|очага|шкафа|рояля|фортепиано|буфета)") to Where.SPOT,
        rx("(?:у|возле|около) (?:самой )?двери|у дверей|в дверях|на пороге|у порога|у входа") to Where.DOOR)

    /** A posture or a place verb in the same sentence: the phrase says where somebody IS, not where something lies. */
    private val posture = Regex("(?iu)(?<![$L])(?:при|за|у|на|под|рас|пере|по|вы)?(?:сид|сел|сяд|садя|садит|садил|сто[яи]|стал[аи]?(?![$L])|" +
        "лежа|лежал|леж[иа]т|устро|располож|оказа|находи|прислони|замер|останови|примости|размести|занял|ждал|ждала|ждали|" +
        "встал|прижал|притаил|ютил|возвыша|маячил)[$L]*")
    private val me = setOf("меня", "мной", "мне", "нас", "нами", "нам", "мною")
    private val him = setOf("него", "нему", "ним", "неё", "нее", "ней", "нею", "них", "ними", "ним")
    private val firstPerson = rx("я|мы")
    private val thirdPerson = rx("он|она|они")
    private val selfRx = rx("сам|сама|сами")
    private val demonstrative = rx("тот|та|те|который|которая|которые")
    /** A remark of a line: «— сказал он, садясь напротив», «, — и села рядом». */
    private val remark = Regex("^\\s*[—–,-]")
    private const val WHO = "\u0001who"

    private fun norm(s: String) = s.lowercase().replace('ё', 'е')

    /** The cast member a single word names (exact form first, then a shared stem: «Анной» — «Анна»). */
    internal fun person(word: String, cast: List<BookPackage.Character>): String? {
        val w = norm(word)
        if (w.length < 3) return null
        cast.firstOrNull { c -> (c.forms + c.name).any { f -> f.split(' ').any { norm(it) == w } } }?.let { return it.id }
        return cast.firstOrNull { c -> (c.forms + c.name).any { f -> f.split(' ').any { part ->
            val p = norm(part)
            val cp = p.zip(w).takeWhile { (a, b) -> a == b }.size
            p.length >= 3 && cp >= 3 && cp >= minOf(p.length, w.length) - 2 && Math.abs(p.length - w.length) <= 2 && p.first().isLetter()
        } } }?.id
    }

    private fun anchorOf(word: String?, possessive: String?, cast: List<BookPackage.Character>, who: String?): Anchor {
        possessive?.let { p -> return if (p in setOf("моей", "нашей", "твоей", "вашей")) Anchor.Me else Anchor.Person(who) }
        val w = word?.lowercase() ?: return Anchor.Me
        if (w in me) return Anchor.Me
        if (w in him) return Anchor.Person(who)
        person(w, cast)?.let { return Anchor.Person(it) }
        return if (w.first().isUpperCaseIn(word)) Anchor.Person(null) else Anchor.Thing
    }
    private fun Char.isUpperCaseIn(original: String) = original.first().isUpperCase()

    /** Positions said by [text]; [who] — the speaker of the neighbouring line (the subject of «— сказала она, садясь…»). */
    fun find(text: String, cast: List<BookPackage.Character>, who: String?): List<Spec> {
        val out = ArrayList<Spec>()
        var start = 0
        for (end in sentenceEnds(text)) {
            val sentence = text.substring(start, end)
            sentenceSpecs(sentence, cast, who, out)
            start = end
        }
        return out
    }

    private fun sentenceEnds(text: String): List<Int> {
        val ends = ArrayList<Int>()
        for (i in text.indices) if (text[i] in ".!?;\n…" && (i + 1 >= text.length || text[i + 1] !in ".!?…")) ends += i + 1
        if (ends.isEmpty() || ends.last() < text.length) ends += text.length
        return ends
    }

    private fun sentenceSpecs(s: String, cast: List<BookPackage.Character>, who: String?, out: MutableList<Spec>) {
        val lower = s.lowercase()
        val verb = posture.find(s) ?: return
        if (!VoiceEffects.Turns.certain(s, verb.range.first, verb.range.last)) return
        for ((re, where) in patterns) for (m in re.findAll(lower)) {
            // «Напротив, …» / «Рядом, …» at the very start without a verb nearby is a manner of speaking, not a place.
            val aGroup = runCatching { m.groups["a"] }.getOrNull()
            val pGroup = runCatching { m.groups["p"] }.getOrNull()
            val anchorWord = aGroup?.let { s.substring(it.range.first, it.range.last + 1) }
            var anchor = if (where == Where.SPOT || where == Where.DOOR) Anchor.Thing
                else anchorOf(anchorWord, pGroup?.value, cast, who)
            // «перед ним» names a person; «перед сном», «перед домом» — not a place in the circle.
            // «перед ним на стол», «перед нею лежал портрет»: only «перед» + a known person is a place.
            if (where == Where.FRONT && m.value.startsWith("перед") && (anchor as? Anchor.Person)?.key?.takeIf { anchorWord?.let { w -> person(w, cast) } != null } == null) continue
            if (where == Where.FRONT && m.value.startsWith("перед") && anchorWord == null) continue
            // «напротив дома», «слева от окна»: about a thing, not a place in the circle. A verb right after the word
            // («напротив сидела Анна», «сзади стоял Пётр») is no anchor: relative to the listener.
            if (anchor is Anchor.Thing && where in setOf(Where.FRONT, Where.BEHIND, Where.LEFT, Where.RIGHT)) {
                if (anchorWord != null && posture.matches(anchorWord)) anchor = Anchor.Me else continue
            }
            // «возле дома», «около двух ночи», «подле себя»: not a person — not a place in the circle (spots in the
            // room are the explicit list above).
            if (where == Where.BESIDE && anchor is Anchor.Thing) continue
            // «руки скованы за спиной»: «за спиной» alone says nothing about where somebody stands.
            if (where == Where.BEHIND && m.value.startsWith("за") && pGroup == null && anchorWord == null) continue
            val place = where
            if (place == Where.SPOT) anchor = Anchor.Thing
            val anchorRange = aGroup?.range
            val subject = subjectOf(s, lower, verb.range.first, m.range.first, cast, anchorRange)?.let { if (it == WHO) who else it } ?: continue
            if (subject == NARRATOR) {
                // «Я сел напротив Анны»: Анна is where I am not — the listener faces her.
                val other = (anchor as? Anchor.Person)?.key ?: continue
                out += Spec(other, place, Anchor.Me, narrator = true)
            } else {
                if (anchor is Anchor.Person && (anchor.key == subject || anchor.key == null)) {
                    // «рядом с ним» about the speaker himself or nobody known: relative to the listener.
                    if (anchor.key == null && place in setOf(Where.LEFT, Where.RIGHT, Where.BEHIND, Where.BESIDE)) anchor = Anchor.Me
                    else if (anchor.key == subject) continue
                    else anchor = Anchor.Me
                }
                out += Spec(subject, place, anchor)
            }
        }
    }

    /** Who stands there: a cast name (nearest before the verb, else right after it), «я/мы», a pronoun → [who]. */
    private fun subjectOf(s: String, lower: String, verbAt: Int, at: Int, cast: List<BookPackage.Character>, anchor: IntRange?): String? {
        val words = Regex("[$L-]+").findAll(s).filter { anchor == null || it.range.first !in anchor }.toList()
        val named = words.mapNotNull { w -> person(w.value, cast)?.let { w.range.first to it } }
            .filter { (at, _) -> !Regex("(?iu)(?<![$L])(?:с|со|от|у|к|ко|о|об|для|за|перед|напротив|возле|около|подле|позади|на|по|при|про|через|посадил[аи]?|усадил[аи]?|увидел[аи]?)\\s+$")
                .containsMatchIn(lower.substring(0, at)) }
        // «Лебедев посадил князя… и сам поместился напротив»: «сам» — the first person named in the sentence.
        if (selfRx.containsMatchIn(lower.substring(0, verbAt)) && named.isNotEmpty()) return named.minBy { it.first }.second
        // The name nearest before the place words («…, Аглая на диване в углу, Настасья Филипповна у окна»), unless
        // «тот/та» stands between (somebody else is meant); else the nearest after the verb (inversion).
        // A name counts only in the verb's own clause: «сын Лебедева, стоял подле…», «Ганя, увидев его, … стол,
        // стоявший в другом конце» name somebody (something) else.
        fun sameClause(a: Int, b: Int) = lower.substring(minOf(a, b), maxOf(a, b)).none { it in ",;:—–()\"«»“”" }
        named.filter { it.first < at }.maxByOrNull { it.first }?.let { (from, key) ->
            return if (demonstrative.containsMatchIn(lower.substring(from, at)) || !sameClause(from, verbAt)) null else key }
        named.filter { it.first > verbAt && it.first > at }.minByOrNull { it.first }?.let { (from, key) ->
            return if (sameClause(verbAt, from)) key else null }
        val fp = firstPerson.findAll(lower).any { anchor == null || it.range.first !in anchor }
        if (fp) return NARRATOR
        return WHO.takeIf { thirdPerson.findAll(lower).any { it.range.first < verbAt } || remark.containsMatchIn(lower) }
    }

    /** Angles of the default staging width (×[VoiceEffects.StagePlacesScale] later). */
    const val FRONT = 12f
    const val BEHIND = 165f
    const val SIDE = 90f
    const val BESIDE = 60f
    const val DOOR = 150f
    const val NEXT_TO = 30f

    /** Where [spec] puts its person, given the current [seats] (degrees). Null — nothing certain to change. */
    fun resolve(spec: Spec, seats: Map<String, Float>): Place? {
        val own = seats[spec.key]
        val side = when {
            own != null && own != 0f -> Math.signum(own)
            else -> if (seats.values.count { it > 0f } <= seats.values.count { it < 0f }) 1f else -1f
        }
        val anchorAngle = (spec.anchor as? Anchor.Person)?.key?.let { seats[it] }
        val (angle, near) = when (spec.where) {
            Where.SPOT -> (own ?: (side * VoiceEffects.Turns.SEATS[0])) to 1.8f
            Where.DOOR -> side * DOOR to 2f
            else -> if (spec.narrator || anchorAngle == null) when (spec.where) {
                // Relative to the listener (or «я» stands relative to the person: the person is opposite).
                Where.FRONT -> side * FRONT to 1f
                Where.BEHIND -> if (spec.narrator) side * FRONT to 1.3f else side * BEHIND to 1f
                Where.LEFT -> (if (spec.narrator) SIDE else -SIDE) to 1f
                Where.RIGHT -> (if (spec.narrator) -SIDE else SIDE) to 1f
                Where.BESIDE -> side * BESIDE to 0.7f
                else -> return null
            } else when (spec.where) {
                Where.FRONT -> wrap(anchorAngle + 180f) to 1f
                Where.BEHIND -> anchorAngle to 1.6f
                Where.LEFT -> wrap(anchorAngle - 35f) to 1f
                Where.RIGHT -> wrap(anchorAngle + 35f) to 1f
                Where.BESIDE -> wrap(anchorAngle + (if (anchorAngle >= 0f) NEXT_TO else -NEXT_TO)) to 0.85f
                else -> return null
            }
        }
        return Place(spec.key, apart(angle.let { if (it == 0f) side * FRONT else it }, seats, spec.key), near)
    }

    /** Two people never share one direction: a taken angle (±15°) moves 20° further from the middle. */
    internal fun apart(angle: Float, seats: Map<String, Float>, key: String): Float {
        var a = angle
        repeat(6) {
            if (seats.none { (k, v) -> k != key && Math.abs(wrap(v - a)) < 15f }) return a
            a = wrap(a + (if (a >= 0f) 20f else -20f))
        }
        return a
    }

    fun wrap(a: Float): Float {
        var x = a % 360f
        if (x > 180f) x -= 360f
        if (x <= -180f) x += 360f
        return x
    }
}
