package com.brahmadeo.supertonic.tts.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GigaAmTest {
    @Test fun piecesBecomeWords() {
        val v = GigaAm.words("<unk> 0\n▁Открой 1\n▁Git 2\nHub 3\n. 4\n<blk> 5\n")
        assertEquals("Открой GitHub.", GigaAm.text(intArrayOf(1, 2, 3, 0, 4, 5), v))
        assertEquals("", GigaAm.text(IntArray(0), v))
    }

    @Test fun longRecordingIsCutInAPauseAndKeptWhole() {
        val rate = GigaAm.SAMPLE_RATE
        val x = FloatArray(rate * 60) { if (it / rate % 7 == 0 && it % rate < rate / 2) 0f else 0.3f }
        val p = GigaAm.parts(x, rate * 25)
        assertTrue(p.all { it.size <= rate * 25 })
        assertTrue(x.contentEquals(p.reduce { a, b -> a + b }))
        assertEquals(0f, p[0].last(), 0f)
        assertTrue(GigaAm.parts(FloatArray(100), rate).isEmpty())
    }
}
