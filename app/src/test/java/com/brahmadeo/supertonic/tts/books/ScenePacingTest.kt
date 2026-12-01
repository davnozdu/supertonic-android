package com.brahmadeo.supertonic.tts.books

import com.brahmadeo.supertonic.tts.ambience.ScenePacing
import com.brahmadeo.supertonic.tts.books.prepare.SceneMarking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Темп аудиоспектакля: «удары» начала абзацев, их поиск по фразе и огибающие громкости. */
class ScenePacingTest {
    @Test fun beatsOfParagraphs() {
        // раздел 0: место 1, 1, 2 (смена), затем пик и развязка; раздел 1 начинается без удара.
        val sections = listOf(0, 0, 0, 0, 0, 0, 1)
        val places = listOf<Int?>(1, 1, 2, 2, 2, 2, 3)
        val tension = listOf<Int?>(0, 0, 1, 3, 2, 0, 0)
        val b = SceneMarking.beats(sections, places, tension).toList()
        assertEquals(listOf(0, 0, TensionIndex.BEAT_SCENE, TensionIndex.BEAT_PEAK, 0, TensionIndex.BEAT_INTERLUDE, 0), b)
    }

    @Test fun interludeIsRare() {
        val n = 20
        val tension = (0 until n).map { if (it % 2 == 0) 2 else 0 }
        val b = SceneMarking.beats(List(n) { 0 }, List(n) { 1 }, tension)
        assertTrue(b.count { it == TensionIndex.BEAT_INTERLUDE } <= 2)
    }

    @Test fun beatIsFoundOnlyAtTheStartOfItsParagraph() {
        val first = "Спокойный вечер тянулся долго и тихо над рекой."
        val peak = "Вдруг дверь распахнулась, и в комнату ворвался человек с ножом."
        val builder = TensionIndex.Companion.Builder()
        builder.add(first, 0); builder.add(peak, 3, TensionIndex.BEAT_PEAK)
        val index = TensionIndex.parse(builder.build().toJson())
        assertEquals(TensionIndex.BEAT_PEAK, index.beat(peak))
        assertEquals(TensionIndex.BEAT_PEAK, index.beat("Вдруг дверь распахнулась, и в комнату"))
        assertNull(index.beat("в комнату ворвался человек с ножом."))
        assertNull(index.beat(first))
        assertEquals(3, index.find(peak, emptyList()))
    }

    @Test fun envelopes() {
        // Стихание: к середине тишины −9 дБ, к её концу снова 1.
        assertEquals(0.35f, ScenePacing.envelope(1, 450, 900, false), 0.01f)
        assertEquals(1f, ScenePacing.envelope(1, 900, 900, false), 0.01f)
        // Перебивка: музыка встаёт вдвое, фон слабее; к началу речи — обратно.
        assertEquals(2f, ScenePacing.envelope(2, 1500, 3500, true), 0.01f)
        assertEquals(1.4f, ScenePacing.envelope(2, 1500, 3500, false), 0.01f)
        assertEquals(1f, ScenePacing.envelope(2, 3500, 3500, true), 0.01f)
        assertEquals(1f, ScenePacing.envelope(0, 100, 3500, true), 0.01f)
    }

    /** Темп слышен (≥ 7 %), но не карикатурен; «Выразительность» 0 выключает, 200 % удваивает. */
    @Test fun tempoIsAudibleAndScaled() {
        assertEquals(0.93f, ScenePacing.tempo(0), 0.001f)
        assertEquals(1.1f, ScenePacing.tempo(3), 0.001f)
        assertEquals(1f, ScenePacing.tempo(1), 0.001f)
        assertEquals(1f, ScenePacing.tempo(3, 0f), 0.001f)
        assertEquals(1.2f, ScenePacing.tempo(3, 2f), 0.001f)
    }

    /** Активные места при напряжении громче, тихие уступают музыке. */
    @Test fun activePlacesGrow() {
        assertTrue(ScenePacing.activePlace("A violent thunderstorm, heavy rain on the roof"))
        assertTrue(ScenePacing.activePlace("Busy market square, crowd chatter"))
        assertTrue(!ScenePacing.activePlace("Quiet study, a clock ticking"))
        assertEquals(1.8f, ScenePacing.bedGain(3, true), 0.001f)
        assertEquals(0.75f, ScenePacing.bedGain(3, false), 0.001f)
        assertEquals(1f, ScenePacing.bedGain(0, true), 0.001f)
    }

    /** «Тревожные» записи места: свои файлы, отдельные от обычных вариантов. */
    @Test fun tenseClipNames() {
        assertTrue(BookFiles.SOUND.matches("l3t_0.m4a"))
        assertTrue(BookFiles.SOUND.matches("l3_1.m4a"))
        assertTrue(ScenePacing.tensePrompt("Storm at sea").startsWith("Storm at sea, "))
    }

    @Test fun locationPeakSurvivesTheFile() {
        val loc = SceneIndex.Location("l1", "палуба", "Storm at sea", 5, emptyList(), "outdoor", 3)
        val index = SceneIndex.Companion.Builder(listOf(loc)).build()
        assertEquals(3, SceneIndex.parse(index.toJson()).locations.single().peak)
    }
}
