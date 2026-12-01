package com.brahmadeo.supertonic.tts.ambience

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Готовая музыка с телефона подбирается по смыслу (тот же инструмент, настроение, темп), а не по точной фразе.
 * В облако за новой записью идём только если у себя ничего подходящего нет. */
class MusicReuseMatchTest {
    private val request = "sparse solo piano, slow tempo, neutral and plain, 60 BPM"

    @Test fun aNewWordingStillFindsTheReadyPiano() {
        val ready = "calm solo piano, slow gentle melody, warm and intimate, 70 BPM"
        assertTrue(MusicMatch.fits(request, ready))
        assertTrue(MusicMatch.score(request, ready) > 0)
    }

    @Test fun anotherInstrumentIsNotSubstituted() {
        assertFalse(MusicMatch.fits(request, "dark instrumental ambient drone music, ominous and slow"))
        assertFalse(MusicMatch.fits(request, "warm solo cello, gentle and slow, 70 BPM"))
    }

    @Test fun oppositeMoodIsRefused() {
        assertFalse(MusicMatch.fits("calm soft piano, slow", "tense uneasy piano, slow"))
    }

    @Test fun tempoFamilyAndBpmStillMatter() {
        assertFalse(MusicMatch.fits(request, "sparse solo piano, fast and busy, 140 BPM"))
    }

    @Test fun vocalsAreNeverReused() {
        assertFalse(MusicMatch.fits(request, "sparse solo piano with soft singing, slow, 60 BPM"))
    }

    @Test fun unrelatedMusicScoresZero() {
        assertEqualsZero(MusicMatch.score(request, "jazz trio with walking bass"))
    }

    private fun assertEqualsZero(value: Int) = assertTrue("ожидался 0, получено $value", value == 0)
}
