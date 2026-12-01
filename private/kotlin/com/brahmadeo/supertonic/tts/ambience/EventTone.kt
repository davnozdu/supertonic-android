package com.brahmadeo.supertonic.tts.ambience

import android.util.Log
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/** Генератор звуков иногда выдаёт вместо действия мелодию: «поцелуй» звучит шарманкой, «шёпот» — гудком. Такой клип
 * узнаётся по устойчивому чистому тону выше 300 Гц, которого у этого действия быть не должно (у колокола, свистка,
 * пения, воя он законный). Замер на всей базе 2619 клипов: при пороге 0,5 отсеиваются ровно 10, все — брак. */
object EventTone {
    const val LIMIT = 0.5
    /** Звуки, у которых тон — природа звука: инструменты, звонки, голоса, животные, моторы, скрип. */
    private val tonal = Regex("bell|chim|brass|band|shriek|tone|monitor|creak|squeak|hinge|ding|gong|whistl|horn|siren|beep|buzz|" +
        "alarm|ring|organ|piano|flute|violin|guitar|balalaika|harmonica|accordion|harp|music|sing|song|hymn|choir|lullaby|hum|whine|" +
        "howl|wail|roar|moan|groan|growl|bellow|owl|bird|chirp|tweet|cuckoo|crow|rooster|mosquito|bee|wasp|fly|cricket|cicada|frog|" +
        "kettle|engine|motor|car|truck|train|plane|jet|helicopter|spaceship|teleport|portal|magic|spell|glass|jingle|keys|twang|bowstring|" +
        "bow |string|telegraph|elevator|microwave|turnstile|computer|phone|clock strik|strike the hour|gramophone|music box|drone|vibrat|" +
        "ricochet|bullet|whiz|wind|kazoo|trumpet|bugle|drum|cymbal|tuning|scream|cry|sob|laugh|baby|child|dog|wolf|cat|cow|bull|horse|" +
        "neigh|sheep|goat|pig|dragon|ghost|monster|heartbeat|rumble|thunder|earthquake|explosion|avalanche|dial tone|radio|tv|" +
        "television|static|feedback|squeal|screech|brake|hiss")

    fun tonalByNature(kind: String, prompt: String): Boolean =
        tonal.containsMatchIn(prompt.lowercase()) || tonal.containsMatchIn(kind.replace('_', ' ').lowercase())

    private val checked = ConcurrentHashMap<String, Boolean>()

    /** Брак: устойчивый тон у действия, которое тоном не звучит. Сбой декодирования — не брак (решает остальная цепочка). */
    fun broken(file: File, kind: String, prompt: String): Boolean {
        if (tonalByNature(kind, prompt)) return false
        val id = "${file.path}:${file.length()}:${file.lastModified()}"
        return checked.getOrPut(id) {
            val (pcm, rate) = ClipLevel.mono(file) ?: return@getOrPut false
            val share = sustainedTone(pcm, rate)
            (share > LIMIT).also { if (it) Log.i("EventTone", "${file.name}: tone ${"%.2f".format(share)} for $kind — skipped") }
        }
    }

    /** То же для клипа, только что созданного генератором (interleaved stereo). */
    fun brokenPcm(stereo: FloatArray, rate: Int, kind: String, prompt: String): Boolean {
        if (tonalByNature(kind, prompt)) return false
        val mono = FloatArray(stereo.size / 2) { (stereo[it * 2] + stereo[it * 2 + 1]) * 0.5f }
        return sustainedTone(mono, rate) > LIMIT
    }

    /** Доля громких кадров, где пик 300–4000 Гц выше медианы полосы на 30 дБ и держится на той же частоте 4 кадра. */
    fun sustainedTone(mono: FloatArray, rate: Int): Double {
        val step = maxOf(1, Math.round(rate / 16000.0).toInt())
        val sr = rate.toDouble() / step
        val x = FloatArray(mono.size / step) { var s = 0f; for (k in 0 until step) s += mono[it * step + k]; s / step }
        val n = 2048; val hop = 512
        if (x.size < n * 2) return 0.0
        val window = DoubleArray(n) { 0.5 - 0.5 * cos(2 * PI * it / (n - 1)) }
        val lo = (300 * n / sr).toInt(); val hi = (4000 * n / sr).toInt().coerceAtMost(n / 2)
        val frames = (x.size - n) / hop
        val loud = DoubleArray(frames); val peakBin = IntArray(frames); val ratio = DoubleArray(frames)
        val re = DoubleArray(n); val im = DoubleArray(n)
        for (f in 0 until frames) {
            var e = 0.0
            for (i in 0 until n) { val v = x[f * hop + i] * window[i]; re[i] = v; im[i] = 0.0; e += v * v }
            loud[f] = sqrt(e / n)
            fft(re, im)
            val band = DoubleArray(hi - lo) { val k = lo + it; sqrt(re[k] * re[k] + im[k] * im[k]) + 1e-9 }
            var best = 0; for (k in band.indices) if (band[k] > band[best]) best = k
            val sorted = band.sortedArray(); val med = sorted[sorted.size / 2]
            peakBin[f] = best; ratio[f] = 20 * log10(band[best] / med)
        }
        val maxLoud = loud.maxOrNull() ?: return 0.0
        val keep = BooleanArray(frames) { loud[it] > maxLoud * 0.1 }
        val tonalFrame = BooleanArray(frames) { ratio[it] > 30 && keep[it] }
        var sustained = 0
        for (f in 0 until frames - 3) {
            if ((0..3).all { tonalFrame[f + it] }) {
                val bins = (0..3).map { peakBin[f + it] }
                if (bins.max() - bins.min() <= 1) sustained++
            }
        }
        return sustained.toDouble() / maxOf(1, keep.count { it })
    }

    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * PI / len; val wr = cos(ang); val wi = sin(ang)
            for (i in 0 until n step len) {
                var cr = 1.0; var ci = 0.0
                for (k in 0 until len / 2) {
                    val ur = re[i + k]; val ui = im[i + k]
                    val vr = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                    val vi = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                    re[i + k] = ur + vr; im[i + k] = ui + vi
                    re[i + k + len / 2] = ur - vr; im[i + k + len / 2] = ui - vi
                    val nr = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = nr
                }
            }
            len = len shl 1
        }
    }
}
