package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SoftJoinTest {
    private fun tone(n: Int, v: Short = 10000) = ByteArray(n * 2).also { for (i in 0 until n) { it[2 * i] = v.toByte(); it[2 * i + 1] = (v.toInt() shr 8).toByte() } }
    private fun sample(b: ByteArray, i: Int) = ((b[2 * i].toInt() and 255) or (b[2 * i + 1].toInt() shl 8)).toShort().toInt()

    /** Ни один байт не теряется: всё, что вошло, выходит — в том же порядке. */
    @Test fun nothingIsLost() {
        val j = SoftJoin(1000, fadeOutMs = 40, fadeInMs = 12)
        var out = 0
        for (k in 0 until 5) out += j.push(tone(37)).size
        out += j.flush().size
        assertEquals(5 * 37 * 2, out)
    }

    /** На стыке хвост затухает до нуля, следующий голос входит с нуля и через 12 мс звучит в полную силу. */
    @Test fun fadesAtTheJoin() {
        val j = SoftJoin(1000, fadeOutMs = 40, fadeInMs = 12)
        val first = j.push(tone(200))
        assertEquals(10000, sample(first, first.size / 2 - 1))
        val tail = j.join()
        assertEquals(40, tail.size / 2)
        assertTrue(kotlin.math.abs(sample(tail, tail.size / 2 - 1)) < 300)
        val next = j.push(tone(100))
        assertTrue(sample(next, 0) < 1000)
        assertEquals(10000, sample(next, 20))
    }

    @Test fun gapAddsOnlyMissingSilence() {
        assertEquals(220 * 2, SoftJoin.gap(null, 1000).size)
        val withSilence = tone(100) + ByteArray(300 * 2)
        assertEquals(0, SoftJoin.gap(withSilence, 1000).size)
    }
}
