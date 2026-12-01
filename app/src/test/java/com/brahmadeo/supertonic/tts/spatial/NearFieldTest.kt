package com.brahmadeo.supertonic.tts.spatial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NearFieldTest {
    private fun levels(f: Double, angle: Float, m: Float): Pair<Double, Double> {
        val rate = 24000; val n = rate; val nf = NearField(rate); val y = FloatArray(n * 2)
        for (i in 0 until n) { val v = (0.3 * Math.sin(2 * Math.PI * f * i / rate)).toFloat(); y[2 * i] = v; y[2 * i + 1] = v }
        nf.process(y, n, angle, m)
        var l = 0.0; var r = 0.0
        for (i in n / 2 until n) { l += y[2 * i] * y[2 * i]; r += y[2 * i + 1] * y[2 * i + 1] }
        val ref = 0.045 * (n / 2)
        return 10 * Math.log10(l / ref) to 10 * Math.log10(r / ref)
    }

    @Test fun farSoundsAreUntouched() {
        val (l, r) = levels(150.0, 90f, 1.2f)
        assertEquals(0.0, l, 0.05); assertEquals(0.0, r, 0.05)
    }

    @Test fun atTheEarTheFarEarIsShadowedAtLowFrequencies() {
        val (l, r) = levels(150.0, 90f, 0.2f)
        assertTrue("ILD ${r - l}", r - l > 10.0)
        val (l2, r2) = levels(150.0, -90f, 0.2f)
        assertTrue(l2 - r2 > 10.0)
    }

    @Test fun inFrontBothEarsAlike() {
        val (l, r) = levels(500.0, 0f, 0.3f)
        assertEquals(l, r, 0.1)
    }
}
