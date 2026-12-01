package com.brahmadeo.supertonic.tts.books

import com.brahmadeo.supertonic.tts.ambience.HumanReactions
import org.junit.Assert.*
import org.junit.Test

class HumanEventKindsTest {
    @Test fun everyReactionHasFiveDistinctSpeakerKeys() {
        for (action in listOf("laughter", "cry", "sob", "scream", "sigh", "giggle", "chuckle", "gasp", "groan", "cough", "sneeze", "yawn"))
            for (speaker in listOf("man", "woman", "elderly_man", "elderly_woman", "child")) {
                val key = "${action}_$speaker"
                assertEquals(key, EventKinds.resolve(key))
                assertTrue(key, HumanReactions.contains(key))
            }
        assertEquals(EventKinds.ALL.size, EventKinds.ALL.map { it.key }.distinct().size)
    }
    @Test fun explicitSpeakerInDescriptionSurvivesAGenericCloudKey() {
        assertEquals("sigh_elderly_man", HumanEventKinds.specific("sigh", "an elderly man sighing"))
        assertEquals("giggle_elderly_woman", HumanEventKinds.specific("giggle", "a grandmother giggling"))
        assertEquals("cry_child", HumanEventKinds.specific("cry", "a girl crying"))
        assertEquals("cry", HumanEventKinds.specific("cry", "someone crying"))
        assertEquals("cry", HumanEventKinds.specific("cry", "a baby crying"))
    }
}
