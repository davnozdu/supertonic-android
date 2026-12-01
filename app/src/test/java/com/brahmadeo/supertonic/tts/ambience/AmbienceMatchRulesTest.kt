package com.brahmadeo.supertonic.tts.ambience

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Правила выбора фона локации, голоса события и общей громкости клипов — без Android. */
class AmbienceMatchRulesTest {

    // ---- фон локации: закрытое помещение не подменяется улицей, полем или птицами ----

    @Test fun barnKeepsItsBarnInsteadOfANightField() {
        val field = OpenBankMatch.Scene("field", setOf("farm"), setOf("field", "night", "countryside"), "Campaign at night #3", 150.0)
        val barn = OpenBankMatch.Scene("barn", setOf("farm"), setOf("barn", "cows", "straw"), "Barn with cows #1", 235.0)
        assertEquals(listOf("barn"), OpenBankMatch.scenes(
            "inside a wooden barn, hay rustling, swallows chattering high under the roof, wind seeping through plank walls",
            listOf(field, barn)))
    }

    @Test fun bedroomIsNotBirdsAndWoodshedIsNotWindInGrass() {
        val birds = OpenBankMatch.Scene("birds", setOf("birds"), setOf("birds"), "Birds Waking #4", 377.0)
        val wind = OpenBankMatch.Scene("wind", setOf("wind"), setOf("wind", "grass"), "Wind in Tall Grass", 85.0)
        assertTrue(OpenBankMatch.scenes(
            "quiet bedroom, soft bed creaking, curtains rustling at the window, a bird fluttering on the sill",
            listOf(birds, wind)).isEmpty())
        assertTrue(OpenBankMatch.scenes(
            "inside a woodshed, dry wood creaking, wind pushing at the door, loose boards rattling",
            listOf(wind)).isEmpty())
    }

    @Test fun outdoorPlacesStillUseOutdoorRecordings() {
        val field = OpenBankMatch.Scene("field", setOf("farm"), setOf("field", "countryside"), "Countryside, cornfield", 120.0)
        assertEquals(listOf("field"), OpenBankMatch.scenes(
            "open countryside at dawn, a light wind over the cornfield", listOf(field)))
    }

    @Test fun indoorRecordingNeedsAnIndoorTitle() {
        assertTrue(OpenBankMatch.indoor("Paris Apartment. Closed Window."))
        assertTrue(OpenBankMatch.indoor("Barn with cows #1"))
        assertFalse(OpenBankMatch.indoor("Campaign at night #3"))
        assertFalse(OpenBankMatch.indoor("Barn Swallows in the City #2"))
    }

    // ---- голос события: возраст и пол из описания книги ----

    @Test fun aGirlsSobIsNotABabyCry() {
        assertEquals(listOf("cry_child"),
            OpenEventMatch.preferred("cry", "a girl's voice breaking into a sob"))
        assertEquals(listOf("cry_baby"), OpenEventMatch.preferred("cry", "a baby crying in another room"))
        assertEquals(listOf("cry_man", "cry"), OpenEventMatch.preferred("cry", "a man sobbing quietly"))
        // В базе есть cry_baby/cry_child/cry_woman — общий «cry» больше не берёт первый попавшийся детский плач.
        assertEquals(listOf("cry_child"),
            OpenEventMatch.eventsFor("cry", "a girl's voice breaking into a sob",
                setOf("cry_baby", "cry_child", "cry_woman", "cry_man")))
    }

    @Test fun aGirlsWhisperUsesAFemaleWhisper() {
        assertEquals(listOf("whisper_female", "whisper"),
            OpenEventMatch.preferred("whisper", "a girl's barely audible whisper, no words"))
        assertEquals(listOf("whisper_male", "whisper"),
            OpenEventMatch.preferred("whisper", "a boy's hoarse shaky whisper"))
    }

    @Test fun freesoundRejectsWrongAgeAndSpokenClips() {
        assertFalse(FreesoundMatch.event("cry", "Baby crying", listOf("baby", "cry"), "a girl's voice breaking into a sob"))
        assertFalse(FreesoundMatch.event("cry", "Woman crying", listOf("cry", "woman"), "a girl's voice breaking into a sob"))
        // «Без слов»: запись с английской речью не годится для русской книги.
        assertFalse(FreesoundMatch.event("whisper", "\"They're here!\" - Scared, whispered",
            listOf("whisper", "english"), "a barely audible whisper, no words"))
    }

    // ---- одна громкость: короткие звуки выравниваются по самой громкой четверти секунды ----

    @Test fun quietAndLoudClipsEndAtTheSameMomentaryLoudness() {
        val rate = 24_000
        fun tone(amplitude: Float): FloatArray {
            val pcm = FloatArray(rate * 2)
            for (i in rate / 2 until rate) {
                val v = (amplitude * kotlin.math.sin(2 * Math.PI * 1000 * i / rate)).toFloat()
                pcm[i * 2] = v; pcm[i * 2 + 1] = v
            }
            return pcm
        }
        val loud = tone(0.5f)
        val quiet = tone(0.05f)
        val gainLoud = Loudness.normalizeMomentary(loud, rate, Loudness.EVENT_LUFS, -1.5)
        val gainQuiet = Loudness.normalizeMomentary(quiet, rate, Loudness.EVENT_LUFS, -1.5)
        assertTrue("тихий клип поднимается сильнее", gainQuiet > gainLoud + 15)
        assertEquals(Loudness.EVENT_LUFS, Loudness.momentaryMax(loud, rate), 1.0)
        assertEquals(Loudness.EVENT_LUFS, Loudness.momentaryMax(quiet, rate), 1.0)
    }

    @Test fun aPeakIsNeverPushedAboveTheCeiling() {
        val rate = 24_000
        val pcm = FloatArray(rate * 2) { 0.9f }
        // Цель (−6 LUFS) недостижима: пик уже 0.9, поэтому усиление ограничено потолком −1.5 dBFS.
        val gain = Loudness.normalizeMomentary(pcm, rate, -6.0, -1.5)
        assertTrue("усиление $gain dB не должно поднимать пик", gain < 1.0)
        var peak = 0f
        for (v in pcm) if (kotlin.math.abs(v) > peak) peak = kotlin.math.abs(v)
        assertTrue("пик $peak", peak <= 0.95f)
    }
}
