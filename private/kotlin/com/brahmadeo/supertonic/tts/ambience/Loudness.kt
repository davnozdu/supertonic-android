package com.brahmadeo.supertonic.tts.ambience

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/** Integrated loudness (ITU-R BS.1770-4: K-weighting, 400 ms blocks with 75 % overlap, absolute −70 LUFS and
 * relative −10 LU gates) and normalisation, so every location of every book sounds equally loud at one volume. */
object Loudness {
    /** Фон обстановки: тихо и мягко, чтобы лежать под голосом и не превращаться в гул. Раньше было −14 LUFS — так же
     * громко, как музыка: плотный фон приходилось загонять в лимитер, он звучал резко и «шумом», а звуки событий из
     * базы (−24 LUFS) терялись под ним. */
    const val TARGET_LUFS = -26.0
    /** Generated music: as loud as the bundled tracks (measured −11.5…−13.6, mean −12.7 LUFS), so one music slider fits all. */
    const val MUSIC_LUFS = -12.5
    /** Пик музыки после выравнивания не выше этого: без ограничителя и хрипа на громких нотах. */
    const val MUSIC_PEAK_DB = -1.0
    /** Звук события: цель по самой громкой четверти секунды (не по интегральной — она у коротких почти тишина).
     * −20 — это середина того, как звучали клипы базы до выравнивания: уровень ползунка «Звуки событий» не меняется. */
    const val EVENT_LUFS = -20.0
    private const val CEILING = 0.9f

    private class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double)

    private fun kWeighting(rate: Int): List<Biquad> {
        // Pre-filter (high shelf) and RLB high-pass, coefficients derived for any sample rate (as pyloudnorm).
        val g = 3.99984385397; val q1 = 0.7071752369554193; val f1 = 1681.9744509555319
        val a = 10.0.pow(g / 40); val w1 = 2 * Math.PI * f1 / rate; val al1 = sin(w1) / (2 * q1); val c1 = cos(w1)
        val n0 = (a + 1) - (a - 1) * c1 + 2 * sqrt(a) * al1
        val shelf = Biquad(a * ((a + 1) + (a - 1) * c1 + 2 * sqrt(a) * al1) / n0, -2 * a * ((a - 1) + (a + 1) * c1) / n0,
            a * ((a + 1) + (a - 1) * c1 - 2 * sqrt(a) * al1) / n0, 2 * ((a - 1) - (a + 1) * c1) / n0, ((a + 1) - (a - 1) * c1 - 2 * sqrt(a) * al1) / n0)
        val q2 = 0.5003270373253953; val f2 = 38.13547087613982
        val w2 = 2 * Math.PI * f2 / rate; val al2 = sin(w2) / (2 * q2); val c2 = cos(w2); val n2 = 1 + al2
        val highPass = Biquad((1 + c2) / 2 / n2, -(1 + c2) / n2, (1 + c2) / 2 / n2, -2 * c2 / n2, (1 - al2) / n2)
        return listOf(shelf, highPass)
    }

    /** Loudness of interleaved stereo [pcm] in LUFS (−∞ for silence). */
    fun integrated(pcm: FloatArray, rate: Int): Double {
        val powers = blockPowers(pcm, rate)
        fun lufs(p: Double) = -0.691 + 10 * log10(p)
        val absolute = powers.filter { lufs(it) > -70.0 }
        if (absolute.isEmpty()) return Double.NEGATIVE_INFINITY
        val relative = lufs(absolute.average()) - 10.0
        val gated = absolute.filter { lufs(it) > relative }
        return lufs(gated.ifEmpty { absolute }.average())
    }

    /** 400-мс блоки (75 % перекрытия) K-взвешенной мощности — общая основа интегральной и мгновенной громкости.
     * Потоком: фильтр идёт по звуку со своим состоянием, квадраты сразу складываются в суммы по шагу блока (¼ блока).
     * Раньше на каждый канал заводились массивы double во всю длину записи (~180 МБ на 120 с при 48 кГц): из-за
     * этого звуки книги не готовились в несколько потоков, а сам расчёт гонял сотни мегабайт через память. */
    private fun blockPowers(pcm: FloatArray, rate: Int): List<Double> {
        val frames = pcm.size / 2
        val block = (0.4 * rate).toInt(); val step = block / 4
        if (step <= 0 || frames < block) return emptyList()
        // Блок ровно из четырёх шагов (44,1/48/24/22,05 кГц); иначе — сумма блока по префиксу отдельных отсчётов.
        val exact = block == step * 4
        val unit = if (exact) step else 1
        val units = frames / unit
        val sums = DoubleArray(units)
        val filters = kWeighting(rate)
        for (ch in 0..1) {
            val x1 = DoubleArray(filters.size); val x2 = DoubleArray(filters.size)
            val y1 = DoubleArray(filters.size); val y2 = DoubleArray(filters.size)
            for (u in 0 until units) {
                var acc = 0.0
                val from = u * unit
                for (i in from until from + unit) {
                    var v = pcm[i * 2 + ch].toDouble()
                    for (k in filters.indices) {
                        val f = filters[k]
                        val y = f.b0 * v + f.b1 * x1[k] + f.b2 * x2[k] - f.a1 * y1[k] - f.a2 * y2[k]
                        x2[k] = x1[k]; x1[k] = v; y2[k] = y1[k]; y1[k] = y; v = y
                    }
                    acc += v * v
                }
                sums[u] += acc
            }
        }
        val powers = ArrayList<Double>()
        if (exact) {
            var k = 0
            while (k + 4 <= units) { powers += (sums[k] + sums[k + 1] + sums[k + 2] + sums[k + 3]) / block; k++ }
        } else {
            val prefix = DoubleArray(units + 1)
            for (i in 0 until units) prefix[i + 1] = prefix[i] + sums[i]
            var start = 0
            while (start + block <= frames) { powers += (prefix[start + block] - prefix[start]) / block; start += step }
        }
        return powers
    }

    /** Самая громкая четверть секунды клипа: у короткого звука (щелчок, крик, плач) интегральная громкость почти
     * вся из тишины и о слышимости не говорит. По этому значению выравнивают звуки событий, чтобы «удар» и «шорох»
     * приходили одинаково громкими. */
    fun momentaryMax(pcm: FloatArray, rate: Int): Double {
        var best = 0.0
        for (p in blockPowers(pcm, rate)) if (p > best) best = p
        if (best <= 0.0) return Double.NEGATIVE_INFINITY
        return -0.691 + 10 * log10(best)
    }

    /** [pcm] по самой громкой четверти секунды к [target] LUFS, пик не выше [maxPeakDb]. */
    fun normalizeMomentary(pcm: FloatArray, rate: Int, target: Double = EVENT_LUFS, maxPeakDb: Double = -1.5): Double {
        val now = momentaryMax(pcm, rate)
        if (now.isInfinite()) return 0.0
        var db = (target - now).coerceIn(-24.0, 24.0)
        var peak = 0f; for (v in pcm) { val m = abs(v); if (m > peak) peak = m }
        if (peak > 1e-6f) db = minOf(db, maxPeakDb - 20 * log10(peak.toDouble()))
        val gain = 10.0.pow(db / 20).toFloat()
        for (i in pcm.indices) {
            val v = pcm[i] * gain; val m = abs(v)
            pcm[i] = if (m <= CEILING) v else Math.copySign(CEILING + (1 - CEILING) * tanh((m - CEILING) / (1 - CEILING)).toFloat(), v)
        }
        return db
    }

    /** Пик [pcm] поднят до [ceiling] (по умолчанию −3 dBFS): звук события не «выравнивают по громкости» — у щелчка и у
     * удара двери она разная по природе, а слышно их по пику. Так событие из базы и созданное на телефоне звучат одинаково. */
    fun peak(pcm: FloatArray, ceiling: Float = 0.7f): Double {
        var max = 0f
        for (v in pcm) { val m = abs(v); if (m > max) max = m }
        if (max <= 0.0001f) return 0.0
        val gain = ceiling / max
        for (i in pcm.indices) pcm[i] = (pcm[i] * gain).coerceIn(-1f, 1f)
        return (20 * log10(gain.toDouble()))
    }

    /** [pcm] brought to [target] LUFS in place; peaks above [CEILING] are softly limited (≤ 1.0). Returns the gain in dB. */
    /** [maxPeakDb]: усиление не выше того, при котором пик дошёл бы до этого уровня (dBFS). Для музыки: у пианино и
     * струнных разброс тихого и громкого 18 дБ, подъём до [MUSIC_LUFS] загонял пики на +5 дБ в ограничитель — на
     * громких высоких нотах это слышно как хрип. Трек выходит тише цели — его выравнивает ползунок громкости музыки. */
    fun normalize(pcm: FloatArray, rate: Int, target: Double = TARGET_LUFS, maxPeakDb: Double? = null): Double {
        val now = integrated(pcm, rate)
        if (now.isInfinite()) return 0.0
        var db = (target - now).coerceIn(-30.0, 30.0)
        if (maxPeakDb != null) {
            var peak = 0f; for (v in pcm) { val m = abs(v); if (m > peak) peak = m }
            if (peak > 1e-6f) db = minOf(db, maxPeakDb - 20 * log10(peak.toDouble()))
        }
        val gain = 10.0.pow(db / 20).toFloat()
        for (i in pcm.indices) {
            val v = pcm[i] * gain; val m = abs(v)
            pcm[i] = if (m <= CEILING) v else Math.copySign(CEILING + (1 - CEILING) * tanh((m - CEILING) / (1 - CEILING)).toFloat(), v)
        }
        return db
    }
}
