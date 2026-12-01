package com.brahmadeo.supertonic.tts.books

import com.brahmadeo.supertonic.tts.books.prepare.VoiceSounds
import org.junit.Assert.*
import org.junit.Test

class VoiceSoundsEvidenceTest {
    @Test fun specificVoicesCoverTheSameGenericFallback() {
        assertEquals(VoiceSounds.family("cry"), VoiceSounds.family("cry_woman"))
        assertEquals(VoiceSounds.family("cry"), VoiceSounds.family("sob_man"))
        assertEquals(VoiceSounds.family("laugh_soft"), VoiceSounds.family("laughter_woman"))
        assertEquals(VoiceSounds.family("shout"), VoiceSounds.family("scream_woman"))
        assertNotEquals(VoiceSounds.family("scream"), VoiceSounds.family("fox_scream"))
    }
    @Test fun aSmileAndSilentPauseAreNotAudibleReactions() {
        assertFalse(VoiceSounds.supported("chuckle_woman", "Анна улыбнулась.", "Анна улыбнулась"))
        assertFalse(VoiceSounds.supported("chuckle_man", "Он бросил смешливый взгляд на сестру.", "бросил смешливый взгляд"))
        assertFalse(VoiceSounds.supported("sigh_elderly_man", "Немного помолчав, он вдруг спросил:", "Немного помолчав"))
        assertFalse(VoiceSounds.supported("cry_woman", "Она пришла с покрасневшими от слёз глазами.", "от слёз глазами"))
    }
    @Test fun explicitlyAudibleReactionsSurvive() {
        assertTrue(VoiceSounds.supported("laughter_woman", "– Да! – засмеялась Анна.", "засмеялась Анна"))
        assertTrue(VoiceSounds.supported("sigh_elderly_man", "Он говорил, перемежая каждое слово вздохами.", "каждое слово вздохами"))
        assertTrue(VoiceSounds.supported("cry_woman", "Вера вдруг заплакала.", "вдруг заплакала"))
    }
    @Test fun fallbackUsesGrammarAcrossReactionsAndLeavesUnknownSpeakersGeneric() {
        for ((kind, text, expected) in listOf(
            Triple("cry", "Она сидела и плакала", "cry_woman"),
            Triple("cry", "Он горько заплакал", "cry_man"),
            Triple("laugh_soft", "Незнакомка рассмеялась", "laughter_woman"),
            Triple("shout", "Путник закричал", "scream_man"),
            Triple("sigh", "Бабушка тяжело вздохнула", "sigh_elderly_woman"),
            Triple("cry", "Ребёнок тихо плачет", "cry_child"),
            Triple("cry", "Они плачут", "cry"),
            Triple("cry", "Ребёнок смотрел как женщина плакала", "cry_woman"))) {
            val words = text.split(' ')
            val at = VoiceSounds.index(words, kind)!!
            assertEquals(text, expected, VoiceSounds.specific(kind, words, at))
        }
    }

}
