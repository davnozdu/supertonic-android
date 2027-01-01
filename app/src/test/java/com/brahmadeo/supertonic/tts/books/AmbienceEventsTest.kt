package com.brahmadeo.supertonic.tts.books

import com.brahmadeo.supertonic.tts.ambience.AmbienceBook
import com.brahmadeo.supertonic.tts.books.prepare.EpubBook
import com.brahmadeo.supertonic.tts.books.prepare.SceneMarking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Звуки событий»: one clip per kind of action. The same door in different chapters is one sound, several actions of
 * one paragraph all sound, and a re-worded quote is not lost. */
class AmbienceEventsTest {
    private fun p(text: String) = EpubBook.Paragraph(0, text)

    private val paragraphs = listOf(
        p("Князь вошёл в гостиную и притворил за собой дверь."),
        p("Он разложил на столе бумаги и начал читать письмо."),
        p("Через минуту дверь хлопнула снова, и все вздрогнули."),
        p("— Что вы говорите о бумагах? — спросил Рогожин.")
    )

    /** Four moments, two kinds: the door and the papers, each described differently the second time. */
    private val answer = """{"scenes":[{"from":1,"place":"гостиная","sound":"quiet drawing room, ticking clock, faint wind","accents":["a clock striking","a chair scraping"],"acoustics":"large_room","mood":"тревожное ожидание","music":"slow strings, 60 bpm"}],
        "events":[
        {"at":1,"quote":"притворил за собой дверь","kind":"door_close","sound":"a door closing with a soft thud"},
        {"at":2,"quote":"разложил на столе бумаги","kind":"paper","sound":"dry paper rustling and sheets being shuffled"},
        {"at":3,"quote":"дверь хлопнула снова","kind":"door_close","sound":"a heavy door slamming shut in anger"},
        {"at":4,"quote":"о бумагах спросил","kind":"paper","sound":"paper rustling in someone's hands"}]}"""

    @Test fun oneClipPerKindOfAction() {
        val result = SceneMarking.mark(paragraphs, { answer }, density = 3)
        assertEquals(4, result.marked)
        assertEquals(0, result.failed)
        assertEquals(4, result.events)
        assertEquals(2, result.kinds)
        assertEquals(0, result.dropped)
        // Two clips for four moments; each keeps the description of its first occurrence.
        assertEquals(listOf("a door closing with a soft thud", "dry paper rustling and sheets being shuffled"),
            result.index.events.events.map { it.sound })
    }

    @Test fun everyMomentIsFoundInItsOwnParagraph() {
        val index = SceneMarking.mark(paragraphs, { answer }, density = 3).index.events
        val before = ArrayList<String>()
        val found = ArrayList<Pair<String, Int>>()
        for (par in paragraphs) {
            for (hit in index.hitAll(par.text, before)) found += hit.event.id to hit.word
            before += ReplyIndex.words(par.text)
            while (before.size > ReplyIndex.WINDOW - 1) before.removeAt(0)
        }
        assertEquals(4, found.size)
        // The door of the first paragraph and the door of the third are the same clip.
        assertEquals(2, found.count { it.first == "e1" })
        assertEquals(2, found.count { it.first == "e2" })
    }

    @Test fun severalActionsOfOneParagraphAllSound() {
        val events = listOf(EventIndex.Event("e1", "a single gunshot"), EventIndex.Event("e2", "glass shattering"))
        val builder = EventIndex.Companion.Builder(events)
        val text = "В коридоре раздался выстрел, и стекло со звоном разбилось."
        builder.add(text, listOf("раздался выстрел" to 0, "стекло со звоном разбилось" to 1))
        val index = builder.build()
        val hits = index.hitAll(text, emptyList())
        assertEquals(listOf("e1", "e2"), hits.map { it.event.id })
        assertTrue("событие второго действия звучит позже первого", hits[0].word < hits[1].word)
        assertEquals(listOf("e1"), index.hitAll(text, emptyList(), 1).map { it.event.id })
        assertEquals("e1", index.hit(text, emptyList())!!.event.id)
    }

    @Test fun denseParagraphKeepsMoreThanEightDistinctEvents() {
        val events = (1..12).map { EventIndex.Event("e$it", "sound $it") }
        val quotes = (1..12).map { "событие$it прозвучало совсем отчётливо" }
        val text = quotes.joinToString(". ") + "."
        val builder = EventIndex.Companion.Builder(events)
        builder.add(text, quotes.mapIndexed { i, q -> q to i })
        assertEquals(12, builder.build().hitAll(text, emptyList()).size)
    }

    @Test fun separateNearbyOccurrencesOfOneKindRemainSeparate() {
        val text = "Сначала он резко кашлянул. Затем он снова кашлянул."
        val b = EventIndex.Companion.Builder(listOf(EventIndex.Event("e1", "cough")))
        b.add(text, listOf("он резко кашлянул" to 0, "он снова кашлянул" to 0))
        assertEquals(2, b.build().hitAll(text, emptyList()).size)
    }
    @Test fun unanchoredQuoteNeverMovesToParagraphStart() {
        val text = "Он спокойно стоял и слушал тишину."
        val b = EventIndex.Companion.Builder(listOf(EventIndex.Event("e1", "door slam")))
        b.add(text, listOf("он захлопнул дверь" to 0))
        assertTrue(b.build().hitAll(text, emptyList()).isEmpty())
    }

    @Test fun repeatedWindowCannotPlayAtAnUnmarkedOccurrence() {
        val text = "И тут дверь хлопнула"
        val b = EventIndex.Companion.Builder(listOf(EventIndex.Event("e1", "door slam")))
        b.add(text, listOf("дверь хлопнула" to 0))
        b.add(text, emptyList())
        assertTrue(b.build().hitAll("$text. $text.", emptyList()).isEmpty())
    }

    @Test fun shortOpeningKeepsItsPositionAfterSerialization() {
        val text = "Дверь хлопнула."
        val b = EventIndex.Companion.Builder(listOf(EventIndex.Event("e1", "door slam")))
        b.add(text, listOf(text to 0))
        val hit = EventIndex.parse(b.build().toJson()).hit(text, emptyList())!!
        assertEquals(0, hit.word)
    }

    @Test fun rewrittenQuoteIsRefusedInsteadOfGuessed() {
        val words = ReplyIndex.words("Он с треском захлопнул дверь.")
        assertEquals(1, EventIndex.anchorStart(words, ReplyIndex.words("с треском захлопнул дверь")))
        // A rewritten quote is refused instead of guessed at a neighbouring action.
        assertNull(EventIndex.anchorStart(words, ReplyIndex.words("с громким треском захлопнул дверь")))
        assertNull(EventIndex.anchorStart(words, ReplyIndex.words("зелёный слоник прыгал")))
    }

    @Test fun anActionWithoutItsQuoteIsRefusedAndCounted() {
        val bad = """{"scenes":[{"from":1,"place":"гостиная","sound":"quiet drawing room, ticking clock"}],
            "events":[{"at":1,"quote":"зелёный слоник прыгал","kind":"door_close","sound":"a door closing with a soft thud"}]}"""
        val result = SceneMarking.mark(paragraphs, { bad })
        assertEquals(0, result.events)
        assertEquals(1, result.dropped)
        assertEquals(0, result.index.events.events.size)
    }

    @Test fun aKnownKindNeedsNoDescriptionOfItsOwn() {
        val ans = """{"scenes":[{"from":1,"place":"гостиная","sound":"quiet drawing room, ticking clock"}],
            "events":[{"at":1,"quote":"притворил за собой дверь","kind":"door_close","sound":""}]}"""
        val result = SceneMarking.mark(paragraphs, { ans })
        assertEquals(1, result.events)
        assertEquals(1, result.kinds)
        assertEquals("a door closing with a soft thud", result.index.events.events.single().sound)
    }

    @Test fun everyKindHasAnEnglishDescription() {
        for (kind in EventKinds.ALL) {
            assertTrue("${kind.key}: ${kind.sound}", kind.sound.all { it in ' '..'~' })
            assertTrue("${kind.key}: ${kind.sound}", kind.sound.count { it in 'a'..'z' || it in 'A'..'Z' } >= 8)
        }
        assertEquals(EventKinds.ALL.size, EventKinds.ALL.map { it.key }.toSet().size)
    }

    @Test fun russianDescriptionsNeverReachTheGenerator() {
        val ans = """{"scenes":[{"from":1,"place":"гостиная","sound":"тихая гостиная с часами"}],
            "events":[{"at":1,"quote":"притворил за собой дверь","kind":"door_close","sound":"тихо закрылась дверь"}]}"""
        val result = SceneMarking.mark(paragraphs, { ans })
        assertEquals(0, result.index.locations.size) // no English description — the place plays the music
        assertEquals(1, result.events)
        assertEquals("a door closing with a soft thud", result.index.events.events.single().sound)
    }

    @Test fun unnamedActionsOfOneMeaningBecomeOneKindOfTheirOwn() {
        val ans = """{"scenes":[{"from":1,"place":"гостиная","sound":"quiet drawing room, ticking clock"}],
            "events":[{"at":1,"quote":"притворил за собой дверь","kind":"other","sound":"a chisel clattering on a wooden floor"},
                      {"at":3,"quote":"дверь хлопнула снова","kind":"other","sound":"a chisel clatters on the floorboards"}]}"""
        val group = """{"groups":[{"kind":"chisel_clatter","hint":"падает стамеска",
            "sound":"a small metal chisel clattering on wooden floorboards","items":[1,2]}]}"""
        val asked = ArrayList<String>()
        // Группировка с порогом два (правило по умолчанию: вида нет в базе — создаётся с двух упоминаний).
        val result = SceneMarking.mark(paragraphs, { ans }, group = { prompt -> asked += prompt; group }, newKindMentions = 2)
        assertEquals(2, result.events)
        assertEquals(1, result.kinds)
        assertEquals(setOf("chisel_clatter"), result.kindPrompts.keys)
        assertEquals(1, asked.size) // one request per book, not per paragraph
        assertEquals(setOf("k_chisel_clatter"), result.index.events.events.map { EventIndex.fileKey(it) }.toSet())
    }

    @Test fun theModelItselfSaysTheSoundIsAlreadyKnown() {
        // Осторожный подход: по словам «задвижка щёлкнула» к виду latch не подводим — решает модель через same_as.
        val ans = """{"scenes":[{"from":1,"place":"гостиная","sound":"quiet drawing room, ticking clock"}],
            "events":[{"at":1,"quote":"притворил за собой дверь","kind":"other","sound":"a latch clicking shut"},
                      {"at":3,"quote":"дверь хлопнула снова","kind":"other","sound":"a latch clicking shut"}]}"""
        val group = """{"groups":[{"kind":"latch_click","same_as":"latch","hint":"щёлкнула задвижка",
            "sound":"a small brass latch clicking shut once","items":[1,2]}]}"""
        val result = SceneMarking.mark(paragraphs, { ans }, group = { group })
        assertEquals(2, result.events)
        assertEquals(setOf("latch"), result.kindPrompts.keys)
        assertEquals(setOf("k_latch"), result.index.events.events.map { EventIndex.fileKey(it) }.toSet())
        // и синоним запомнился: в следующих книгах это название уже само даёт вид
        assertEquals("latch", EventKinds.resolve("latch_click"))
    }

    @Test fun anUnsureNameIsNotFittedToASimilarOne() {
        // «задвижка» без same_as от модели: не подставляем похожий вид, делаем свой (правило «не уверен — заново»).
        val ans = """{"scenes":[{"from":1,"place":"гостиная","sound":"quiet drawing room, ticking clock"}],
            "events":[{"at":1,"quote":"притворил за собой дверь","kind":"other","sound":"a latch clicking shut"},
                      {"at":3,"quote":"дверь хлопнула снова","kind":"other","sound":"a latch clicking shut"}]}"""
        val group = """{"groups":[{"kind":"deadbolt_click","hint":"щёлкнул засов",
            "sound":"a heavy deadbolt sliding and clicking","items":[1,2]}]}"""
        val result = SceneMarking.mark(paragraphs, { ans }, group = { group }, newKindMentions = 2)
        assertEquals(setOf("deadbolt_click"), result.kindPrompts.keys)
    }

    @Test fun aLoneUnnamedActionIsDroppedInsteadOfPlayingSomethingElse() {
        val ans = """{"scenes":[{"from":1,"place":"гостиная","sound":"quiet drawing room, ticking clock"}],
            "events":[{"at":2,"quote":"разложил на столе бумаги","kind":"other","sound":"an odd knocking under the floor"}]}"""
        val group = """{"groups":[{"kind":"odd_knock","hint":"стук под полом",
            "sound":"a dull knock under the floorboards","items":[1]}]}"""
        val result = SceneMarking.mark(paragraphs, { ans }, group = { group })
        assertEquals(0, result.events)
        assertEquals(0, result.kinds)
        assertTrue(result.dropped >= 1)
    }

    @Test fun everyAccentGetsItsOwnVariant() {
        val location = SceneIndex.Location("l1", "купе", "train interior, wheel clacking", 12,
            listOf("a whistle blows twice", "brakes squeal and steam hisses", "a conductor's steps", "a door sliding"))
        assertEquals("train interior, wheel clacking", AmbienceBook.prompt(location, 0))
        assertEquals("train interior, wheel clacking, a whistle blows twice", AmbienceBook.prompt(location, 1))
        assertEquals("train interior, wheel clacking, a door sliding", AmbienceBook.prompt(location, 4))
        assertEquals("train interior, wheel clacking, a whistle blows twice", AmbienceBook.prompt(location, 5))
        assertEquals("train interior, wheel clacking", AmbienceBook.prompt(location.copy(accents = emptyList()), 3))
    }

    /** Правило базы: вида нет — он создаётся с двух упоминаний; одно упоминание неизвестного действия пропускается. */
    @Test fun oneMentionOfAnUnnamedActionIsNotEnoughButTwoAre() {
        val one = """{"scenes":[{"from":1,"place":"гостиная","sound":"quiet drawing room, ticking clock"}],
            "events":[{"at":1,"quote":"притворил за собой дверь","kind":"other","sound":"a chisel clattering on a wooden floor"}]}"""
        val two = """{"scenes":[{"from":1,"place":"гостиная","sound":"quiet drawing room, ticking clock"}],
            "events":[{"at":1,"quote":"притворил за собой дверь","kind":"other","sound":"a chisel clattering on a wooden floor"},
                      {"at":3,"quote":"дверь хлопнула снова","kind":"other","sound":"a chisel clatters on the floorboards"}]}"""
        val groupOne = """{"groups":[{"kind":"chisel_clatter","sound":"a small metal chisel clattering on wooden floorboards","items":[1]}]}"""
        val groupTwo = """{"groups":[{"kind":"chisel_clatter","sound":"a small metal chisel clattering on wooden floorboards","items":[1,2]}]}"""
        assertEquals(0, SceneMarking.mark(paragraphs, { one }, group = { groupOne }).kinds)
        assertEquals(1, SceneMarking.mark(paragraphs, { two }, group = { groupTwo }).kinds)
    }

    /** Новый вид, который по сути речь, не создаётся: это неразборчивый голос поверх голоса чтеца. */
    @Test fun aSpeechLikeNewKindIsNotMade() {
        val two = """{"scenes":[{"from":1,"place":"гостиная","sound":"quiet drawing room, ticking clock"}],
            "events":[{"at":1,"quote":"притворил за собой дверь","kind":"other","sound":"a boy pleading softly"},
                      {"at":3,"quote":"дверь хлопнула снова","kind":"other","sound":"a boy's voice pleading"}]}"""
        val group = """{"groups":[{"kind":"boy_voice_pleading","sound":"a young boy's voice pleading","items":[1,2]}]}"""
        assertEquals(0, SceneMarking.mark(paragraphs, { two }, group = { group }).kinds)
    }

    @Test fun groupSchemaAllowsSameAsAndFillPassValidatesQuotes() {
        val props = SceneMarking.groupSchema().getJSONObject("properties").getJSONObject("groups")
            .getJSONObject("items").getJSONObject("properties")
        assertTrue(props.has("same_as"))
        val longPara = EpubBook.Paragraph(0, "Он медленно подошёл к окну, отодвинул тяжёлую штору и распахнул раму, впуская холодный ночной воздух в комнату.")
        var fillPromptSeen = ""
        val sceneOnly = """{"scenes":[{"from":1,"place":"комната","sound":"warm cozy room, faint wind outside"}],"events":[]}"""
        val fillAnswer = """{"events":[{"at":1,"quote":"выдуманная цитата которой нет","kind":"door_open","sound":"a wooden door opens slowly"},
            {"at":1,"quote":"распахнул раму","kind":"window_open","sound":"a wooden window frame pushed open"}]}"""
        val res = SceneMarking.mark(listOf(longPara), { sceneOnly }, fill = { p -> fillPromptSeen = p; fillAnswer })
        assertTrue(fillPromptSeen.contains("""{"at":1,"""))
        assertEquals(1, res.events)
        assertEquals(1, res.dropped)
    }

    @org.junit.Test fun balconyDoorAccentDoesNotTurnIndoorBackgroundIntoStreet() {
        val location = SceneIndex.Location("l3", "пентхаус",
            "high penthouse by a glass wall, soft carpet, distant city below", 10,
            listOf("fabric of a coat rustles", "a faint gust rattles the balcony door frame"))
        val scenes = listOf(
            com.brahmadeo.supertonic.tts.ambience.OpenBankMatch.Scene("inside", emptySet(),
                setOf("apartment", "city"), "Apartment closed window", 242.0),
            com.brahmadeo.supertonic.tts.ambience.OpenBankMatch.Scene("outside", emptySet(),
                setOf("city", "traffic"), "London Street", 117.0))
        val jobs = AmbienceBook.locationJobs(location, 3, "scene-bank-v3:real=true")
        assertTrue(jobs[2].prompt.contains("balcony door"))
        for (job in jobs) {
            assertEquals(listOf("inside"), com.brahmadeo.supertonic.tts.ambience.OpenBankMatch.scenes(job.bankPrompt, scenes))
        }
    }
}
