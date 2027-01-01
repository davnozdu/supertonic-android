package com.brahmadeo.supertonic.tts.cards

import android.content.Context
import android.util.Log
import com.brahmadeo.supertonic.tts.ruaccent.RuAccent2
import com.brahmadeo.supertonic.tts.ambience.Loudness
import com.brahmadeo.supertonic.tts.books.EventKinds
import com.brahmadeo.supertonic.tts.books.prepare.BookPreparation
import com.brahmadeo.supertonic.tts.llm.LlmProviders
import com.brahmadeo.supertonic.tts.service.CallWait
import java.io.File
import java.util.concurrent.Executors

/** Одна открытка от текста до файла. Работает в потоке службы; [cancel] прерывает на любом шаге. */
internal class CardMaker(private val ctx: Context, private val card: Card, private val progress: (String, Int) -> Unit) {
    @Volatile private var stopped = false
    private val cloud = LlmProviders.CloudCancellation()
    private val notes = LinkedHashSet<String>()
    val cancelled get() = stopped
    fun cancel() { stopped = true; cloud.cancel() }
    private fun check() { if (stopped) throw InterruptedException("cancelled") }

    fun make(): Card {
        if (card.request.recording.isNotEmpty()) return CardSounds(ctx, card.id.hashCode()) { stopped }.use { CardTakeMaker(ctx, card, notes, cloud, { stopped }, progress).make(it) }
        val request = card.request.let { if (it.text.isBlank()) write(it) else it }
        // Процесс мог подняться ради открытки: главный экран и служба чтения, которые готовят движок, не запускались.
        com.brahmadeo.supertonic.tts.SupertonicTTS.setApplicationContext(ctx)
        return CardSounds(ctx, card.id.hashCode()) { stopped }.use { make(request, it) }
    }

    private fun make(request: CardRequest, sounds: CardSounds): Card {
        progress("Расставляю звуки", 3)
        val plan = plan(request)
        val script = plan.script
        if (script.paragraphs.isEmpty()) throw CardProblem("В тексте нет слов")
        val language = CardLanguage.of(script.paragraphs.joinToString("\n"))
        val sad = plan.design.scenes.firstOrNull()?.music == CardTheme.SAD.key
        val actors = CardCast(ctx, card.id.hashCode(), language, notes, cloud, sad) { stopped }
        val fish = fish(request, language)
        if (fish == null) return assemble(plan, actors.phone(script, request), sounds)
        return try { assemble(plan, actors.fish(script, request, fish), sounds) } catch (e: FishAudio.Problem) {
            check()
            // Два голоса в одной записи хуже одного: начинаем сначала голосом телефона.
            val reader = try { actors.phone(script, request.copy(voice = "", people = request.people.map { if (it.voice.startsWith(FishAudio.PREFIX)) it.copy(voice = "") else it })) } catch (none: CardProblem) { throw CardProblem(e.message.orEmpty()) }
            notes += "${e.message}. Прочитал голос телефона"
            assemble(plan, reader, sounds)
        }
    }

    private fun fish(request: CardRequest, language: String): FishAudio.Voice? {
        val chosen = FishAudio.voice(ctx, request.voice)
        if (!FishAudio.ready(ctx)) { if (chosen != null) notes += "Fish Audio выключен: голос выбран автоматически"; return null }
        if (chosen != null) return chosen
        if (request.voice.isNotEmpty() && language == "ru") return null
        if (request.voice.isNotEmpty()) notes += "Выбранный голос читает только по-русски: голос подобран по языку"
        return FishAudio.auto(language, request.kind != CardKind.TALE)
    }

    private class Plan(val request: CardRequest, val script: CardScript, val design: CardDesign)

    private fun write(request: CardRequest): CardRequest {
        progress("Пишу текст", 1)
        val several = request.people.isNotEmpty() || request.style == CardStyle.RADIO || request.voices && !Regex(CardTheme.GRIEF).containsMatchIn(request.facts.lowercase())
        val (title, text) = write(ctx, request.kind, request.facts, several, cloud, request.people, request.style)
        return request.copy(text = text, musicHint = request.musicHint.ifEmpty { request.style.music }, title = if (request.title == request.kind.title && title.isNotEmpty()) title else request.title)
    }

    private fun plan(request: CardRequest): Plan {
        val hint = request.musicHint.takeIf { it.isNotEmpty() }?.let { h -> (CardTheme.of(h) ?: CardTheme.entries.firstOrNull { it.label == h } ?: CardTheme.described(h))?.key ?:
            runCatching { com.brahmadeo.supertonic.tts.ambience.MusicPrompt.english(ctx, h) }.getOrNull() }
        check()
        val script = CardScript.of(request.text)
        fun simple(s: CardScript, place: String = "", music: String? = null, mood: String? = null) = CardDesign(listOf(CardDesign.Scene(0,
            bed(request, place, s.party, music == CardTheme.SAD.key), hint ?: music?.ifEmpty { null } ?: CardTheme.guess(request.text, request.kind).key, mood?.ifEmpty { null } ?: request.kind.mood)), s.under)
        // Метки уже стоят (написала модель или поставил человек) — их и слушаем.
        if (script.marked) {
            val about = if (request.kind == CardKind.TALE || !request.sounds) null else mark(ctx, request.kind, request.text, cloud, marked = true)
            return Plan(request, script, if (about == null) simple(script) else simple(script, about.place, about.music, about.mood))
        }
        if (request.kind == CardKind.TALE || !request.sounds) return Plan(request, script, simple(script))
        // Длинный рассказ оформляется местами и событиями; короткая открытка — метками, как поздравление.
        if (request.kind == CardKind.TEXT && request.text.length > 3000) return Plan(request, script, design(request, script.paragraphs, hint))
        val marks = mark(ctx, request.kind, request.text, cloud, voices = (request.voices || request.people.isNotEmpty()) && script.voices.all { it == null }, people = request.people)
        check()
        if (marks == null) { notes += "Облачная LLM не ответила: звуки не расставлены. Их можно поставить самому кнопкой «Изменить»"; return Plan(request, script, simple(script)) }
        val done = CardScript.of(marks.text)
        return Plan(request.copy(text = marks.text), done, simple(done, marks.place, marks.music, marks.mood))
    }

    private fun assemble(plan: Plan, voice: CardReader, sounds: CardSounds): Card {
        val request = plan.request
        val name = CardStore.fileName(request.title)
        val target = File(CardStore.dir(ctx, card.id), name)
        val aac = CardAac(target)
        try {
            val mixer = CardMixer(aac::write)
            read(plan, voice, sounds, mixer)
            check()
            progress("Сохраняю", 99)
            aac.finish()
            val credits = listOfNotNull(voice.credit) + sounds.credits
            runCatching { CardTags.write(target, mapOf("\u00a9nam" to request.title, "\u00a9ART" to "Skaz", "\u00a9cmt" to credits.joinToString("\n"), "cprt" to credits.joinToString("; "))) }
                .onFailure { Log.w("Cards", "tags: ${it.javaClass.simpleName}") }
            return card.copy(request = request, state = CardStore.DONE, error = "", file = name, seconds = mixer.seconds.toInt(), credits = credits,
                notes = notes.toList(), sampleVoice = voice.sample)
        } catch (e: Throwable) { aac.abort(); throw e } finally { voice.close() }
    }

    private fun design(request: CardRequest, paragraphs: List<String>, hint: String?): CardDesign {
        val source = runCatching { BookPreparation.source(ctx).withThinking(false) }.getOrNull()?.takeIf { it.providers.isNotEmpty() }
        if (source == null) { if (request.sounds) notes += "Облачная LLM не настроена: только голос и музыка"; return CardDesign.plain(request.kind, hint) }
        val scenes = ArrayList<CardDesign.Scene>(); val events = ArrayList<CardDesign.Event>()
        for (range in CardText.batches(paragraphs)) {
            val prompt = CardDesign.prompt(request.kind, request.title, paragraphs, range, scenes.lastOrNull(), EventKinds.promptList())
            val part = source.providers.firstNotNullOfOrNull { p ->
                check()
                try {
                    CardDesign.parse(LlmProviders.cloudRequest(source.config, prompt, CardDesign.SYSTEM, CardDesign.schema(), p == "gemini",
                        tokens = 4000, deadlineMs = 60_000, cancellation = cloud, provider = p, temperature = 0.2), paragraphs, range)
                } catch (e: Exception) { check(); Log.w("Cards", "design $p: ${e.javaClass.simpleName}"); null }
            }
            if (part == null) notes += "Облако не ответило: часть звуков пропущена"
            else { scenes += part.scenes; events += part.events }
        }
        if (scenes.isEmpty() || scenes[0].paragraph > 0) scenes.add(0, CardDesign.plain(request.kind).scenes[0])
        return CardDesign(if (hint == null) scenes else scenes.map { it.copy(music = hint) }, events)
    }

    private fun read(plan: Plan, voice: CardReader, sounds: CardSounds, mixer: CardMixer) {
        val request = plan.request; val paragraphs = plan.script.paragraphs; val design = plan.design
        val pool = Executors.newFixedThreadPool(CardReader.AHEAD)
        val total = paragraphs.sumOf { it.length }.coerceAtLeast(1); var read = 0
        fun next(i: Int): List<CardReader.Piece> {
            CallWait.hold(ctx, "Cards") { stopped }
            check()
            return voice.next(i).also {
                read += paragraphs[i].length
                progress("Читаю и свожу звук", 5 + (read * 93L / total).toInt())
            }
        }
        try {
            progress(voice.stage, 5)
            voice.open(paragraphs, plan.script.voiced, pool)
            // Громкость голоса меряется по первым секундам и дальше одна: музыка и звуки стоят относительно неё.
            val first = ArrayDeque<List<CardReader.Piece>>()
            while (first.size < paragraphs.size && first.sumOf { p -> p.sumOf { it.pcm.size } } < CardMixer.RATE * 4) first += next(first.size)
            val gains = HashMap<CardSpeaker?, Float>(); val heard = HashMap<CardSpeaker?, ArrayList<CardReader.Piece>>()
            fun gain(i: Int, pieces: List<CardReader.Piece>): Float {
                val who = plan.script.voices[i]
                gains[who]?.let { return it }
                // Голоса и движки разной громкости: каждый меряется отдельно, пока не наберётся три секунды.
                val all = heard.getOrPut(who) { ArrayList() }.apply { addAll(pieces) }
                return gain(all).also { g -> if (all.sumOf { it.pcm.size } > CardMixer.RATE * 3) { gains[who] = g; heard.remove(who) } }
            }
            var gain = 1f
            var music = ""; var place = ""
            for (i in paragraphs.indices) {
                val scene = design.scenes.lastOrNull { it.paragraph == i }
                val pieces = first.removeFirstOrNull() ?: next(i)
                gain = gain(i, pieces)
                var turned = false
                if (scene != null) {
                    if (request.music && scene.music != music) sounds.music(scene).let {
                        music = scene.music
                        // Музыки для поворота не нашлось: пусть играет прежняя.
                        if (it.isNotEmpty()) { turned = true; mixer.music(it) } else if (i == 0) notes += "Музыку скачать не удалось: нужен интернет"
                    }
                    if (request.background && scene.place != place) { place = scene.place; turned = true; mixer.bed(sounds.place(place, lead = !mixer.hasMusic)) }
                }
                val cues = plan.script.cues[i].orEmpty().takeIf { request.sounds }.orEmpty()
                if (cues.isNotEmpty()) {
                    // Начало: музыка вступает, на ней первые звуки. В середине диктор ждёт, пока они прозвучат, хвост уходит под речь.
                    if (i == 0 && mixer.hasMusic) mixer.pause(1.2, open = true) else mixer.pause(0.25)
                    mixer.pause(cue(cues, sounds, mixer).first)
                } else if (i == 0) mixer.pause(if (mixer.hasMusic) 4.5 else if (mixer.hasBed) 2.0 else 0.3, open = true)
                else mixer.pause(if (turned) 3.5 else if (plan.script.voices[i] != plan.script.voices[i - 1]) 0.3 else if (paragraphs[i - 1].length < 60 && paragraphs[i - 1].last().isLetterOrDigit()) 1.0 else 0.45, open = turned)
                val events = if (request.sounds) design.events.filter { it.paragraph == i } else emptyList()
                val used = HashSet<CardDesign.Event>()
                for (piece in pieces) {
                    check()
                    for (e in events) if (e !in used) {
                        val at = CardText.position(piece.text, e.quote) ?: continue
                        used += e
                        sounds.event(e)?.let { mixer.event(it, (at * piece.pcm.size - CardMixer.RATE * 0.25f).toInt()) }
                    }
                    mixer.voice(piece.pcm, gain)
                }
            }
            if (voice.sample) {
                mixer.pause(1.2)
                voice.notice().forEach { mixer.voice(it.pcm, gain) }
            }
            val end = plan.script.cues[paragraphs.size].orEmpty().takeIf { request.sounds }.orEmpty()
            val tail = if (end.isEmpty()) 0.0 else { mixer.pause(0.25); cue(end, sounds, mixer).second }
            mixer.finish(maxOf(if (mixer.hasMusic) 6.0 else if (mixer.hasBed) 3.0 else 0.6, tail * 1.6))
        } finally { pool.shutdownNow() }
    }

    /** Ставит звуки одной метки внахлёст. Пауза речи и время до конца последнего звука, секунды. */
    private fun cue(cues: List<Cue>, sounds: CardSounds, mixer: CardMixer): Pair<Double, Double> {
        var at = 0f; var hold = 0f; var end = 0f
        for (c in cues) {
            val clip = sounds.cue(c) ?: continue.also { notes += "Нет звука «${c.label}»" }
            val length = minOf(clip.frames.toFloat() / CardMixer.RATE, c.seconds)
            mixer.layer(clip, at, c.seconds)
            hold = maxOf(hold, at + minOf(length, 1.8f)); end = maxOf(end, at + length); at += c.lead
        }
        return minOf(hold, 4.5f).toDouble() to end.toDouble()
    }

    private fun gain(pieces: List<CardReader.Piece>): Float {
        val stereo = FloatArray(pieces.sumOf { it.pcm.size } * 2); var at = 0
        for (p in pieces) for (s in p.pcm) { stereo[at++] = s / 32768f; stereo[at++] = s / 32768f }
        val measured = Loudness.integrated(stereo, CardMixer.RATE)
        return if (measured.isFinite()) CardMixer.db((-17.0 - measured).coerceIn(-8.0, 10.0)) else 1f
    }

    companion object {
        private const val PARTY = "cheerful party guests chatting in a room"
        private const val HOME = "quiet cozy room with crackling fireplace"

        /** Музыку выключили ради фона — он обязан быть. */
        private fun bed(request: CardRequest, place: String, party: Boolean, sad: Boolean) =
            if (place.isNotEmpty() || sad) place else if (party && request.kind != CardKind.TALE) PARTY else if (!request.music) HOME else ""

        /** Кто пишет открытки: сначала ChatGPT по подписке, если в него вошли, потом остальные облака в порядке из настроек. */
        internal fun writers(ctx: Context, creative: Boolean = true): Pair<com.brahmadeo.supertonic.tts.llm.LlmConfig, List<String>>? {
            val source = runCatching { BookPreparation.source(ctx).withThinking(false) }.getOrNull() ?: return null
            if (!source.config.chatgptSigned) return source.config to source.providers
            if (!creative) return source.config to listOf("chatgpt") + (source.providers - "chatgpt")
            val model = source.config.chatgptCardModel.ifBlank { runCatching { com.brahmadeo.supertonic.tts.llm.ChatGptApi.writer(LlmProviders.models(source.config, false, "chatgpt")) }.getOrNull().orEmpty() }
            val effort = source.config.chatgptCardEffort
            return source.config.copy(chatgptModel = model, chatgptThinking = effort != "none", chatgptEffort = effort) to listOf("chatgpt") + (source.providers - "chatgpt")
        }

        private fun <T> ask(ctx: Context, system: String, prompt: String, schema: org.json.JSONObject, temperature: Double,
                            stop: LlmProviders.CloudCancellation, parse: (String) -> T): T? {
            val (config, providers) = writers(ctx, creative = temperature >= 0.5) ?: return null
            return providers.firstNotNullOfOrNull { p ->
                stop.check()
                try {
                    parse(LlmProviders.cloudRequest(config, prompt, system, schema, p == "gemini", tokens = 3000, deadlineMs = if (p == "chatgpt" && config.chatgptThinking) 150_000 else 60_000,
                        cancellation = stop, provider = p, temperature = temperature))
                } catch (e: Exception) { stop.check(); Log.w("Cards", "ask $p: ${e.javaClass.simpleName} ${e.message.orEmpty().take(80)}"); null }
            }
        }

        /** Название и текст по фактам. */
        fun write(ctx: Context, kind: CardKind, facts: String, voices: Boolean, stop: LlmProviders.CloudCancellation, people: List<CardPerson> = emptyList(), style: CardStyle = CardStyle.PLAIN): Pair<String, String> =
            (if (style.rhymed) poem(ctx, kind, facts, voices, stop, people, style) else
                ask(ctx, CardWriting.SYSTEM, CardWriting.prompt(kind, facts, voices, people, today(), style), CardWriting.planned(), 0.7, stop) { CardWriting.parse(it) })
                ?: throw CardProblem("Облачная LLM не ответила, текст не написан. Проверьте «Модели LLM и ключи»")

        private fun today() = java.text.SimpleDateFormat("d MMMM yyyy", java.util.Locale("ru")).format(java.util.Date())

        /** Стихи: два черновика сразу, счёт слогов и ударений выбирает лучший, потом весь текст целиком перечитывает редактор: смысл и порядок счёт не слышит.
         * Четверостишия из разных черновиков не смешиваются: они продолжают друг друга. Звуки и голоса — отдельной просьбой. */
        private fun verses(ctx: Context, kind: CardKind, facts: String, stop: LlmProviders.CloudCancellation, people: List<CardPerson>, style: CardStyle): Pair<String, String>? {
            val ditty = style == CardStyle.DITTY
            fun heard(text: String): List<CardVerse.Stanza> {
                val parts = CardVerse.stanzas(text); val marked = RuAccent2.mark(ctx, parts.joinToString("\n\n") { it.joinToString("\n") }, true)?.let { CardVerse.stanzas(it) }?.takeIf { m -> m.map { it.size } == parts.map { it.size } } ?: parts
                // Разметка нужна только слуху: её «ё» бывает ошибочной («полный лёс»), в стихах остаются слова поэта.
                return marked.zip(parts) { m, own -> CardVerse.check(m, ditty).let { CardVerse.Stanza(own, it.rhyme, it.rhythm, it.faults) } }
            }
            fun plain(s: List<CardVerse.Stanza>) = s.joinToString("\n\n") { it.lines.joinToString("\n") }.replace("\u0301", "")
            fun worth(s: List<CardVerse.Stanza>) = if (s.size < 2) 0.0 else s.sumOf { it.score } / s.size
            val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
            val drafts = try {
                (0 until 2).map { pool.submit<CardWriting.Poem?> { ask(ctx, CardWriting.POET, CardWriting.poem(kind, facts, style, people, today()), CardWriting.poemSchema(), 0.8, stop) { CardWriting.poem(it) } } }
                    .mapNotNull { f -> try { f.get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e } }
            } finally { pool.shutdownNow() }
            stop.check()
            val heardAll = drafts.map { it to heard(it.text) }.filter { it.second.isNotEmpty() }
            val (draft, first) = heardAll.maxByOrNull { worth(it.second) } ?: return null
            var best = first
            Log.i("Cards", "verse drafts: ${heardAll.joinToString { "%.2f".format(worth(it.second)) }}")
            for (round in 0 until 2) {
                val faults = best.withIndex().flatMap { (i, s) -> s.faults.map { "четверостишие ${i + 1}, $it" } }
                if (round > 0 && faults.isEmpty()) break
                val made = ask(ctx, CardWriting.POET, CardWriting.polish(style, plain(best), facts, faults, today()), CardWriting.schema(), 0.5, stop) { CardWriting.parse(it) } ?: break
                val next = heard(made.second); if (next.size != best.size) continue
                // Исправленное берётся, только если на слух оно не хуже.
                if (worth(next) >= worth(best) - 0.03) best = next
                Log.i("Cards", "verse round ${round + 1}: %.2f, taken ${best === next}".format(worth(next)))
            }
            return draft.title to listOf(draft.opening, plain(best), draft.closing).filter { it.isNotBlank() }.joinToString("\n\n")
        }
        private fun poem(ctx: Context, kind: CardKind, facts: String, voices: Boolean, stop: LlmProviders.CloudCancellation, people: List<CardPerson>, style: CardStyle): Pair<String, String>? {
            val (title, verse) = verses(ctx, kind, facts, stop, people, style) ?: return null
            val text = CardStyle.flow(verse)
            return title to (mark(ctx, kind, text, stop, voices = voices, people = people, about = "Это стихи: метки звуков, голоса и интонации ставь только между строками текста, то есть перед началом строки или в самом её конце, не внутри. Первая и последняя строки — обращение и прощание прозой. Поздравляет один человек — весь текст читает один голос, остальные могут только подхватить самую последнюю фразу. Поздравляют несколько — голос меняется между строками текста.")?.text ?: text)
        }

        /** Текст для телесуфлёра: без звуков и голосов, части через пустую строку. */
        fun script(ctx: Context, facts: String, style: CardStyle): String {
            val stop = LlmProviders.CloudCancellation()
            val made = if (style.rhymed) verses(ctx, CardKind.GREETING, facts, stop, emptyList(), style)
                else ask(ctx, CardWriting.SYSTEM, CardWriting.speech(facts, today()), CardWriting.planned(), 0.7, stop) { CardWriting.parse(it) }
            return made?.second?.replace(Regex("\\[[^\\]]*\\]"), "")?.replace(Regex(" {2,}"), " ")?.trim() ?: throw CardProblem("Облачная LLM не ответила, текст не написан. Проверьте «Модели LLM и ключи»")
        }

        /** null: облака нет или оно не ответило. */
        fun mark(ctx: Context, kind: CardKind, text: String, stop: LlmProviders.CloudCancellation, marked: Boolean = false, voices: Boolean = false, people: List<CardPerson> = emptyList(), about: String = ""): CardMarks? {
            val lines = CardMarks.lines(text)
            return ask(ctx, CardMarks.SYSTEM, CardMarks.prompt(kind, lines, marked, voices, people, about), CardMarks.schema(), 0.3, stop) { CardMarks.parse(it, lines, voices, people) }
        }
    }
}
