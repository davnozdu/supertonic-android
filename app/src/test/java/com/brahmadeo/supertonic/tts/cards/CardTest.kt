package com.brahmadeo.supertonic.tts.cards

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

class CardTest {
    private val rate = CardMixer.RATE
    private fun tone(seconds: Double, level: Int, hz: Double) = ShortArray((seconds * rate).toInt() * 2) {
        (level * kotlin.math.sin(2 * Math.PI * hz * (it / 2) / rate)).toInt().toShort() }
    private fun rms(pcm: ShortArray, from: Double, to: Double): Double {
        val a = (from * rate).toInt() * 2; val b = (to * rate).toInt() * 2
        var s = 0.0; for (i in a until b) s += pcm[i].toDouble() * pcm[i]
        return sqrt(s / (b - a))
    }
    private fun mix(work: (CardMixer) -> Unit): ShortArray {
        val parts = ArrayList<ShortArray>(); val m = CardMixer { parts += it }
        work(m)
        val out = ShortArray(parts.sumOf { it.size }); var at = 0
        for (p in parts) { p.copyInto(out, at); at += p.size }
        assertEquals(m.frames * 2, out.size.toLong())
        return out
    }

    @Test fun musicGoesUnderTheVoiceAndFadesOut() {
        val out = mix { m ->
            m.music(listOf(CardClip(tone(5.0, 6000, 300.0), 1f)))
            m.pause(6.0, open = true)
            m.voice(ShortArray(rate * 6), 1f)
            m.pause(6.0, open = true)
            m.finish(4.0)
        }
        val open = rms(out, 3.0, 4.5); val under = rms(out, 9.0, 11.0)
        assertEquals(CardMixer.MUSIC_UNDER.toDouble(), under / open, 0.02)
        assertTrue("ушла под голос до первого слова", rms(out, 5.95, 6.0) < open * 0.35)
        assertTrue("поднялась в паузе", rms(out, 14.5, 16.0) > open * 0.8)
        assertTrue("растворилась", rms(out, 21.95, 22.0) < open * 0.05)
    }

    @Test fun loopHasNoGapOrJump() {
        val out = mix { m -> m.music(listOf(CardClip(tone(3.0, 8000, 200.0), 1f), CardClip(tone(4.0, 8000, 200.0), 1f))); m.pause(20.0); m.finish(1.0) }
        var t = 4.0
        while (t < 19) { assertTrue("провал на $t", rms(out, t, t + 0.05) > 0.4 * 8000 / sqrt(2.0) * CardMixer.MUSIC_UNDER); t += 0.05 }
        for (i in rate * 4..rate * 19) assertTrue(abs(out[i * 2] - out[i * 2 - 2]) < 700)
    }

    @Test fun loudPeaksDoNotWrap() {
        val out = mix { m -> m.bed(listOf(CardClip(tone(2.0, 32000, 90.0), 1f))); m.voice(ShortArray(rate * 2) { 32767 }, 1.5f); m.finish(0.3) }
        assertTrue(out.take(rate * 2).all { it >= 0 })
        assertTrue(out.max() <= 32767 * 0.83)
    }

    @Test fun eventsPlayAtTheirPlaceAndNeverTogether() {
        val clip = CardClip(tone(6.0, 9000, 500.0), 1f)
        val out = mix { m ->
            assertTrue(m.event(clip, rate)); assertFalse(m.event(clip, rate * 2)); assertTrue(m.event(clip, rate * 6))
            m.voice(ShortArray(rate * 12), 1f); m.finish(0.3)
        }
        assertEquals(0.0, rms(out, 0.0, 0.99), 0.1)
        assertTrue(rms(out, 1.1, 4.0) > 5000)
        assertEquals("обрезан на 4 с", 0.0, rms(out, 5.1, 5.9), 0.1)
        assertTrue(rms(out, 6.1, 9.0) > 5000)
    }

    @Test fun paragraphsAreCleanAndBounded() {
        val p = CardText.paragraphs("# Сказка\n\n**Жил-был** кот.\r\n***\n" + "Он гулял по двору. ".repeat(200))
        assertEquals("Сказка", p[0]); assertEquals("Жил-был кот.", p[1])
        assertTrue(p.all { it.length <= 1200 }); assertEquals(200, p.drop(2).sumOf { it.split("Он гулял").size - 1 })
        val b = CardText.batches(List(20) { "а".repeat(1000) })
        assertEquals((0..19).toList(), b.flatten()); assertTrue(b.size == 3)
        assertEquals(emptyList<IntRange>(), CardText.batches(emptyList()))
    }

    @Test fun quoteIsFoundInTheSpokenForm() {
        val spoken = "Вдруг раздался сту́к в две́рь, и всё зате́ихло."
        val at = CardText.position(spoken, "стук в дверь")!!
        assertEquals(spoken.indexOf("сту"), Math.round(at * spoken.length))
        assertNull(CardText.position(spoken, "звон колокольчика"))
        assertNull("дважды — не угадываем", CardText.position("стук в дверь и снова стук в дверь", "стук в дверь"))
        assertNull(CardText.position("и я", "и я")); assertNull(CardText.position("", "стук в дверь"))
    }

    @Test fun designKeepsOnlyWhatIsInTheText() {
        val p = listOf("Мороз стоял крепкий.", "В дверь тихо постучали.")
        val d = CardDesign.parse("""Вот: {"scenes":[{"paragraph":0,"place":"quiet winter night wind","music":"calm piano","mood":"calm"},{"paragraph":7,"place":"x","music":"y","mood":"z"}],
            "events":[{"paragraph":1,"quote":"тихо постучали","kind":"door_knock","sound":"soft knocks on a wooden door"},
            {"paragraph":0,"quote":"тихо постучали","kind":"door_knock","sound":"knocks"},{"paragraph":1,"quote":"дверь тихо","kind":"door_knock","sound":"стук"}]}""", p, 0..1)
        assertEquals(1, d.scenes.size); assertEquals(1, d.events.size)
        assertTrue(CardDesign.prompt(CardKind.TALE, "Т", p, 0..1, null, "door_knock").contains("[1] В дверь"))
        assertEquals("object", CardDesign.schema().getString("type"))
    }

    private fun said(vararg w: String) = w.mapIndexed { i, t -> FishText.Word(t, i.toDouble(), i + 0.5) }
    @Test fun marksBecomePausesAndLayers() {
        val s = CardScript.of("[хлопушка + ура] Дорогая Оля! [Смех, аплодисменты] Тебе тридцать лет [1].\nМы открываем [шампанское] эту бутылку для тебя. [наливают] [чокаются]")
        assertEquals(listOf("Дорогая Оля!", "Тебе тридцать лет [1].", "Мы открываем эту бутылку для тебя."), s.paragraphs)
        assertEquals(mapOf(0 to listOf(CardCue.POPPER, CardCue.CHEER), 1 to listOf(CardCue.LAUGH, CardCue.APPLAUSE), 3 to listOf(CardCue.POUR, CardCue.CLINK)), s.cues)
        assertEquals(listOf("cork_pop" to 2), s.under.map { it.kind to it.paragraph })
        assertTrue(CardText.position(s.paragraphs[2], s.under[0].quote)!! > 0.3f)
        assertTrue(s.party); assertFalse(CardScript.of("Просто текст [шёпотом].").marked)
        assertEquals("Привет! [смех] Да.", CardScript.known("Привет! [Смех] Да.[пауза]"))
    }
    @Test fun modelMarksNeverChangeWords() {
        val lines = CardMarks.lines("Liebe Oma, alles Gute zum Geburtstag! Du bist die Beste.\n\nProst!")
        val m = CardMarks.parse("""{"solemn":false,"music":"happy piano","mood":"happy","place":"","marks":[
            {"paragraph":0,"quote":"","sounds":["хлопушка"]},{"paragraph":0,"quote":"alles Gute zum Geburtstag","sounds":["ура","смех","нет такого"]},
            {"paragraph":0,"quote":"чего тут нет","sounds":["смех"]},{"paragraph":2,"quote":"Prost","sounds":["чокаются"]},{"paragraph":9,"quote":"","sounds":["смех"]}]}""", lines)
        assertEquals("[хлопушка] Liebe Oma, alles Gute zum Geburtstag! [ура + смех] Du bist die Beste.\n\nProst! [чокаются]", m.text)
        assertEquals(lines.filter { it.isNotBlank() }.flatMap(CardText::words), CardScript.of(m.text).paragraphs.flatMap(CardText::words))
        assertEquals(lines.joinToString("\n"), CardMarks.parse("""{"solemn":true,"marks":[{"paragraph":0,"quote":"","sounds":["ура"]}]}""", lines).text)
    }
    @Test fun languageIsHeardFromTheText() {
        for ((l, t) in listOf("ru" to "Дорогой Peter, поздравляем тебя!", "uk" to "Вітаю тебе з днем народження, бажаю щастя", "de" to "Lieber Peter, herzlichen Glückwunsch zum Geburtstag",
            "nl" to "Lieve Peter, gefeliciteerd met je verjaardag", "en" to "Dear Peter, happy birthday to you", "fr" to "Cher Pierre, joyeux anniversaire à toi",
            "es" to "Querido Pedro, feliz cumpleaños", "it" to "Caro Pietro, buon compleanno e tanti auguri", "pl" to "Wszystkiego najlepszego z okazji urodzin",
            "cs" to "Všechno nejlepší k narozeninám", "tr" to "Doğum günün kutlu olsun", "pt" to "Feliz aniversário, meu querido Pedro", "ru" to "Ура!", "en" to "Hooray")) assertEquals(t, l, CardLanguage.of(t))
    }
    @Test fun writtenTextKeepsOnlyKnownMarks() {
        val (title, text) = CardWriting.parse("""{"title":"Юбилей","text":"[барабанная дробь] Виктор! [улыбаясь] За тебя! [чокаются + ура]"}""")
        assertEquals("Юбилей", title); assertEquals("[барабанная дробь] Виктор!  За тебя! [чокаются + ура]", text)
        val r = CardRequest.of(JSONObject("""{"kind":"toast","facts":"Виктор, 60 лет"}""")); assertEquals("", r.text); assertFalse(r.roles)
        assertEquals(r, CardRequest.of(r.json()))
    }
    @Test fun toneIsForTheCloudVoiceOnly() {
        val s = CardScript.of("[хлопушка + радостно] Дорогая Оля! [шёпотом] Открой [1] подарок. [тепло] [ура] Мы тебя любим.\n[звук: fishing reel] Клюёт!")
        assertEquals(listOf("Дорогая Оля! Открой [1] подарок.", "Мы тебя любим.", "Клюёт!"), s.paragraphs)
        assertEquals(listOf("[happy] Дорогая Оля! [whispering] Открой (1) подарок.", "[warm and tender] Мы тебя любим.", "Клюёт!"), s.voiced)
        assertEquals(listOf(OwnCue("fishing reel")), s.cues[2]); assertEquals(listOf(CardCue.CHEER), s.cues[1]); assertTrue(s.toned)
        assertEquals(listOf("[happy] Дорогая Оля!", "[whispering] Открой (1) подарок."), FishText.sentences(s.voiced[0]))
        assertEquals("Дорогая Оля!", FishText.plain("[happy] Дорогая Оля!"))
        assertEquals(1, FishText.cuts(FishText.sentences(s.voiced[0]), said("Дорогая", "Оля", "Открой", "1", "подарок"))!!.size)
        val m = CardMarks.parse("""{"solemn":false,"marks":[{"paragraph":0,"quote":"Привет Оля","sounds":["смех"]}],"tones":[{"paragraph":0,"quote":"Как твои дела","tone":"с улыбкой"},{"paragraph":0,"quote":"Привет, Оля","tone":"радостно"},{"paragraph":0,"quote":"Привет","tone":"зло"}]}""", listOf("Привет, Оля! Как твои дела?"))
        assertEquals("[радостно] Привет, Оля! [смех] [с улыбкой] Как твои дела?", m.text)
    }
    @Test fun marksSoundTogether() {
        val clip = CardClip(tone(3.0, 4000, 500.0), 1f)
        val one = mix { it.layer(clip, 0f, 2f); it.pause(3.0); it.finish(0.3) }; val two = mix { it.layer(clip, 0f, 2f); it.layer(clip, 0f, 2f); it.pause(3.0); it.finish(0.3) }
        assertEquals(2.0, rms(two, 0.5, 1.5) / rms(one, 0.5, 1.5), 0.05); assertEquals(0.0, rms(two, 2.1, 2.9), 1.0)
    }

    @Test fun cloudVoiceIsCutBetweenSentences() {
        val parts = FishText.sentences("— Кто там? — спросил кот. — Это я! Ель-красавица, 5 лет.")
        assertEquals(listOf("— Кто там?", "— спросил кот.", "— Это я!", "Ель-красавица, 5 лет."), parts)
        val cuts = FishText.cuts(parts, said("Кто", "там", "спросил", "кот", "Это", "я", "Ель", "красавица", "5", "лет"))!!
        assertEquals(listOf(1.85, 3.85, 5.85), cuts.map { Math.round(it * 100) / 100.0 })
        assertNull(FishText.cuts(parts, said("Кто", "там")))
        assertNull(FishText.cuts(listOf("Кто там", "я"), said("Кто", "тамя")))
        assertEquals(emptyList<Double>(), FishText.cuts(listOf("Кот"), said("Кот")))
    }
    @Test fun cloudTextIsGroupedAndClean() {
        assertEquals("замок 5+5", FishText.clean("за\u0301м+ок 5+5"))
        assertEquals(listOf(0..1, 2..2, 3..3), FishText.groups(listOf("а".repeat(400), "б".repeat(400), "в".repeat(2000), "г"), 900))
    }

    @Test fun licenceHasAName() {
        assertEquals("CC BY 4.0", CardText.license("https://creativecommons.org/licenses/by/4.0/"))
        assertEquals("CC0", CardText.license("http://creativecommons.org/publicdomain/zero/1.0/")); assertEquals("CC0-1.0", CardText.license("CC0-1.0"))
    }

    @Test fun requestIsChecked() {
        val r = CardRequest.of(JSONObject().put("kind", "tale").put("text", "Жил-был кот.").put("voice", "ru-supertonic-my_Папа_a52493"))
        assertEquals("my_Папа_a52493", r.voice); assertEquals("Сказка", r.title); assertFalse(r.roles)
        assertEquals(r, CardRequest.of(r.json()))
        for (bad in listOf("", " …", "а".repeat(60_001))) assertThrows(IllegalArgumentException::class.java) { CardRequest.of(JSONObject().put("text", bad)) }
    }

    @Test fun voiceMarksGiveWordsToPeople() {
        val s = CardScript.of("[бубенцы] [голос: мужской] [тепло] Мама, с праздником! [голос: девочка + радостно] И от меня тоже! [смех]\n[голос: женский 2] Обнимаем. [голос: Игорь] Горько! [ура]")
        assertEquals(listOf("Мама, с праздником!", "И от меня тоже!", "Обнимаем.", "Горько!"), s.paragraphs)
        assertEquals(listOf("мужской", "девочка", "женский 2", "Игорь"), s.voices.map { it!!.label })
        assertEquals("[warm and tender] Мама, с праздником!", s.voiced[0]); assertEquals("[happy] И от меня тоже!", s.voiced[1])
        assertEquals(setOf(0, 2, 4), s.cues.keys)
        val one = CardScript.of("Привет. Это я.\nПока.")
        assertEquals(one.paragraphs.size, one.voices.size); assertTrue(one.voices.all { it == null })
        assertEquals("[голос: мужской] Да. [смех]", CardScript.known("[голос: мужской] Да. [смех] [ха]").trim())
    }

    @Test fun modelGivesVoicesWithoutTouchingWords() {
        val lines = listOf("Дорогой Витя, с юбилеем! Живи долго. За Витю!")
        val m = CardMarks.parse("""{"solemn":false,"music":"party","mood":"","place":"","marks":[{"paragraph":0,"quote":"За Витю","sounds":["чокаются"]}],"tones":[],
            "voices":[{"paragraph":0,"quote":"Дорогой Витя","voice":"женский"},{"paragraph":0,"quote":"За Витю","voice":"мужской"},{"paragraph":0,"quote":"Живи долго","voice":"робот"}]}""", lines, true)
        assertEquals("[голос: женский] Дорогой Витя, с юбилеем! Живи долго. [голос: мужской] За Витю! [чокаются]", m.text)
        assertEquals("party", m.music)
        assertFalse(CardMarks.parse("""{"solemn":false,"music":"рок","marks":[],"voices":[{"paragraph":0,"quote":"За Витю","voice":"мужской"}]}""", lines).text.contains("голос"))
    }

    @Test fun musicFitsTheOccasionWithoutTheCloud() {
        assertEquals(CardTheme.NEW_YEAR, CardTheme.guess("Мама, с Новым годом!", CardKind.GREETING))
        assertEquals(CardTheme.SAD, CardTheme.guess("Примите соболезнования", CardKind.GREETING))
        assertEquals(CardTheme.TENDER, CardTheme.described("спокойное пианино")); assertNull(CardTheme.described("тревожный синтезатор"))
        assertEquals(CardTheme.PARTY, CardTheme.guess("За друзей!", CardKind.TOAST)); assertEquals(CardTheme.TALE, CardTheme.guess("Под Новый год", CardKind.TALE))
        assertTrue(CardKind.entries.all { CardTheme.of(it.music) != null })
    }

    @Test fun frequentPlacesHaveARecording() {
        assertEquals("guests", CardPlace.of("Cheerful party guests chatting by the fireplace")); assertEquals("fire", CardPlace.of("quiet cozy room with crackling fireplace"))
        assertEquals("winter", CardPlace.of("quiet snowy street at night")); assertEquals("sea", CardPlace.of("calm sea waves"))
        assertNull(CardPlace.of("research office room tone"))
    }

    @Test fun namedPeopleSpeakInTheirVoices() {
        val people = listOf(CardPerson("Мама", CardSpeaker.Kind.WOMAN, note = "про пироги"), CardPerson("Ребёнок 1", CardSpeaker.Kind.GIRL), CardPerson("Ребёнок 2", CardSpeaker.Kind.BOY))
        assertEquals("Ребёнок 3", CardPerson.free("Ребёнок", people)); assertEquals("Мама 2", CardPerson.free("Мама", people)); assertEquals("Папа", CardPerson.free("Папа", people))
        assertEquals(CardSpeaker.Kind.GIRL, CardPerson.guess("Дочка Соня")); assertEquals(CardSpeaker.Kind.GRANDPA, CardPerson.guess("Дедушка")); assertEquals(CardSpeaker.Kind.MAN, CardPerson.guess("Олег"))
        val s = CardScript.of(CardScript.known("[голос: Мама] [весело] Ура! [голос: Ребёнок 1] Привет! [голос: Ребёнок 2] И я!"))
        assertEquals(people.map { it.speaker }, s.voices); assertEquals(CardTone.MERRY, CardTone.leading(s.voiced[0]))
        val back = CardPerson.of(org.json.JSONArray(people.map { it.json() })); assertEquals(people, back)
        val p = CardWriting.prompt(CardKind.GREETING, "С Новым годом", true, people); assertTrue("Ребёнок 2 (мальчик)" in p && "про пироги" in p)
        val m = CardMarks.parse("""{"solemn":false,"marks":[],"voices":[{"paragraph":0,"quote":"Ура","voice":"Ребёнок 2"},{"paragraph":0,"quote":"Всем","voice":"Дядя"}]}""", listOf("Ура! Всем привет!"), true, people)
        assertEquals("[голос: Ребёнок 2] Ура! Всем привет!", m.text)
    }

    @Test fun onePhraseIsEnough() {
        val r = quickCard("Поздравь Сашу, моего друга, с Новым годом", null)
        assertEquals(CardKind.GREETING, r.kind); assertTrue(r.text.isEmpty() && r.voices && r.music && r.background && r.people.isEmpty())
        assertEquals(CardKind.TOAST, quickCard("Тост за старых друзей", null).kind); assertEquals(CardKind.TALE, quickCard("Расскажи сказку про кота", null).kind)
        val me = CardPerson("Олег", CardSpeaker.Kind.MAN); assertEquals(listOf(me), quickCard("Поздравь Сашу", me).people)
        assertEquals(r, CardRequest.of(r.json()))
        assertTrue("Сегодня 30 декабря" in CardWriting.prompt(CardKind.GREETING, "Поздравь Сашу", today = "30 декабря 2026"))
    }

    /** Фразы — тон 200 Гц с тихим шумом комнаты между ними. */
    private fun spoken(rate: Int, seconds: Double, vararg at: Pair<Double, Double>): FloatArray {
        val r = java.util.Random(7)
        return FloatArray((rate * seconds).toInt()) { i -> val t = i.toDouble() / rate
            (r.nextGaussian() * 0.0008 + if (at.any { t >= it.first && t < it.second }) 0.2 * Math.sin(2 * Math.PI * 200 * t) else 0.0).toFloat() }
    }

    @Test fun liveSpeechIsFoundAndNotMoved() {
        val rate = 44100; val x = spoken(rate, 12.0, 1.0 to 3.0, 3.2 to 4.0, 6.0 to 9.0)
        val spans = CardTake.spans(x, rate)
        assertEquals(2, spans.size)
        assertEquals(0.9, spans[0].from.toDouble() / rate, 0.06); assertEquals(4.1, spans[0].to.toDouble() / rate, 0.06); assertEquals(5.9, spans[1].from.toDouble() / rate, 0.06)
        val y = CardTake.clean(x, rate, spans); assertEquals(x.size, y.size)
        fun rms(z: FloatArray, a: Double, b: Double): Double { var e = 0.0; for (i in (a * rate).toInt() until (b * rate).toInt()) e += z[i] * z[i]; return Math.sqrt(e / ((b - a) * rate)) }
        assertEquals(rms(x, 7.0, 8.0), rms(y, 7.0, 8.0), 0.02); assertTrue(rms(y, 10.0, 11.5) < rms(x, 10.0, 11.5) * 0.6)
        val under = CardTake.under(x.size, rate, spans)
        assertTrue(under[(7.0 * rate / CardTake.BLOCK).toInt()]); assertFalse(under[(4.9 * rate / CardTake.BLOCK).toInt()]); assertFalse(under[(11.0 * rate / CardTake.BLOCK).toInt()])
        assertTrue(CardTake.spans(FloatArray(rate * 3), rate).isEmpty())
        assertTrue(CardTake.spans(spoken(rate, 42.0, 0.5 to 41.0), rate).let { it.size >= 3 && it.all { s -> s.to - s.from <= rate * 18.3 } })
    }

    @Test fun liveTrackKeepsEverySample() {
        val rate = CardMixer.RATE; val x = FloatArray(rate * 5) { if (it == rate * 2 + 13) 0.5f else 0f }
        val out = java.io.ByteArrayOutputStream(); var frames = 0; var peak = -1
        val m = CardMixer { p -> for (i in 0 until p.size / 2) if (p[i * 2] > 10000 && peak < 0) peak = frames + i; frames += p.size / 2 }
        m.track(x, 1f, BooleanArray(x.size / CardTake.BLOCK + 1), rate)
        assertEquals(x.size, frames); assertEquals(rate * 2 + 13, peak); assertEquals(0, out.size())
    }

    @Test fun proseIsNotVerse() {
        val good = "Саша, водишь ты трамвай,\nРельсы ровные встречай,\nПусть звенит он всем подряд:\n«С Новым годом!» — говорят.\n\nРыбка ловится на льду,\nЯ в гости к тебе приду,\nПринесу с собой уху,\nСъешь её на берегу."
        assertEquals(0.5, CardStyle.VERSE.rhymes(good), 0.51); assertTrue(CardStyle.VERSE.rhymes(good) >= 0.5)
        assertEquals(1.0, CardStyle.DITTY.rhymes("Мы застряли по весне,\nСнегу — по колено,\nСаша вылез по стене,\nВынес нам полено.\n\nЕдет Саша на трамвае,\nВся бригада хороша,\nНи о чём не забывает,\nТолько просит ни гроша."), 0.01)
        assertEquals(0.0, CardStyle.VERSE.rhymes("Саша, с Новым годом! Трамвай твой ходит.\nА рыбалка? Клёв был."), 0.0)
    }

    @Test fun encoderDelayIsMeasured() {
        val r = java.util.Random(3); val x = FloatArray(44100 * 3) { (r.nextGaussian() * 0.05 * Math.sin(it / 9000.0)).toFloat() }
        for (k in listOf(0, 1600, 2048)) assertEquals(k, CardTake.lag(x, FloatArray(x.size) { i -> if (i < k) 0f else x[i - k] * 0.8f + (r.nextGaussian() * 0.002).toFloat() }))
        assertNull(CardTake.lag(FloatArray(x.size), x))
    }

    @Test fun formsAreHeardAndVersesFlow() {
        assertEquals(CardStyle.VERSE, quickCard("Поздравь Сашу в стихах", null).style); assertEquals(CardStyle.DITTY, quickCard("Спой Оле частушки на юбилей", null).style)
        assertEquals(CardStyle.RADIO, quickCard("Сделай радиопередачу для папы", null).style); assertEquals(CardStyle.PLAIN, quickCard("Поздравь Сашу", null).style)
        assertEquals("[бодро] Раз, два, три, четыре.\n[смех] Пять, шесть, семь, восемь.", CardStyle.flow("[бодро] Раз,\nдва,\nтри,\nчетыре.\n\n[смех] Пять,\nшесть,\nсемь,\nвосемь."))
        val r = quickCard("Поздравь Сашу в стихах", null); assertEquals(r, CardRequest.of(r.json()))
        val own = r.copy(facts = "", recording = "take.mp4"); assertEquals(own, CardRequest.of(own.json()))
        assertEquals("", CardRequest.of(own.copy(facts = "x", recording = "../take.mp4").json()).recording)
    }

    @Test fun birthdayNamesComeFromTheCalendar() {
        assertEquals("Саша Петров", CardBirthdayName.of("День рождения: Саша Петров", "")); assertEquals("Саша", CardBirthdayName.of("Саша – день рождения", ""))
        assertEquals("Sasha", CardBirthdayName.of("Sasha's birthday", "")); assertEquals("мамы", CardBirthdayName.of("ДР мамы 60", "")); assertEquals("Оля", CardBirthdayName.of("Оля", "Birthdays"))
        assertNull(CardBirthdayName.of("Happy birthday!", "")); assertNull(CardBirthdayName.of("Встреча с Андреем", "Работа")); assertNull(CardBirthdayName.of("Драка", ""))
    }

    @Test fun theOccasionAndThePersonMakeTheRequest() {
        assertEquals("Повод: Рождество. Кому и что важно: бабушке Нине", cardBrief("Рождество", " бабушке Нине "))
        assertEquals("Повод: Юбилей.", cardBrief("Юбилей", "")); assertEquals("", cardBrief("", " "))
        val r = CardRequest(CardKind.GREETING, "Видео", "", "", false, true, true, "", recording = "take.mp4", retouch = true)
        assertTrue(CardRequest.of(r.json()).retouch); assertFalse(CardRequest.of(r.copy(retouch = false).json()).retouch)
    }

    @Test fun facesAreFoundOnceAndFollowedSmoothly() {
        val boxes = FloatArray(896 * 16); val scores = FloatArray(896) { -20f }
        // Две соседние клетки видят одно лицо: клетка 8×8, столбец 3, строка 4.
        for (i in listOf(512 + (4 * 8 + 3) * 6, 512 + (4 * 8 + 3) * 6 + 1)) { scores[i] = 4f; val p = floatArrayOf(-12f, -8f, 12f, -8f, 0f, 4f, 0f, 14f); p.copyInto(boxes, i * 16 + 4) }
        val f = CardFace.decode(boxes, scores).single()
        assertEquals(0.4375f - 12f / 128, f.points[0], 1e-5f); assertEquals(0.5625f + 14f / 128, f.points[5], 1e-5f)
        val t = CardFace.Track(); f.tone = floatArrayOf(.7f, .5f, .4f); assertEquals(1f, t.next(listOf(f)).single().power, 0f)
        repeat(8) { assertEquals(1f, t.next(emptyList()).single().power, 0f) }
        repeat(8) { t.next(emptyList()) }; assertTrue(t.faces.isEmpty())
        assertTrue(CardFace.decode(boxes, FloatArray(896) { -20f }).isEmpty())
    }

    @Test fun theChosenRoomSurvivesSaving() {
        val r = CardRequest(CardKind.GREETING, "Видео", "", "", false, true, true, "", "маме", recording = "take", retouch = true, backdrop = "snowman")
        val back = CardRequest.of(org.json.JSONObject(r.copy(recording = "take.mp4").json().toString()))
        assertEquals("snowman", back.backdrop); assertTrue(back.retouch)
        assertEquals("", CardRequest.of(org.json.JSONObject().put("text", "привет").put("backdrop", "../x")).backdrop)
    }

    @Test fun theEarHearsRhythmAndRhyme() {
        val a = "\u0301"
        val good = CardVerse.check("Бу${a}ря мгло${a}ю не${a}бо кро${a}ет,\nВи${a}хри сне${a}жные крутя${a};\nТо, как зверь, она${a} заво${a}ет,\nТо запла${a}чет, как дитя${a}".split("\n"), false)
        assertEquals(good.faults.toString(), 1.0, good.score, 0.06)
        val iamb = CardVerse.check("Мой дя${a}дя са${a}мых че${a}стных пра${a}вил,\nКогда${a} не в шу${a}тку занемо${a}г,\nОн уважа${a}ть себя${a} заста${a}вил\nИ лу${a}чше вы${a}думать не мог".split("\n"), false)
        assertEquals(iamb.faults.toString(), 1.0, iamb.rhythm, 0.0); assertTrue(iamb.rhyme >= 0.75)
        val bad = CardVerse.check("Са${a}ша е${a}дет на рыба${a}лку,\nУ него${a} с собо${a}й большо${a}е ведро${a},\nА трамва${a}й идёт по ре${a}льсам,\nНа душе${a} светло${a} и хорошо${a}".split("\n"), true)
        assertTrue(bad.faults.size >= 2); assertTrue(bad.score < 0.6)
        assertEquals(1.0, CardVerse.sound("ведро${a}", "добро${a}"), 0.0); assertEquals(0.0, CardVerse.sound("весна${a}", "рука${a}"), 0.0)
        assertEquals(1.0, CardVerse.sound("смеётся", "бьётся"), 0.0); assertTrue(CardVerse.sound("ря${a}дом", "на${a}до") >= 0.75); assertEquals(0.0, CardVerse.sound("дом", "дом"), 0.0)
    }

    @Test fun theOccasionIsHeardInTheRequest() {
        fun of(t: String) = CardOccasion.of(t)?.title
        assertEquals("Новый год", of("Создай новогоднюю открытку для друга Саши, с 1 января")); assertEquals("Старый Новый год", of("со старым Новым годом"))
        assertEquals("Рождение ребёнка", of("у Оли родилась дочка")); assertEquals("День рождения", of("поздравь сына с днём рождения, он родился в мае")); assertEquals("Рождение ребёнка", of("с рождением сына"))
        assertEquals("Рождество", of("Повод: Рождество. Бабушке Нине")); assertEquals("23 Февраля", of("папе на 23 февраля")); assertNull(of("тост за друзей")); assertEquals("Юбилей", of("день рождения мамы, юбилей"))
        for (o in CardOccasion.entries) if (o != CardOccasion.JUST) assertEquals(o.title, of("Повод: ${o.title}."))
        // Первого января полночь уже позади.
        assertTrue("уже наступил" in CardWriting.order("с Новым годом", "1 января 2027, пятница")); assertTrue("скоро полночь" in CardWriting.order("с Новым годом", "31 декабря 2026, четверг"))
    }

    @Test fun theVerseComesWithItsOpeningAndFarewell() {
        val p = CardWriting.poem("""{"about":"","story":"","plan":[],"title":"Саше","opening":"[смех] Саша,\nс праздником!","text":"Раз\nдва\nтри\nчетыре","closing":"Обнимаю!"}""")
        assertEquals("Саша, с праздником!", p.opening); assertEquals("Обнимаю!", p.closing); assertEquals(4, p.text.lines().size)
    }

    @Test fun everyOccasionHasAReadyGreeting() {
        val file = listOf("app/src/main/assets/card_texts.json", "src/main/assets/card_texts.json").map { java.io.File(it) }.first { it.exists() }
        val all = CardReady.load(file.readText())
        for (o in CardOccasion.entries) { val first = CardReady.pick(all, o.title, CardStyle.PLAIN, "")!!; assertTrue(o.title, first.split("\n\n").size >= 4); assertNotNull(CardReady.pick(all, o.title, CardStyle.RADIO, first)) }
        assertNull(CardReady.pick(all, "", CardStyle.PLAIN, ""))
        val two = all.getValue("День рождения/plain"); assertEquals(two[1], CardReady.pick(all, "День рождения", CardStyle.PLAIN, two[0])); assertEquals(two[0], CardReady.pick(all, "День рождения", CardStyle.PLAIN, two[1]))
        for ((k, v) in all) for (t in v) { assertTrue(k, CardOccasion.entries.any { k.startsWith(it.title + "/") }); assertFalse(k, '[' in t)
            val style = CardStyle.of(k.substringAfter('/')); if (style.rhymed) for (s in CardVerse.stanzas(t)) { assertEquals(k, 4, s.size); CardVerse.check(s, style == CardStyle.DITTY).let { assertTrue("$k $s ${it.faults}", it.rhyme >= 0.5) } } }
    }
}
