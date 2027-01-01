package com.brahmadeo.supertonic.tts.llm

import android.content.Context

/**
 * «Аудиоспектакль»: как звучит часть текста, кроме самого голоса.
 *  - подача по ремарке: «прошептал» — тише, «крикнул» — громче, «пробормотал» — тише и быстрее;
 *  - мысли («подумала Вера») — тише и с лёгким отзвуком, письма и записки — чуть медленнее и ближе;
 *  - стереосцена: персонажи диалога чуть разнесены влево и вправо, автор — посередине.
 * Каждое — свой переключатель, по умолчанию включено. Кэш звука остаётся моно: панорама накладывается при выдаче.
 */
object VoiceEffects {
    /** Подача реплики: громкость и темп при «Выразительности» 100 %. Пороги заметности на слух: темп ±7–10 %,
     * громкость от ~2 дБ — меньшие изменения слушатель не замечает. */
    enum class Delivery(val gain: Float, val speed: Float) {
        NORMAL(1f, 1f), WHISPER(0.55f, 0.92f), SHOUT(1.5f, 1.08f), MUTTER(0.7f, 1.1f), THOUGHT(0.8f, 0.95f), LETTER(0.95f, 0.93f),
        /** «тихо сказал», «вполголоса» — тише, без шёпота. */
        QUIET(0.72f, 0.95f),
        /** «громко сказал», «во весь голос» — громче, без крика. */
        LOUD(1.3f, 1.05f),
        /** «сквозь слёзы», «всхлипнула», «упавшим голосом». */
        SAD(0.82f, 0.9f),
        /** «процедил», «зло», «сердито». */
        ANGRY(1.25f, 1.07f),
        /** «весело», «рассмеялся», «радостно». */
        JOY(1.12f, 1.08f)
    }

    /** «Выразительность», 0–200 % (по умолчанию 100): насколько сильно подача и темп сцены отклоняются от обычной
     * речи. 0 — выключено, 200 — вдвое сильнее. Входит в ключ звука через скорость и громкость. */
    const val EXPRESSIVENESS = "voice_expressiveness"
    fun expressiveness(ctx: Context) = prefs(ctx).getInt(EXPRESSIVENESS, 100).coerceIn(0, 200) / 100f
    fun gainOf(d: Delivery, k: Float): Float {
        val raw = (1f + (d.gain - 1f) * k).coerceIn(0.3f, 2f)
        // «Домашний уют» / «Умный сон»: без резких криков и с мягким выравниванием шёпота.
        return if (com.brahmadeo.supertonic.tts.service.SleepTimer.isCozyVoice()) raw.coerceIn(0.80f, 1.02f) else raw
    }
    fun speedOf(d: Delivery, k: Float) = (1f + (d.speed - 1f) * k).coerceIn(0.75f, 1.3f)

    const val REMARKS = "voice_delivery_remarks"
    const val INNER = "voice_delivery_inner"
    const val STEREO = "voice_stereo_scene"
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("SupertonicPrefs", 0)
    fun remarks(ctx: Context) = prefs(ctx).getBoolean(REMARKS, true)
    fun inner(ctx: Context) = prefs(ctx).getBoolean(INNER, true)
    fun stereo(ctx: Context) = prefs(ctx).getBoolean(STEREO, true)

    private val whisper = Regex("(?iu)(?<![\\p{L}])(шепн|прошепт|зашепт|шёпот|шепот)")
    private val shout = Regex("(?iu)(?<![\\p{L}])(крикн|закрич|прокрич|воскликн|заор|рявкн|выкрикн|вскрикн|завопи|гаркн)")
    private val mutter = Regex("(?iu)(?<![\\p{L}])(пробормот|бормот|буркн|промямл|пробурч|проворч|пролепета)")
    private val thought = Regex("(?iu)(?<![\\p{L}])(подума|мелькнул|пронеслось|сказал себе|сказала себе|про себя)")
    // Наречия считаются только рядом с глаголом речи («тихо сказал», «ответила громко»): иначе «в комнате было тихо»
    // в ремарке сделало бы реплику тише.
    private const val SAY = "(?:сказа|спроси|ответи|отвеча|произн|проговори|добави|позва|повтори|отозва|окликну|продолжи|заговори|молви|промолви|обратил|говори|спрашива|приказа|попроси)\\p{L}*"
    private fun near(adverbs: String) = Regex("(?iu)(?<![\\p{L}])(?:(?:$adverbs)[,\\s]+(?:\\p{L}+\\s+)?$SAY|$SAY[,\\s]+(?:\\p{L}+\\s+)?(?:$adverbs))(?![\\p{L}])")
    private val quiet = near("тихо|тихонько|негромко|вполголоса|еле слышно|чуть слышно|едва слышно")
    private val loud = near("громко|громче|во весь голос|во вс[её] горло")
    private val sad = Regex("(?iu)(?<![\\p{L}])(всхлипн|всхлипыва|зарыдал|сквозь сл[её]зы|дрожащим голосом|упавшим голосом|сдавленным голосом)")
    private val sadNear = near("печально|грустно|горько|жалобно|тоскливо|уныло|глухо")
    private val angry = Regex("(?iu)(?<![\\p{L}])(процеди|огрызну|рыкну|прорычал|взревел|отрезал)")
    private val angryNear = near("зло|злобно|сердито|гневно|яростно|раздраж[её]нно|резко|грубо")
    private val joy = Regex("(?iu)(?<![\\p{L}])(рассмеял|засмеял|хохотну|расхохотал|смеясь|улыбаясь)")
    private val joyNear = near("весело|радостно|восторженно|оживл[её]нно|бодро")

    /** The delivery a remark («— прошептал он») gives the line it belongs to. */
    fun ofRemark(remark: String, inner: Boolean, remarks: Boolean): Delivery = when {
        inner && thought.containsMatchIn(remark) -> Delivery.THOUGHT
        !remarks -> Delivery.NORMAL
        whisper.containsMatchIn(remark) -> Delivery.WHISPER
        shout.containsMatchIn(remark) -> Delivery.SHOUT
        mutter.containsMatchIn(remark) -> Delivery.MUTTER
        sad.containsMatchIn(remark) || sadNear.containsMatchIn(remark) -> Delivery.SAD
        angry.containsMatchIn(remark) || angryNear.containsMatchIn(remark) -> Delivery.ANGRY
        joy.containsMatchIn(remark) || joyNear.containsMatchIn(remark) -> Delivery.JOY
        quiet.containsMatchIn(remark) -> Delivery.QUIET
        loud.containsMatchIn(remark) -> Delivery.LOUD
        else -> Delivery.NORMAL
    }

    /** «Ширина стереосцены», 0–100 % (по умолчанию 60): насколько далеко от середины стоят персонажи и звуки. */
    const val WIDTH = "voice_stereo_width"
    const val DEFAULT_WIDTH = 70
    fun width(ctx: Context) = prefs(ctx).getInt(WIDTH, DEFAULT_WIDTH).coerceIn(0, 100)

    /** Places on the stage in the order characters appear: the first two talk from opposite sides, the next ones
     * stand nearer the middle — as actors on a radio stage. ±1 is the edge, scaled by [width] (100 % = 0.8). */
    private val SIDES = floatArrayOf(-1f, 1f, -0.55f, 0.55f, -0.8f, 0.8f, -0.3f, 0.3f)
    /** Places follow how much a character talks in the book (replies, then mentions): the main pair stands in
     * front on both sides, the next ones at the sides, minor ones behind ([com.brahmadeo.supertonic.tts.spatial.StagePlaces]).
     * Ranked inside the character's cast group (a story of a collection has its own front pair). Deterministic:
     * survives app restart, chapter change and another device. Unknown role IDs use a stable hash. */
    fun pan(ctx: Context, speaker: String?): Float {
        val key = speaker?.takeIf { it.isNotBlank() } ?: return 0f
        val position = com.brahmadeo.supertonic.tts.books.BookMatcher.recognised.value
        val index = position?.let { rank(ctx, it.book, it.section)[key] } ?: when (key) {
            "MALE" -> 0; "FEMALE" -> 1; else -> 2 + Math.floorMod(key.hashCode(), 12)
        }
        return if (com.brahmadeo.supertonic.tts.spatial.HeadphoneScene.enabled(ctx))
            com.brahmadeo.supertonic.tts.spatial.StagePlaces.angle(index, width(ctx)) / 180f
        else SIDES[index % SIDES.size] * 0.8f * width(ctx) / 100f
    }
    @Volatile private var ranked: Triple<Long, String, Map<String, Int>>? = null
    private fun rank(ctx: Context, bookId: Long, section: String): Map<String, Int> {
        ranked?.takeIf { it.first == bookId && it.second == section }?.let { return it.third }
        val book = com.brahmadeo.supertonic.tts.books.BookLibrary.get(ctx, bookId) ?: return emptyMap()
        val groups = book.groups.indices.map { book.groupCast(it).characters }
        return stage(groups, book.castOf(section)?.characters.orEmpty()).also { ranked = Triple(bookId, section, it) }
    }
    /** Character id → place index; each group ranked by replies, then mentions, then book order. */
    internal fun order(groups: List<List<com.brahmadeo.supertonic.tts.books.BookPackage.Character>>): Map<String, Int> {
        val out = HashMap<String, Int>()
        for (chars in groups) chars.withIndex()
            .sortedWith(compareByDescending<IndexedValue<com.brahmadeo.supertonic.tts.books.BookPackage.Character>> { it.value.speaker }
                .thenByDescending { it.value.mentions }.thenBy { it.index })
            .forEachIndexed { place, c -> out.putIfAbsent(c.value.id, place) }
        return out
    }
    /** The stage of one chapter: the two main characters of the book (most replies) always stand in front on their
     * places; the other places, front to rear, go to whoever talks most in THIS chapter, so the people of the current
     * scene never share a place and the active ones stand nearer the front. Characters absent from the chapter's cast
     * keep their book order after them. */
    internal fun stage(groups: List<List<com.brahmadeo.supertonic.tts.books.BookPackage.Character>>,
                       chapter: List<com.brahmadeo.supertonic.tts.books.BookPackage.Character>): Map<String, Int> {
        val book = order(groups)
        if (chapter.isEmpty()) return book
        val out = HashMap<String, Int>()
        book.filterValues { it < 2 }.forEach { (id, place) -> out[id] = place }
        var next = 2
        chapter.withIndex()
            .sortedWith(compareByDescending<IndexedValue<com.brahmadeo.supertonic.tts.books.BookPackage.Character>> { it.value.speaker }
                .thenByDescending { it.value.mentions }.thenBy { it.index })
            .forEach { c -> if (c.value.id !in out) out[c.value.id] = next++ }
        book.entries.sortedBy { it.value }.forEach { (id, _) -> if (id !in out) out[id] = next++ }
        return out
    }
    /** The listener sits inside the conversation, at its centre; everybody talking stands around them in the same room.
     *  - one person talking alone: near the middle, a little to their side ([SOLO]), heard with both ears;
     *  - a cross-talk: the first two face each other across the listener (±45°, front left and right), the third and
     *    fourth behind on the sides (±125°), then the sides (±90°) — nobody shares a place while the conversation lasts;
     *  - the conversation ends with the book's scene (its place); without scene marks after [QUIET] pieces without speech;
     *  - people move as the author's text says (stood up, came closer, walked off, went out — behind, by the door —
     *    came in from there with footsteps): the listener is at the centre of the story and hears them go.
     * The book's ranking ([pan]) only decides which side a speaker prefers. Unnamed speakers («женщина», the LLM was
     * not sure who it is) who answer each other are two different people. Only live pieces move the conversation, so
     * read-ahead never shuffles it; the author and thoughts are never part of it (centre, dry). */
    class Turns private constructor(private val live: Boolean, private val scope: String, private val state: State,
                                    private val place: String?, private val sceneKnown: Boolean) {
        private val seats = LinkedHashMap(state.seats)
        private var previousKey = state.lastKey
        /** The key of the last seated speaker (a remark right after their line belongs to them). */
        val speaker: String? get() = previousKey
        private var unnamedFlip = state.flip
        private var quietNow = state.quiet
        private var spoke = false
        private var paragraphKey: String? = null
        private var paragraphPan = 0f

        private val moves = HashMap(state.moves)
        /** Places the text named («напротив», «за спиной», «слева от меня»): kept as said, even for one speaker. */
        private val fixed = HashSet(state.fixed)
        private var scenePlace = state.place
        private fun newScene() { seats.clear(); moves.clear(); fixed.clear(); scenePlace = place }
        init {
            // Reset only on a genuine change between two known scenes (never on null flicker).
            if (place != null && scenePlace != null && place != scenePlace) newScene()
            else if (place != null && scenePlace == null) scenePlace = place
        }
        /** The stage details of the last seated speaker (for the route). */
        var lastStage = Stage(); private set
        internal fun seat(key: String, prefer: Float, scale: Float, line: Move? = null): Float {
            // A new scene: only when moving to a genuinely different known location; inside a scene or across
            // untagged paragraphs characters keep their fixed seats so left/right never swap mid-dialogue.
            if (place != null && scenePlace != null && place != scenePlace) newScene()
            else if (place != null && scenePlace == null) scenePlace = place
            if (!sceneKnown && quietNow > QUIET) { seats.clear(); moves.clear(); fixed.clear() }
            quietNow = 0; spoke = true
            val pan = seats[key] ?: free(seats.values, prefer)
            seats[key] = pan
            previousKey = key
            val move = line ?: moves[key] ?: Move.STAY
            val out = target(if (key in fixed) pan else base(seats, pan), move)
            lastStage = Stage(move.elevation, move.near, key.hashCode().let { if (it == 0) 1 else it })
            return out * scale / 180f
        }

        /** Movement in the author's text («…и встала», «Анна подошла к окну»): [who] is the speaker of the line the
         * remark belongs to, else a character of [cast] named in the piece. Takes effect from their next line. */
        fun motion(text: String, who: String?, cast: List<com.brahmadeo.supertonic.tts.books.BookPackage.Character>) {
            if (place != null && scenePlace != null && place != scenePlace) newScene()
            else if (place != null && scenePlace == null) scenePlace = place
            // Where people are, as the text says: the direction of their voices (front, behind, a side, the door).
            for (spec in StagePositions.find(text, cast, who)) {
                val placed = StagePositions.resolve(spec, seats) ?: continue
                seats[placed.key] = placed.angle
                fixed += placed.key
                val held = moves[placed.key] ?: Move.STAY
                moves[placed.key] = Move(held.elevation, placed.near, placed = true)
            }
            for ((at, move) in actions(text, cast = cast)) {
                val entering = move === Move.BACK || move === Move.ARRIVE
                val named = subject(text, at, cast)
                // «— Хватит, — сказал он и вышел»: the speaker of the line; somebody entering is never guessed.
                val key = named ?: (if (entering) null else who?.takeIf { cast.none { c ->
                    (c.forms + c.name).any { it.length > 2 && text.contains(it, ignoreCase = true) } } }) ?: continue
                // A character coming in takes their place in the circle now, where their footsteps lead ([steps]).
                if (entering && key !in seats) seats[key] = free(seats.values, arrivalSide(seats.values))
                val held = moves[key] ?: Move.STAY
                moves[key] = if (entering) Move.STAY else held.merge(move)
            }
        }
        fun named(ctx: Context, key: String, bookPan: Float, line: Move? = null): Float = seat(key, bookPan, StagePlacesScale.of(ctx), line)
        fun unnamed(ctx: Context, role: String, line: Move? = null): Float = unnamedAt(role, StagePlacesScale.of(ctx), line)
        internal fun unnamedAt(role: String, scale: Float, line: Move? = null): Float {
            if (paragraphKey == role) return paragraphPan
            // Keep unnamed MALE/FEMALE stably on their fixed sides instead of flipping left↔right on consecutive lines.
            val prefer = when (role.uppercase()) { "MALE" -> -65f / 180f; "FEMALE" -> 65f / 180f; else -> 0f }
            val pan = seat("role:$role", prefer, scale, line)
            paragraphKey = role; paragraphPan = pan
            return pan
        }
        fun end() {
            if (!live) return
            if (!spoke) quietNow++
            synchronized(Companion) {
                // A cancelled producer cannot restore a reset session.
                if (states[scope] !== state) return
                state.seats.clear(); state.seats.putAll(seats)
                state.moves.clear(); state.moves.putAll(moves); state.place = scenePlace
                state.fixed.clear(); state.fixed.addAll(fixed)
                state.lastKey = previousKey; state.flip = unnamedFlip; state.quiet = quietNow
            }
        }
        companion object {
            /** A character of [cast] named before the verb at [at]. */
            fun subject(text: String, at: Int, cast: List<com.brahmadeo.supertonic.tts.books.BookPackage.Character>): String? {
                val lower = text.lowercase()
                val start = lower.take(at).indexOfLast { it in ".!?;\n" } + 1
                val end = lower.indexOfAny(charArrayOf('.', '!', '?', ';', '\n'), at).let { if (it < 0) lower.length else it }
                val names = cast.flatMap { c -> (c.forms + c.name).distinct().filter { it.length > 2 }.flatMap { f ->
                    Regex("(?<![\\p{L}])" + Regex.escape(f.lowercase()) + "(?![\\p{L}])").findAll(lower).filter { m ->
                        m.range.first >= start && m.range.last < end &&
                            !Regex("(?iu)(?:\\b)(?:на|к|ко|у|от|для|о|об|с|со|за|перед)\\s+$").containsMatchIn(lower.substring(start, m.range.first))
                    }.map { it.range.first to c.id }.toList() } }
                val before = names.filter { it.first < at }.maxByOrNull { it.first }
                return before?.second ?: names.filter { it.first > at && it.first - at < 35 }.minByOrNull { it.first }?.second
            }
            /** Where a seated speaker (degrees) stands after [move]: closer — towards the listener's front; walked off —
             * further round their side and back; went out — far behind; walked round — to the other side behind
             * the listener (beyond ±180, so the voice passes behind, not through the front). */
            fun target(out: Float, move: Move): Float {
                val side = Math.signum(if (out == 0f) 1f else out)
                if (move.placed) return out
                return when {
                    move.ear -> side * 90f
                    move.around -> out + side * 180f
                    move.near < 0.99f -> out * 0.75f
                    move.near > 2.5f -> side * 160f
                    move.near > 1.01f -> (Math.abs(out) + 35f).coerceAtMost(170f) * side
                    else -> out
                }
            }
            /** The angle of a seat now: alone in the scene — near the middle on their side ([SOLO]), heard with both
             * ears; with somebody else — the full seat (the first speaker walks aside when the second one comes). */
            fun base(seats: Map<String, Float>, seat: Float): Float = if (seats.size >= 2) seat else seat * SOLO
            /** The first free seat for a newcomer preferring the side of [prefer]; past [SEATS], the middle of the
             * widest gap round the listener. */
            fun free(taken: Collection<Float>, prefer: Float): Float {
                val side = if (prefer < 0f) -1f else 1f
                return when {
                    taken.isEmpty() -> side * SEATS[0]
                    taken.size == 1 -> -Math.signum(taken.first()).let { if (it == 0f) 1f else it } * SEATS[0]
                    else -> SEATS.drop(1).flatMap { listOf(side * it, -side * it) }.firstOrNull { it !in taken }
                        ?: (taken.toList() + listOf(-180f, 180f)).sorted().zipWithNext().maxBy { it.second - it.first }
                            .let { (a, b) -> ((a + b) * 0.5f).let { if (it == 0f) 1f else it } }
                }
            }
            /** Somebody coming in walks in on the emptier side. */
            fun arrivalSide(taken: Collection<Float>): Float = if (taken.count { it > 0f } <= taken.count { it < 0f }) 1f else -1f
            /** How the line itself sounds by its remark (in the ear, from behind a wall), or null. */
            fun lineMove(remark: String): Move? = actions(remark, line = true).firstOrNull()?.second
            fun snapshot(scope: String = "default"): Triple<Map<String, Float>, Map<String, Move>, String?> = synchronized(Companion) {
                val s = states[scope]; Triple(s?.seats?.toMap().orEmpty(), s?.moves?.toMap().orEmpty(), s?.lastKey)
            }
            const val SOLO = 0.85f
            const val QUIET = 5
            /** Seat angles at the default width (70 %): unmistakable front-left/right (±65°), sides (±105°),
             * back-left/right (±145°), then nearer front (±35°) and far rear (±165°). */
            val SEATS = floatArrayOf(65f, 105f, 145f, 35f, 165f)
            private class State {
                val seats = LinkedHashMap<String, Float>(); val moves = HashMap<String, Move>(); val fixed = HashSet<String>()
                var lastKey: String? = null; var flip = false; var quiet = 0; var place: String? = null
            }
            private val states = LinkedHashMap<String, State>()
            fun reset(owner: String) = synchronized(Companion) { states.keys.removeAll { it == owner || it.startsWith("$owner/") }; Unit }
            /** «если/чтобы/будто/бы/ли…» in the same clause: not something happening now. */
            private val irrealis = rx("если|чтобы|будто|словно|может|наверное|наверно|бы|ли|пусть|хоть бы|будет|будут|буду|будем|завтра")
            /** Habit or the past («вчера», «бывало», «всегда»): in the same clause. */
            private val habitual = rx("вчера|накануне|прежде|раньше|бывало|обычно|всегда|каждый|каждую|когда-то|некогда")
            /** A memory, a story, a dream, a thought earlier in the sentence: «Вера вспомнила, как Анна вышла». */
            private val recall = rx("вспомнил[аи]?|вспомнил(?:ся|ась|ось|ись)|вспоминал[аи]?|рассказывал[аи]?|рассказал[аи]?|мечтал[аи]?|представил[аи]?|представлял[аи]?|подумал[аи]?|думал[аи]?|снилось|приснилось|казалось|показалось|видел[аи]? во сне")
            private val clauseMarks = charArrayOf('.', '!', '?', ';', '\n', ',', ':', '—', '(', ')')
            private val sentenceMarks = charArrayOf('.', '!', '?', ';', '\n')
            /** Only real movements of the current scene: a negation right before the verb («так и не вышла»), a
             * condition, a habit, a memory or a question cancel it; «не говоря ни слова, вышла» still moves. */
            fun certain(text: String, from: Int, to: Int): Boolean {
                val sStart = text.lastIndexOfAny(sentenceMarks, (from - 1).coerceAtLeast(0)).let { if (from == 0) 0 else it + 1 }
                val sEnd = text.indexOfAny(sentenceMarks, to + 1).let { if (it < 0) text.length else it }
                val cStart = text.lastIndexOfAny(clauseMarks, (from - 1).coerceAtLeast(0)).let { if (from == 0) 0 else it + 1 }
                val cEnd = text.indexOfAny(clauseMarks, to + 1).let { if (it < 0) text.length else it }
                val before = text.substring(maxOf(cStart, sStart), from)
                val clause = text.substring(maxOf(cStart, sStart), minOf(cEnd, sEnd).coerceAtLeast(to + 1))
                if (Regex("(?iu)(?<![\\p{L}])(?:не|ни)\\s+$").containsMatchIn(before)) return false
                if (irrealis.containsMatchIn(clause) || habitual.containsMatchIn(clause)) return false
                val earlier = text.substring(sStart, from)
                if (recall.containsMatchIn(earlier) || habitual.containsMatchIn(earlier)) return false
                return sEnd >= text.length || text[sEnd] != '?'
            }
            private val towards = Regex("(?iu)^\\s+(?:к|ко|навстречу)\\s+(\\p{L}+)")
            private val people = rx("нему|ней|неё|нее|мне|нам|ним|ним|тебе|вам|себе|собеседнику|собеседнице|слушателю|гостю|гостье|ребёнку|ребенку|мужу|жене|матери|отцу|брату|сестре")
            /** Conservative local actions, every occurrence in order. Going over to a person ([cast] or «к нему») comes
             * closer to the circle; going over to a thing («к окну», «к двери») walks off to a spot in the room. */
            fun actions(text: String, line: Boolean = false,
                        cast: List<com.brahmadeo.supertonic.tts.books.BookPackage.Character> = emptyList()): List<Pair<Int, Move>> =
                MOVES.filter { it.second.line == line }.flatMap { (rx, m) ->
                    rx.findAll(text).mapNotNull { hit ->
                        if (!line && !certain(text, hit.range.first, hit.range.last)) return@mapNotNull null
                        val move = if (m !== GOTO) m else {
                            val target = towards.find(text.substring(hit.range.last + 1))?.groupValues?.get(1)?.lowercase()
                            val person = target == null || people.matches(target) || cast.any { c ->
                                (c.forms + c.name).any { f -> f.length > 2 && f.lowercase().let { it == target || (target.length > 3 && it.startsWith(target.dropLast(1))) } } }
                            if (person) Move(near = 0.6f) else Move(near = 1.5f)
                        }
                        hit.range.first to move
                    }.toList()
                }.sortedBy { it.first }
            private val GOTO = Move(near = 0.6f)
            /** Russian past-tense movement verbs (both genders, plural); order does not matter, the first in the text wins. */
            private fun rx(p: String) = Regex("(?iu)(?<![\\p{L}])(?:$p)(?![\\p{L}])")
            val MOVES = listOf(
                rx("встал[аи]?|вста[её]т|поднял(?:ся|ась|ись)|вскочил[аи]?|привстал[аи]?") to Move(elevation = 20f),
                rx("сел[аи]?|присел[аи]?|сели|сядет|уселся|уселась|опустил(?:ся|ась) на") to Move(elevation = -8f),
                rx("лёг|легла|легли|прилёг|прилегла|улёгся|улеглась|растянул(?:ся|ась)") to Move(elevation = -22f),
                // Right at the ear: a whisper in the ear, leaning to the very ear — close and to the side.
                rx("на ухо|к (?:самому )?уху|в самое ухо") to Move(near = 0.35f, ear = true, line = true),
                // A voice from behind a wall, from another room, from afar: far and muffled by distance.
                rx("из-за (?:двери|стены|перегородки)|за стеной|из (?:соседней|другой|той) комнаты|из (?:кухни|коридора|прихожей|сеней|спальни|кабинета)|с улицы|за окном|из-за окна|снаружи|издали|издалека|с другого конца|сверху|снизу|с лестницы") to Move(near = 3f, line = true),
                rx("подош(?:ёл|ел|ла|ли)|направил(?:ся|ась|ись)|пош(?:ёл|ел|ла|ли)(?= (?:к|ко|навстречу) )|шагнул[аи]?(?= (?:к|ко|навстречу) )|бросил(?:ся|ась) (?=к )") to GOTO,
                rx("приблизил(?:ся|ась|ись)|наклонил(?:ся|ась)|подсел[аи]?|подвинул(?:ся|ась)") to Move(near = 0.6f),
                rx("отош(?:ёл|ел|ла|ли)|отступил[аи]?|удалил(?:ся|ась)|отодвинул(?:ся|ась)|отпрянул[аи]?|попятил(?:ся|ась)") to Move(near = 1.8f),
                rx("вышл[аи]|вышел|ушл[аи]|ушёл|выбежал[аи]?|убежал[аи]?|пош(?:ёл|ел|ла|ли) (?:прочь|вон)|скрыл(?:ся|ась)") to Move(near = 3f),
                // Round the listener only when the text says so; round a table — off to another spot in the room.
                rx("заш(?:ёл|ел|ла) (?:за спину|сзади|со спины)|обош(?:ёл|ел|ла|ли) (?:сзади|вокруг (?:него|неё|нее|меня|нас))") to Move(around = true),
                rx("обош(?:ёл|ел|ла|ли)|обогнул[аи]?|заш(?:ёл|ел|ла) с другой стороны") to Move(near = 1.5f),
                rx("вернул(?:ся|ась|ись)") to Move.BACK,
                rx("вош(?:ёл|ел|ла|ли)|приш(?:ёл|ел|ла|ли)|появил(?:ся|ась|ись)|вбежал[аи]?|заш(?:ёл|ел|ла|ли) в|прибежал[аи]?|подъехал[аи]?|приехал[аи]?") to Move.ARRIVE)
            fun begin(live: Boolean, scope: String = "default", place: String? = lastSpace) = synchronized(Companion) {
                if (scope !in states && states.size >= 8) states.remove(states.keys.first())
                val s = states.getOrPut(scope) { State() }
                Turns(live, scope, s, if (place == "unchanged") s.place else place, place != "unchanged")
            }
        }
    }
    /** Footsteps of a character walking in the author's text: [word] of the piece where the verb stands, [from]/[to]
     * places (−1…1 = ×180°, may pass behind), [kind] — the floor of the scene's space. */
    data class Step(val word: Int, val from: Float, val to: Float, val kind: String, val fromNear: Float = 1f, val toNear: Float = 1f)
    fun scope(ctx: Context, owner: String): String = com.brahmadeo.supertonic.tts.books.BookMatcher.recognised.value?.let {
        "$owner/${it.book}/${it.section}"
    } ?: "$owner/unmatched"
    fun steps(ctx: Context, text: String, owner: String = "tts"): List<Step> {
        if (!stereo(ctx) || !com.brahmadeo.supertonic.tts.spatial.HeadphoneScene.background(ctx)) return emptyList()
        if (!prefs(ctx).getBoolean("ambience_events", false)) return emptyList()
        val found = Turns.actions(text, cast = com.brahmadeo.supertonic.tts.books.BookMatcher.recognised.value?.let { pos ->
                com.brahmadeo.supertonic.tts.books.BookLibrary.get(ctx, pos.book)?.castOf(pos.section)?.characters }.orEmpty())
            .filter { (_, m) -> !m.line && (m.near != 1f || m.around || m === Move.BACK || m === Move.ARRIVE) }
        if (found.isEmpty()) return emptyList()
        val kind = when (lastSpace) {
            "vehicle", "car" -> return emptyList()
            "outdoor" -> "footsteps_gravel"
            "stairwell" -> "footsteps_stairs_stone"
            "cave", "tunnel", "bathroom", "corridor", "hall" -> "footsteps_stone"
            else -> "footsteps_wood"
        }
        val (seats, moves, last) = Turns.snapshot(scope(ctx, owner))
        val cast = com.brahmadeo.supertonic.tts.books.BookMatcher.recognised.value?.let { pos ->
            com.brahmadeo.supertonic.tts.books.BookLibrary.get(ctx, pos.book)?.castOf(pos.section)?.characters }.orEmpty()
        val scale = StagePlacesScale.of(ctx)
        val pending = moves.toMutableMap()
        val present = seats.toMutableMap()
        val namesHere = cast.any { c -> (c.forms + c.name).any { it.length > 2 && text.contains(it, ignoreCase = true) } }
        return found.mapNotNull { (at, m) ->
            val word = Regex("\\p{L}+").findAll(text.substring(0, at)).count()
            val entering = m === Move.BACK || m === Move.ARRIVE
            val key = Turns.subject(text, at, cast) ?: if (entering || namesHere) null else last
            if (entering && (key == null || key !in present)) {
                // Somebody comes in: steps from the door behind, on the emptier side, to their place in the circle
                // (the same place [Turns.motion] gives them, so the voice comes from where the steps stopped).
                val side = Turns.arrivalSide(present.values)
                val seat = Turns.free(present.values, side)
                key?.let { present[it] = seat }
                val people = present.size + if (key == null) 1 else 0
                val to = Turns.target(if (people >= 2) seat else seat * Turns.SOLO, Move.STAY)
                return@mapNotNull Step(word, side * 165f * scale / 180f, to * scale / 180f, kind, 2.5f, 1f)
            }
            key ?: return@mapNotNull null
            val seat = present[key] ?: return@mapNotNull null
            val before = pending[key] ?: Move.STAY
            val after = if (entering) Move.STAY else before.merge(m)
            pending[key] = after
            val base = Turns.base(present, seat)
            val from = Turns.target(base, before); val to = Turns.target(base, after)
            if (from == to && before.near == after.near) null else Step(word, from * scale / 180f, to * scale / 180f,
                kind, before.near, after.near)
        }
    }
    /** A character's posture and distance in the scene. */
    /** [line]: describes how this very line sounds (whispered in the ear, called from the kitchen), not a movement:
     * applies to the line the remark belongs to and is not kept. */
    data class Move(val elevation: Float = 0f, val near: Float = 1f, val around: Boolean = false, val ear: Boolean = false,
                    val line: Boolean = false,
                    /** A place the text named (not a movement): its angle is exact, the distance only sounds. */
                    val placed: Boolean = false) {
        /** Standing up keeps the distance, coming closer keeps the posture; walking round replaces the place. */
        fun merge(next: Move) = Move(if (next.elevation != 0f) next.elevation else elevation,
            if (next.near != 1f) next.near else if (next.around) 1f else near, next.around || (around && next.near == 1f),
            next.ear || (ear && next.near == 1f && !next.around))
        companion object { val STAY = Move(); val BACK = Move(0f, 1f); val ARRIVE = Move(0f, 1f) }
    }
    /** «Ширина стереосцены» as a factor of the seat angles (70 % — as designed, 0 — everybody in the middle). */
    object StagePlacesScale { fun of(ctx: Context) = (width(ctx) / 70f).coerceIn(0f, 1.15f) }
    /** How far from the listener a delivery sounds in the virtual room: a whisper is close, a shout fills the room. */
    fun distance(delivery: Delivery): Float = when (delivery) {
        // 0: a thought — inside the head, no room (the renderer keeps it dry and centred).
        Delivery.THOUGHT -> 0f
        Delivery.WHISPER -> WHISPER; Delivery.MUTTER -> 0.8f; Delivery.QUIET -> 0.9f; Delivery.SHOUT -> 1.45f; Delivery.LOUD -> 1.2f; else -> 1f
    }
    const val WHISPER = 0.55f
    /** A sound event sounds in the middle (the user's choice): the stage is for the people; only a walking character's
     * footsteps move ([steps]). */
    @Suppress("UNUSED_PARAMETER")
    fun eventPan(ctx: Context): Float = 0f

    /** A short soft room for thoughts — the voice sounds «inside», not in the scene. */
    val THOUGHT_ROOM = com.brahmadeo.supertonic.tts.ambience.VoiceRoom.Room("thought", 0.62f, 0.5f, 0.06f)

    private val current = ThreadLocal<Pair<Delivery, Float>?>()
    /** Synthesis of [block] with this delivery and stage place (read by [SupertonicTTS] and the output). */
    fun <T> with(delivery: Delivery, pan: Float, stage: Stage? = null, block: () -> T): T {
        val was = current.get(); current.set(delivery to pan)
        val wasStage = stageNow.get(); stageNow.set(stage)
        try { return block() } finally { current.set(was); stageNow.set(wasStage) }
    }
    /** Where exactly a character stands for the headphone scene: [elevation] (degrees: stood up / sat down),
     * [near] (distance factor: came closer < 1 < walked away) and [who] (a stable id: the same speaker walks between
     * places, another one appears at once). */
    data class Stage(val elevation: Float = 0f, val near: Float = 1f, val who: Int = 1)
    private val stageNow = ThreadLocal<Stage?>()
    fun stage(): Stage = stageNow.get() ?: Stage()
    fun delivery(): Delivery = current.get()?.first ?: Delivery.NORMAL
    /** The space of the scene the piece being synthesized belongs to («outdoor», «room», «hall»… from the book's scene
     * acoustics; null — unknown, an ordinary room). Set by the synthesis thread, read by the headphone renderer. */
    private val spaceNow = ThreadLocal<String?>()
    /** The space of the last piece that sounded: action sounds happen there too. */
    @Volatile var lastSpace: String? = null
    fun space(): String? = spaceNow.get()
    fun setSpace(space: String?, live: Boolean) { spaceNow.set(space); if (live) lastSpace = space }
    fun pan(): Float = current.get()?.second ?: 0f

    /** 16-bit mono PCM → interleaved stereo with [pan] (−1 left … 1 right); the middle keeps full level in both. */
    fun stereo(mono: ByteArray, pan: Float): ByteArray {
        val left = (1f - pan.coerceAtLeast(0f)); val right = (1f + pan.coerceAtMost(0f))
        if (mono.size >= 512) {
            com.brahmadeo.supertonic.tts.utils.NativeAudioDsp.stereo(mono, left, right)?.let { return it }
        }
        val out = ByteArray(mono.size * 2)
        var i = 0; var o = 0
        while (i + 1 < mono.size) {
            val s = ((mono[i + 1].toInt() shl 8) or (mono[i].toInt() and 0xFF)).toShort().toInt()
            val l = (s * left).toInt(); val r = (s * right).toInt()
            out[o] = l.toByte(); out[o + 1] = (l shr 8).toByte(); out[o + 2] = r.toByte(); out[o + 3] = (r shr 8).toByte()
            i += 2; o += 4
        }
        return out
    }
}
