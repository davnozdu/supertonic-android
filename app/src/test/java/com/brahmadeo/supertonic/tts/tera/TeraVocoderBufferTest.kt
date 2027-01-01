package com.brahmadeo.supertonic.tts.tera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TeraVocoderBufferTest {
    @Test fun packsChannelsAndClearsReusedPadding() {
        val window = TeraVocoderBuffer()
        val latent = FloatArray(144 * 7) { (it + 1).toFloat() }
        val first = window.fill(latent, 7, 0, 5, 6)
        assertTrue(first.isDirect)
        val second = window.fill(latent, 7, 3, 2, 4)
        assertSame(first, second)
        val expected = FloatArray(144 * 4) { i ->
            if (i % 4 < 2) latent[(i / 4) * 7 + 3 + i % 4] else 0f
        }
        val sampled = FloatArray(second.remaining()).also { second.get(it) }
        assertArrayEquals(expected, sampled, 0f)
    }
}
