package com.brahmadeo.supertonic.tts.ambience

import org.junit.Assert.*
import org.junit.Test

class SoundSelectionAuditTest {
    private fun scene(title: String, tags: String) = OpenBankMatch.Scene(title,
        OpenBankMatch.concepts("$title $tags"), BankText.tokens(tags), title, 60.0)
    @Test fun aGirlsSobIsNotABabyOrAdult() {
        val prompt = "a girl's voice breaking into a sob"
        assertFalse(FreesoundMatch.event("cry", "Baby crying", listOf("baby"), prompt))
        assertFalse(EventRequirements.compatible("cry", prompt, "Adult woman crying", listOf("female")))
        assertTrue(EventRequirements.compatible("cry", prompt, "Girl crying", listOf("child")))
    }
    @Test fun genderMustBeEstablishedByTheRecording() {
        assertFalse(FreesoundMatch.event("sigh_woman", "Male sigh", emptyList(), "a woman sighing"))
        assertFalse(FreesoundMatch.event("sigh_woman", "Sigh", emptyList(), "a woman sighing"))
        assertTrue(FreesoundMatch.event("sigh_woman", "Short Female Sigh", emptyList(), "a woman sighing"))
        assertTrue(FreesoundMatch.event("sigh_man", "Sigh_2_Male", emptyList(), "a man sighing"))
    }
    @Test fun elderlyVoicesDoNotCollapseIntoAdultVoices() {
        assertFalse(EventRequirements.compatible("sigh_elderly_man", "an elderly man sighing", "Male sigh"))
        assertTrue(FreesoundMatch.event("sigh_elderly_man", "Elderly male sigh", emptyList(), "an elderly man sighing"))
        assertFalse(EventRequirements.compatible("sigh_man", "an adult man sighing", "Grandfather sigh"))
    }
    @Test fun aVocalReactionMustNotContainAnEnglishPhrase() {
        assertFalse(FreesoundMatch.event("whisper", "\"They're here!\" - Scared, whispered", emptyList(), "a whisper, no words"))
        assertFalse(FreesoundMatch.event("whisper_male", "Male voice whispering Sorry - English", emptyList(), "a boy's hoarse shaky whisper"))
    }
    @Test fun nonverbalHumanSoundsHaveUsefulSynonyms() {
        assertTrue(FreesoundMatch.event("laughter_woman", "Female laughter", emptyList(), "a woman laughing"))
        assertTrue(FreesoundMatch.event("giggle_woman", "Female giggling", emptyList(), "a woman giggling"))
        assertTrue(FreesoundMatch.event("cry_man", "Male crying", emptyList(), "a man crying"))
        assertFalse(FreesoundMatch.event("scream", "Fox scream", emptyList(), "a human scream"))
    }
    @Test fun searchQueriesContainTheVoiceAndDoNotRequireEverySynonymAtOnce() {
        assertEquals("female giggle", FreesoundMatch.queries("giggle_woman", "a woman giggling").first())
        assertEquals("male sigh", FreesoundMatch.queries("sigh", "a man sighing").first())
        assertEquals("elderly male sigh", FreesoundMatch.queries("sigh_elderly_man", "an elderly man sighing").first())
        assertEquals("child crying", FreesoundMatch.queries("cry_child", "a child crying").first())
    }
    @Test fun aHousePorchAndVillaTerraceAreOutdoors() {
        val tone = listOf(scene("Room Tone Stairs", "room tone stairs interior"))
        assertTrue(OpenBankMatch.scenesOnline("Inside a summer villa terrace at dusk, leaves rustling", tone).isEmpty())
        assertTrue(OpenBankMatch.scenesOnline("quiet house porch in early morning, birds far apart", tone).isEmpty())
    }
    @Test fun anUnknownLivingRoomCannotBorrowStairsOrABedroom() {
        val candidates = listOf(scene("Room Tone Stairs", "room tone stairs interior"),
            scene("Roomtone Bedroom Yew", "bedroom roomtone interior"), scene("Generic room tone", "room tone interior"))
        assertEquals(listOf("Generic room tone"), OpenBankMatch.scenesOnline("warm sitting room, fabric rustling", candidates))
    }
    @Test fun walkingOnStairsIsAnEventNotABackground() {
        assertTrue(OpenBankMatch.scenesOnline("stone stairwell, doors rattling", listOf(
            scene("Walking down the stairs", "stairs footstep walking indoor"))).isEmpty())
    }
    @Test fun quietOrInteriorTagsDoNotTurnADroneIntoARoom() {
        assertTrue(OpenBankMatch.scenesOnline("dormitory hallway, footsteps", listOf(
            scene("ominous bassy rumble drone", "quiet atmosphere interior"))).isEmpty())
    }
    @Test fun bareRoomToneIsNotACrowdedConcertHall() {
        assertTrue(OpenBankMatch.scenesOnline("Inside a crowded summer concert hall, orchestra playing beyond", listOf(
            scene("Roomtone Habitacion 2", "roomtone interior"))).isEmpty())
    }
    @Test fun onlineFallbackRespectsNoVoicesAndNoMusic() {
        assertTrue(OpenBankMatch.scenesOnline("quiet bedroom, no voices, no music", listOf(
            scene("Bedroom room tone with conversation", "roomtone bedroom voices"),
            scene("Bedroom room tone with music", "roomtone bedroom music"))).isEmpty())
    }
    @Test fun childSelectionHasNoAdultFallback() {
        assertEquals(emptyList<String>(), OpenEventMatch.eventsFor("cry", "a girl crying", setOf("cry_woman", "cry_man")))
    }
    @Test fun guestsAndCarriagesDoNotGetBareRoomTone() {
        assertTrue(OpenBankMatch.scenesOnline(
            "lively drawing room evening, murmur of many guests, cards shuffled at a far table",
            listOf(scene("Room Tone Stairs.wav", "room tone interior stairs"), scene("Generic room tone", "room tone interior"))).isEmpty())
        assertTrue(OpenBankMatch.scenesOnline(
            "evening air by the house entrance, horses breathing and shifting in harness, gravel under wheels",
            listOf(scene("room tone apartment airy +fridge barely audible bg", "room tone apartment fridge"))).isEmpty())
    }
    @Test fun specificObjectsOverrideCoarseKinds() {
        assertFalse(EventRequirements.compatible("glass_set_down", "a small hard case set down on a wooden table", "a glass set down on a table"))
        assertFalse(EventRequirements.compatible("crack", "iron roof sheets rattling and clanging loudly in the wind at night", "wood cracking and breaking"))
        assertFalse(EventRequirements.compatible("whistle", "a deep powerful foghorn blast from the lighthouse", "a small whistle blowing twice"))
        assertFalse(EventRequirements.compatible("bird", "swallows chirping and twittering from wires", "birds fluttering and flapping wings"))
        assertFalse(EventRequirements.compatible("pen", "a pen scratching quickly across a page", "Pen clicking"))
    }

    @Test fun aBedroomTitleCannotBeOverriddenByAnIncidentalLivingTag() {
        val r=scene("room-tone bedroom 756 PM", "room tone bedroom calm living")
        assertTrue(OpenBankMatch.scenesOnline("Quiet country drawing room, soft rustle of a newspaper", listOf(r)).isEmpty())
    }
    @Test fun aCarAtTheGateCannotGetBeachWind() {
        val p="Car engine idling at the gate, gravel crunching under boots, garden leaves rustling, faint sea breeze"
        assertEquals("car engine idle", OpenBankMatch.sceneQuery(p))
        assertTrue(OpenBankMatch.scenes(p,listOf(scene("Sea waves and wind", "sea beach wind"))).isEmpty())
        assertEquals(listOf("Car engine idling"), OpenBankMatch.scenes(p,listOf(scene("Car engine idling","car engine idle"))))
    }
    @Test fun aPianoSceneIsNotAnEmptyBedroom() {
        assertTrue(OpenBankMatch.scenesOnline("Drawing room filled with soft piano accompaniment and quiet singing",listOf(
            scene("Generic room tone", "room tone interior"))).isEmpty())
    }
    @Test fun aLibraryIsNotAPrivateStudyEvenWithBroadInteriorTags() {
        assertTrue(OpenBankMatch.scenesOnline("Small quiet study, floorboards creaking",listOf(
            scene("Library Ambience", "library quiet ambience room tone books"))).isEmpty())
    }

    @Test fun explicitlyOldVoicesAreAcceptedAsElderlyAndNeverAsChildren() {
        assertTrue(FreesoundMatch.event("laughter_elderly_man", "Laugh_old_man_3.wav", emptyList(), "an elderly man laughing"))
        assertFalse(FreesoundMatch.event("laughter_child", "Laugh_old_man_3.wav", emptyList(), "a child laughing"))
    }

    @Test fun motionAndPerspectiveAreRequiredEvenInLaterClauses() {
        val idle = scene("Car engine idling exterior", "car engine idle stationary outdoor")
        val driving = scene("Car interior 80km h", "car engine driving interior ambience")
        for (prompt in listOf("Quiet roadside, a car engine idling nearby", "Garden entrance, car engine idling, birds")) {
            assertTrue(OpenBankMatch.scenesOnline(prompt, listOf(driving)).isEmpty())
            assertFalse(OpenBankMatch.scenesOnline(prompt, listOf(idle)).isEmpty())
        }
        assertFalse(OpenBankMatch.scenesOnline("Car interior driving on a highway", listOf(driving)).isEmpty())
    }
    @Test fun atmosphereTagsCannotTurnSoloActionsIntoRoomTone() {
        for (title in listOf("Walking down the stairs", "Footsteps in a hallway", "Running upstairs")) {
            assertTrue(OpenBankMatch.scenesOnline("Echoing stone stairwell, boots on steps", listOf(
                scene(title, "stairs hallway interior ambience room tone atmosphere"))).isEmpty())
        }
        assertFalse(OpenBankMatch.scenesOnline("Quiet stone stairwell", listOf(
            scene("Stairwell roomtone", "stairs stairwell indoor roomtone"))).isEmpty())
    }
    @Test fun unrequestedTrafficCockpitOrMarketNeverBecomeTheBed() {
        val ringRoad = scene("Parisian Ring Road #1", "car paris ring road cockpit boulevard street traffic vehicle soundscape urban jam")
        val boulevardFlat = scene("Paris Apartment. Closed Window.", "apartment closed window street boulevard car atmosphere soundscape traffic urban air")
        val market = scene("Chapultepec Park Mexico City - Weekend ambience", "ambience park market bazar people talking birds outdoor day")
        for ((prompt, c) in listOf(
            "open yard by the gate, light wind in garden trees, gravel underfoot, faint birdsong and distant road noise" to ringRoad,
            "night air along a rutted country road, steady wind over open ground, gravel shifting underfoot" to ringRoad,
            "echoing stone stairwell, footsteps on worn steps, muffled sounds from behind apartment doors" to boulevardFlat,
            "open yard by the gate, light wind in garden trees, distant voices from the house, faint birdsong at dusk" to market)) {
            assertTrue(prompt, OpenBankMatch.scenesOnline(prompt, listOf(c)).isEmpty())
        }
        // Asked for explicitly, the same layers stay available.
        assertFalse(OpenBankMatch.scenesOnline("night street under open sky, steady cold wind, distant traffic", listOf(
            scene("Downtown of Maintenon, France", "street traffic urban night"))).isEmpty())
        assertFalse(OpenBankMatch.scenesOnline("busy market square, crowd voices, stalls", listOf(
            scene("Market square ambience", "market square crowd people talking ambience outdoor"))).isEmpty())
    }
    @Test fun loopedBedIsNeverARecordingOfAOneTimeChange() {
        val prompt = "Garden entrance, car engine idling, gravel, light breeze in the trees"
        assertTrue(OpenBankMatch.scenesOnline(prompt, listOf(scene("Car Ignition Starting with Idle and Stop",
            "car engine idle idling ignition exhaust"))).isEmpty())
        assertFalse(OpenBankMatch.scenesOnline(prompt, listOf(
            scene("Car engine idling exterior", "car engine idle stationary outdoor"))).isEmpty())
        assertTrue(OpenBankMatch.scenesOnline("Old wooden house hallway, evening", listOf(
            scene("Door opening and closing", "door hallway interior wood"))).isEmpty())
        // A long station recording stays an atmosphere even if a train arrives in it.
        assertFalse(OpenBankMatch.scenesOnline("Busy railway station platform, crowd murmur", listOf(
            scene("Railway station ambience, train arriving", "station platform crowd ambience train"))).isEmpty())
    }

}
