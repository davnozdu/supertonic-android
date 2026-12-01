package com.brahmadeo.supertonic.tts.ambience

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.log10

/** Потоковый подсчёт громкости (12 ноября) должен давать то же, что прежний — по массивам во всю длину записи. */
class LoudnessStreamTest {
    private class Bq(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double)

    // Прежний расчёт дословно (коэффициенты — те же формулы, что в Loudness.kWeighting).
    private fun reference(pcm: FloatArray, rate: Int): Double {
        val g = 3.99984385397; val q1 = 0.7071752369554193; val f1 = 1681.9744509555319
        val a = Math.pow(10.0, g / 40); val w1 = 2 * Math.PI * f1 / rate; val al1 = Math.sin(w1) / (2 * q1); val c1 = Math.cos(w1)
        val n0 = (a + 1) - (a - 1) * c1 + 2 * Math.sqrt(a) * al1
        val shelf = Bq(a * ((a + 1) + (a - 1) * c1 + 2 * Math.sqrt(a) * al1) / n0, -2 * a * ((a - 1) + (a + 1) * c1) / n0,
            a * ((a + 1) + (a - 1) * c1 - 2 * Math.sqrt(a) * al1) / n0, 2 * ((a - 1) - (a + 1) * c1) / n0, ((a + 1) - (a - 1) * c1 - 2 * Math.sqrt(a) * al1) / n0)
        val q2 = 0.5003270373253953; val f2 = 38.13547087613982
        val w2 = 2 * Math.PI * f2 / rate; val al2 = Math.sin(w2) / (2 * q2); val c2 = Math.cos(w2); val n2 = 1 + al2
        val hp = Bq((1 + c2) / 2 / n2, -(1 + c2) / n2, (1 + c2) / 2 / n2, -2 * c2 / n2, (1 - al2) / n2)
        val frames = pcm.size / 2
        val weighted = Array(2) { ch ->
            var x = DoubleArray(frames) { pcm[it * 2 + ch].toDouble() }
            for (f in listOf(shelf, hp)) {
                val y = DoubleArray(frames); var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
                for (i in 0 until frames) { val v = f.b0 * x[i] + f.b1 * x1 + f.b2 * x2 - f.a1 * y1 - f.a2 * y2; x2 = x1; x1 = x[i]; y2 = y1; y1 = v; y[i] = v }
                x = y
            }
            x
        }
        val block = (0.4 * rate).toInt(); val step = block / 4
        val powers = ArrayList<Double>(); var start = 0
        while (start + block <= frames) {
            var sum = 0.0
            for (ch in 0..1) { var s = 0.0; for (i in start until start + block) s += weighted[ch][i] * weighted[ch][i]; sum += s / block }
            powers += sum; start += step
        }
        fun lufs(p: Double) = -0.691 + 10 * log10(p)
        val absolute = powers.filter { lufs(it) > -70.0 }
        val relative = lufs(absolute.average()) - 10.0
        return lufs(absolute.filter { lufs(it) > relative }.ifEmpty { absolute }.average())
    }

    private fun signal(rate: Int, seconds: Int): FloatArray {
        val r = java.util.Random(7); val n = rate * seconds
        return FloatArray(n * 2) { i -> val t = (i / 2).toDouble() / rate
            (0.3 * Math.sin(2 * Math.PI * 440 * t) * (1 + Math.sin(t)) / 2 + 0.05 * r.nextGaussian()).toFloat() }
    }

    @Test
    fun sameLoudnessAsBefore() {
        for (rate in listOf(44100, 48000, 24000, 11025)) {
            val pcm = signal(rate, 12)
            assertEquals("rate $rate", reference(pcm, rate), Loudness.integrated(pcm, rate), 1e-6)
        }
    }
}
