package com.brahmadeo.supertonic.tts.cards

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Живая запись человека (моно, −1…1): где в ней говорят и как её привести в порядок, не сдвинув ни на один отсчёт. Без Android. */
internal object CardTake {
    /** Кусок речи в отсчётах. */
    data class Span(val from: Int, val to: Int)
    private const val STEP = 0.02

    private fun levels(x: FloatArray, n: Int) = DoubleArray(x.size / n) { f ->
        var s = 0.0; for (i in f * n until f * n + n) s += x[i].toDouble() * x[i]
        10 * log10(s / n + 1e-12)
    }

    /** Фразы между паузами от 0,4 с; длиннее [most] секунд делится в самом тихом месте: столько слышит распознаватель. */
    fun spans(x: FloatArray, rate: Int, most: Double = 18.0): List<Span> {
        val n = (rate * STEP).toInt(); val db = levels(x, n)
        if (db.isEmpty()) return emptyList()
        val sorted = db.sorted(); val loud = sorted[(sorted.size * 95 / 100).coerceAtMost(sorted.size - 1)]; val quiet = sorted[sorted.size / 10]
        if (loud < -55) return emptyList()
        // Говорят без пауз — тихого места нет, порог отсчитывается от громкого.
        val limit = maxOf(loud - 28, minOf(quiet + 8, loud - 12))
        val runs = ArrayList<IntArray>()
        for (i in db.indices) if (db[i] > limit) { if (runs.isNotEmpty() && i - runs.last()[1] <= (0.4 / STEP).toInt()) runs.last()[1] = i + 1 else runs += intArrayOf(i, i + 1) }
        val out = ArrayList<Span>(); val pad = (0.1 / STEP).toInt()
        fun add(a: Int, b: Int) {
            if ((b - a) * STEP <= most) { out += Span(a * n, minOf(b * n, x.size)); return }
            val third = (b - a) / 3; val cut = (a + third until b - third).minByOrNull { i -> (maxOf(a, i - 3)..minOf(b - 1, i + 3)).sumOf { db[it] } }!!
            add(a, cut); add(cut, b)
        }
        val spoken = runs.filter { it[1] - it[0] >= (0.14 / STEP).toInt() }
        for ((i, r) in spoken.withIndex()) add(maxOf(r[0] - pad, if (i > 0) minOf(r[0], (spoken[i - 1][1] + r[0]) / 2) else 0), minOf(r[1] + pad, if (i + 1 < spoken.size) (r[1] + spoken[i + 1][0]) / 2 else db.size))
        return out
    }

    /** Гул ниже 80 Гц срезан, тихие и громкие фразы сближены, между фразами запись на 8 дБ тише. Длина и время не меняются. */
    fun clean(x: FloatArray, rate: Int, spans: List<Span>): FloatArray {
        val w = 2 * PI * 80 / rate; val a = sin(w) / sqrt(2.0); val c = cos(w); val a0 = 1 + a
        val b0 = (1 + c) / 2 / a0; val b1 = -(1 + c) / a0; val a1 = -2 * c / a0; val a2 = (1 - a) / a0
        var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
        val y = FloatArray(x.size)
        for (i in x.indices) { val v = x[i].toDouble(); val o = b0 * v + b1 * x1 + b0 * x2 - a1 * y1 - a2 * y2; x2 = x1; x1 = v; y2 = y1; y1 = o; y[i] = o.toFloat() }
        if (spans.isEmpty()) return y
        val rms = spans.map { s -> var e = 0.0; for (i in s.from until s.to) e += y[i].toDouble() * y[i]; 10 * log10(e / (s.to - s.from).coerceAtLeast(1) + 1e-12) }
        val middle = rms.sorted()[rms.size / 2]
        val gains = rms.map { 10.0.pow(((middle - it) * 0.7).coerceIn(-6.0, 6.0) / 20).toFloat() }
        val low = 10.0.pow(-8.0 / 20).toFloat(); val follow = 1f - kotlin.math.exp(-1.0 / (rate * 0.04)).toFloat()
        var at = 0; var g = low; val early = (rate * 0.06).toInt()
        for (i in y.indices) {
            while (at < spans.size && i >= spans[at].to) at++
            val target = if (at < spans.size && i >= spans[at].from - early) gains[at] else low
            g += (target - g) * follow; y[i] *= g
        }
        return y
    }

    /** По шагам в [BLOCK] отсчётов: должна ли музыка быть под голосом. Уходит заранее и не поднимается в коротких паузах. */
    fun under(size: Int, rate: Int, spans: List<Span>): BooleanArray {
        val out = BooleanArray(size / BLOCK + 1)
        for ((i, s) in spans.withIndex()) {
            val from = if (i > 0 && s.from - spans[i - 1].to < rate * 1.6) spans[i - 1].to else s.from - rate * 7 / 10
            for (b in maxOf(0, from / BLOCK)..minOf(out.size - 1, (s.to + rate / 10) / BLOCK)) out[b] = true
        }
        return out
    }
    const val BLOCK = 441

    /** На сколько отсчётов [out] отстаёт от [x]: у каждого кодировщика AAC своя задержка. null — по этому звуку не понять. */
    fun lag(x: FloatArray, out: FloatArray, most: Int = 6000): Int? {
        val n = minOf(x.size, out.size - most, 88_200); if (n < 22_050) return null
        // Разность соседних отсчётов: резкое место даёт острый пик, а бас не сбивает.
        fun d(v: FloatArray, i: Int) = if (i == 0) v[0] else v[i] - v[i - 1]
        var energy = 0.0; for (i in 0 until n) energy += d(x, i) * d(x, i).toDouble()
        if (energy < 1e-4) return null
        fun score(k: Int, step: Int): Double { var s = 0.0; var i = 0; while (i < n) { s += d(x, i) * d(out, i + k).toDouble(); i += step }; return s * step }
        val rough = (0..most).sortedByDescending { score(it, 7) }.take(12)
        val best = rough.map { it to score(it, 1) }.maxByOrNull { it.second }!!
        return best.first.takeIf { best.second > energy * 0.5 }
    }
}

/** Моно PCM16 в .wav. */
internal object CardWav {
    fun write(file: java.io.File, x: FloatArray, rate: Int) {
        val b = java.nio.ByteBuffer.allocate(44 + x.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + x.size * 2).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16).put("data".toByteArray()).putInt(x.size * 2)
        for (v in x) b.putShort((v.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        file.writeBytes(b.array())
    }
}
