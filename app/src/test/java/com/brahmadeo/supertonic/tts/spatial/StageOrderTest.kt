package com.brahmadeo.supertonic.tts.spatial

import com.brahmadeo.supertonic.tts.books.BookPackage
import com.brahmadeo.supertonic.tts.llm.VoiceEffects
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StageOrderTest {
    @Test fun firstNarrationOfANewSceneCanSetTheSpeakersPosture() {
        val t = VoiceEffects.Turns.begin(true, "first-scene", "new-room")
        t.motion("Анна встала.", null, listOf(ch("anna", 1).copy(name = "Анна")))
        t.seat("anna", -1f, 1f)
        assertEquals(20f, t.lastStage.elevation, 0f)
        t.end()
    }
    @Test fun descriptionsDoNotShuffleTheConversationOfAKnownScene() {
        quiet(); piece("vera" to -1f); val before = piece("anna" to 1f).single()
        repeat(20) { piece() }
        assertEquals(before, piece("anna" to -1f).single(), 0f)
    }

    @Test fun withoutSceneMarksALongDescriptionStartsANewConversation() {
        VoiceEffects.Turns.reset("unknown")
        fun p(vararg k: Pair<String, Float>) = VoiceEffects.Turns.begin(true, "unknown", "unchanged").let { t ->
            k.map { (key, prefer) -> 180f * t.seat(key, prefer, 1f) }.also { t.end() } }
        p("vera" to -1f); assertEquals(65f, p("anna" to -1f).single(), 1e-3f)
        repeat(VoiceEffects.Turns.QUIET + 1) { p() }
        assertEquals(-55.25f, p("anna" to -1f).single(), 1e-3f)
    }

    @Test fun negativeAndRememberedActionsDoNotMoveAnyone() {
        val cast = listOf(ch("anna", 2).copy(name = "Анна"))
        for (text in listOf("Анна не вышла.", "Анна так и не вышла.", "Вчера Анна вышла.", "Он вспомнил, как Анна вышла.",
                "Если Анна выйдет, он уйдёт.", "Анна хотела выйти.", "Анна бы вышла.", "Неужели Анна вышла?", "Бывало, Анна вышла и молчит.")) {
            quiet(); val t = VoiceEffects.Turns.begin(true)
            t.motion(text, "anna", cast); t.end()
            assertTrue(text, VoiceEffects.Turns.snapshot().second.isEmpty())
        }
    }

    @Test fun aNegationElsewhereInTheSentenceDoesNotCancelARealMovement() {
        val cast = listOf(ch("anna", 2).copy(name = "Анна"))
        for (text in listOf("Анна встала и, не говоря ни слова, вышла.", "Не оглядываясь, Анна вышла.", "Анна вышла, словно ничего не случилось.")) {
            quiet(); val t = VoiceEffects.Turns.begin(true)
            t.motion(text, null, cast); t.end()
            assertEquals(text, 3f, VoiceEffects.Turns.snapshot().second["anna"]!!.near, 0f)
        }
    }

    @Test fun goingOverToAPersonComesCloserToAThingWalksOff() {
        val cast = listOf(ch("vera", 2).copy(name = "Вера"))
        assertEquals(0.6f, VoiceEffects.Turns.actions("Анна подошла к Вере.", cast = cast).single().second.near, 0f)
        assertEquals(0.6f, VoiceEffects.Turns.actions("Он подошёл к ней.").single().second.near, 0f)
        assertEquals(0.6f, VoiceEffects.Turns.actions("Он подошёл ближе.").single().second.near, 0f)
        assertEquals(1.5f, VoiceEffects.Turns.actions("Анна подошла к окну.").single().second.near, 0f)
        assertEquals(1.5f, VoiceEffects.Turns.actions("Он направился к двери.").single().second.near, 0f)
        assertEquals(1.5f, VoiceEffects.Turns.actions("Он обошёл стол.").single().second.near, 0f)
        assertTrue(VoiceEffects.Turns.actions("Он зашёл за спину.").single().second.around)
        assertTrue(VoiceEffects.Turns.actions("Он отвернулся.").isEmpty())
    }

    @Test fun anArrivalTakesAPlaceInTheCircle() {
        quiet()
        piece("vera" to -1f)
        val cast = listOf(ch("anna", 1).copy(name = "Анна"))
        val t = VoiceEffects.Turns.begin(true)
        t.motion("В комнату вошла Анна.", null, cast); t.end()
        val seats = VoiceEffects.Turns.snapshot().first
        assertEquals(65f, seats["anna"]!!, 1e-3f)
        // Her line comes from where her steps stopped; Vera has made room (full seat now).
        assertEquals(65f, piece("anna" to -1f).single(), 1e-3f)
        assertEquals(-65f, piece("vera" to -1f).single(), 1e-3f)
        // Somebody nobody knows coming in is not guessed as the last speaker.
        val t2 = VoiceEffects.Turns.begin(true)
        t2.motion("Вошла горничная.", "vera", cast); t2.end()
        assertEquals(setOf("vera", "anna"), VoiceEffects.Turns.snapshot().first.keys)
    }

    @Test fun subjectsAreLocalAndCanFollowTheirVerb() {
        val cast = listOf(ch("vera", 2).copy(name = "Вера"), ch("anna", 2).copy(name = "Анна"))
        for (text in listOf("Вера посмотрела на Анну. Анна вышла.", "Вышла Анна.")) {
            quiet(); val t = VoiceEffects.Turns.begin(true)
            t.motion(text, null, cast); t.end()
            assertEquals(text, setOf("anna"), VoiceEffects.Turns.snapshot().second.keys)
        }
    }

    @Test fun repeatedActionsAndMultipleSubjectsAreNotLost() {
        quiet()
        val cast = listOf(ch("anna", 2).copy(name = "Анна"), ch("vera", 1).copy(name = "Вера"))
        val t = VoiceEffects.Turns.begin(true)
        t.motion("Анна подошла к нему, отошла, затем подошла к нему. Вера встала.", null, cast); t.end()
        val moves = VoiceEffects.Turns.snapshot().second
        assertEquals(0.6f, moves["anna"]!!.near, 0f)
        assertEquals(20f, moves["vera"]!!.elevation, 0f)
    }

    @Test fun sessionsAndExplicitSceneChangesAreIsolated() {
        VoiceEffects.Turns.reset("tts"); VoiceEffects.Turns.reset("player")
        VoiceEffects.Turns.begin(true, "tts/book1", "room-a").also { it.seat("anna", -1f, 1f); it.end() }
        assertTrue(VoiceEffects.Turns.snapshot("player/book1").first.isEmpty())
        assertTrue(VoiceEffects.Turns.snapshot("tts/book2").first.isEmpty())
        val old = VoiceEffects.Turns.begin(true, "tts/book1", "room-a")
        VoiceEffects.Turns.reset("tts"); old.end()
        assertTrue(VoiceEffects.Turns.snapshot("tts/book1").first.isEmpty())
        VoiceEffects.Turns.begin(true, "tts/book1", "room-b").also {
            assertEquals(55.25f, it.seat("anna", 1f, 1f) * 180f, 0.001f); it.end()
        }
    }
    private fun ch(id: String, replies: Int, mentions: Int = 0) = BookPackage.Character(id, id, "m", replies, mentions, emptyList(), null)

    @Test fun mostTalkativeCharactersTakeTheFrontPlaces() {
        val order = VoiceEffects.order(listOf(listOf(ch("minor", 2), ch("hero", 90), ch("friend", 40), ch("quiet", 2, 50))))
        assertEquals(0, order["hero"]); assertEquals(1, order["friend"])
        assertEquals(2, order["quiet"]); assertEquals(3, order["minor"])
    }

    @Test fun eachStoryOfACollectionHasItsOwnFrontPair() {
        val order = VoiceEffects.order(listOf(listOf(ch("a", 5), ch("b", 9)), listOf(ch("c", 1), ch("d", 3))))
        assertEquals(0, order["b"]); assertEquals(1, order["a"]); assertEquals(0, order["d"]); assertEquals(1, order["c"])
    }

    @Test fun deliveryDistance() {
        assert(VoiceEffects.distance(VoiceEffects.Delivery.WHISPER) < 1f)
        assert(VoiceEffects.distance(VoiceEffects.Delivery.SHOUT) > 1f)
        assertEquals(1f, VoiceEffects.distance(VoiceEffects.Delivery.NORMAL), 0f)
    }

    @Test fun mainPairKeepsTheFrontAndTheChapterFillsTheRest() {
        val book = listOf(listOf(ch("hero", 90), ch("friend", 40), ch("a", 10), ch("b", 8), ch("c", 5)))

        val chapter = listOf(ch("hero", 9), ch("c", 7), ch("b", 3))
        val stage = VoiceEffects.stage(book, chapter)
        assertEquals(0, stage["hero"]); assertEquals(1, stage["friend"])
        assertEquals(2, stage["c"]); assertEquals(3, stage["b"]); assertEquals(4, stage["a"])
        assertEquals(stage.size, stage.values.distinct().size)
        assertEquals(VoiceEffects.order(book), VoiceEffects.stage(book, emptyList()))
    }

    /** One live piece; each entry: a named key (with its book side) or an unnamed role. Angles in degrees. */
    private fun piece(vararg speakers: Pair<String, Float>, live: Boolean = true): List<Float> {
        val t = VoiceEffects.Turns.begin(live)
        return speakers.map { (k, prefer) ->
            180f * (if (k == "FEMALE" || k == "MALE") t.unnamedAt(k, 1f) else t.seat(k, prefer, 1f))
        }.also { t.end() }
    }
    private fun quiet() { VoiceEffects.Turns.reset("default") }

    @Test fun theConversationSitsAroundTheListener() {
        quiet()
        // Alone: clearly on their side (65° × 0.85 = 55.25°).
        assertEquals(-55.25f, piece("vera" to -1f)[0], 1e-3f)
        // Two people face each other across the listener; the first one makes room.
        assertEquals(65f, piece("anna" to -1f)[0], 1e-3f)
        assertEquals(-65f, piece("vera" to -1f)[0], 1e-3f)
        // Then sides (±105°), then behind (±145°): nobody shares a place.
        assertEquals(105f, piece("prince" to 1f)[0], 1e-3f)
        assertEquals(-105f, piece("nikolai" to 1f)[0], 1e-3f)
        assertEquals(145f, piece("lebedev" to 1f)[0], 1e-3f)
        assertEquals(65f, piece("anna" to -1f)[0], 1e-3f)
    }

    @Test fun pastTheSeatsNewcomersTakeTheWidestGap() {
        val taken = listOf(65f, -65f, 105f, -105f, 145f, -145f, 35f, -35f, 165f, -165f)
        val next = VoiceEffects.Turns.free(taken, 1f)
        assertTrue(taken.none { Math.abs(it - next) < 15f })
    }

    @Test fun unnamedRolesKeepFixedSidesWithoutFlipping() {
        quiet()
        val male = piece("MALE" to 0f)[0]
        val female = piece("FEMALE" to 0f)[0]
        assertTrue(Math.signum(male) < 0f && Math.signum(female) > 0f)
        assertEquals(65f, piece("FEMALE" to 0f)[0], 1e-3f)
        assertEquals(-65f, piece("MALE" to 0f)[0], 1e-3f)
    }

    @Test fun explicitResetStartsAnotherSceneAndReadAheadNeverMovesIt() {
        quiet()
        piece("vera" to -1f); piece("anna" to -1f)
        quiet()
        assertEquals(55.25f, piece("anna" to 1f)[0], 1e-3f)
        piece("vera" to -1f, live = false)
        assertEquals(55.25f, piece("anna" to 1f)[0], 1e-3f)
    }

    @Test fun aRemarkMovesItsSpeakerFromTheirNextLine() {
        quiet()
        piece("vera" to -1f); piece("anna" to -1f)
        val t = VoiceEffects.Turns.begin(true)
        assertEquals(65f, 180f * t.seat("anna", -1f, 1f), 1e-3f)
        t.motion(" — сказала она и встала, отошла к окну.", t.speaker, emptyList())
        t.end()
        val t2 = VoiceEffects.Turns.begin(true)
        // Walked off: farther round her side, standing.
        assertEquals(100f, 180f * t2.seat("anna", -1f, 1f), 1e-3f)
        assertEquals(20f, t2.lastStage.elevation, 0f)
        assertTrue(t2.lastStage.near > 1f)
        t2.motion("Анна вернулась.", null, listOf(ch("anna", 1).copy(forms = listOf("Анна"))))
        t2.end()
        assertEquals(65f, 180f * VoiceEffects.Turns.begin(true).seat("anna", -1f, 1f), 1e-3f)
    }

    @Test fun walkingRoundPassesBehindAndLeavingGoesFar() {
        assertEquals(225f, VoiceEffects.Turns.target(45f, VoiceEffects.Move(around = true)), 0f)
        // Went out: far behind on their side (the door), not just quieter.
        assertEquals(-160f, VoiceEffects.Turns.target(-45f, VoiceEffects.Move(near = 3f)), 0f)
        // Came closer: towards the listener's front.
        assertEquals(33.75f, VoiceEffects.Turns.target(45f, VoiceEffects.Move(near = 0.6f)), 1e-3f)
    }

    @Test fun arrivalVerbsAreRecognisedAndDoNotMoveASeatedSpeaker() {
        val arrive = VoiceEffects.Turns.MOVES.first { it.second === VoiceEffects.Move.ARRIVE }.first
        for (t in listOf("В комнату вошла Анна.", "Пришёл князь.", "Появился доктор.", "Вбежала девочка.")) assertTrue(t, arrive.containsMatchIn(t))
        quiet()
        piece("vera" to -1f); piece("anna" to -1f)
        val t = VoiceEffects.Turns.begin(true)
        t.motion("Анна вошла.", null, listOf(ch("anna", 1).copy(forms = listOf("Анна")))); t.end()
        assertEquals(65f, 180f * VoiceEffects.Turns.begin(true).seat("anna", -1f, 1f), 1e-3f)
    }

    @Test fun presenceVariants() {
        fun moveOf(t: String) = VoiceEffects.Turns.MOVES.filter { it.first.containsMatchIn(t) }.map { it.second }
        assertTrue(moveOf("— Тише, — шепнула она ему на ухо.").any { it.ear })
        assertTrue(moveOf("— Ужин готов! — крикнула мать из кухни.").any { it.near > 2.5f })
        assertTrue(moveOf("— Я здесь, — донеслось из-за двери.").any { it.near > 2.5f })
        assertTrue(moveOf("Он лёг на диван.").any { it.elevation < -15f })
        assertEquals(90f, VoiceEffects.Turns.target(45f, VoiceEffects.Move(near = 0.35f, ear = true)), 0f)
        assertEquals(-90f, VoiceEffects.Turns.target(-20f, VoiceEffects.Move(near = 0.35f, ear = true)), 0f)

        assertTrue(moveOf("Она долго смотрела на море и молчала.").isEmpty())
    }

    @Test fun aLineRemarkShapesOnlyItsOwnLine() {
        quiet()
        piece("vera" to -1f); piece("anna" to -1f)
        val ear = VoiceEffects.Turns.lineMove(" — шепнула она ему на ухо.")!!
        val t = VoiceEffects.Turns.begin(true)
        assertEquals(90f, 180f * t.seat("anna", -1f, 1f, ear), 1e-3f)
        t.motion(" — шепнула она ему на ухо.", t.speaker, emptyList()); t.end()
        assertEquals(65f, 180f * VoiceEffects.Turns.begin(true).seat("anna", -1f, 1f), 1e-3f)
        assertTrue(VoiceEffects.Turns.lineMove("Она долго молчала.") == null)
    }
}
