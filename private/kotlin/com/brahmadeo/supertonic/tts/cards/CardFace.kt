package com.brahmadeo.supertonic.tts.cards

import kotlin.math.exp
import kotlin.math.hypot

/** Где в кадре лица: разбор ответа BlazeFace (Google, Apache-2.0) и плавное слежение между кадрами. Без Android.
 * Координаты в долях квадрата, в который вписан кадр, вниз от верхнего края. */
internal object CardFace {
    const val INPUT = 128
    const val MAX = 3
    private const val BOXES = 896
    /** [points]: глаз, глаз, рот — по две координаты. [power]: 0…1, лицо появляется и уходит плавно. */
    class Face(val points: FloatArray, var tone: FloatArray = FloatArray(3), var power: Float = 1f, var missed: Int = 0) {
        val width get() = hypot(points[2] - points[0], points[3] - points[1])
    }

    private val anchors = FloatArray(BOXES * 2).also { a ->
        var n = 0
        for ((side, each) in listOf(16 to 2, 8 to 6)) for (y in 0 until side) for (x in 0 until side) repeat(each) { a[n++] = (x + 0.5f) / side; a[n++] = (y + 0.5f) / side }
    }

    fun decode(boxes: FloatArray, scores: FloatArray): List<Face> {
        val found = ArrayList<Face>()
        for (i in (0 until BOXES).filter { scores[it] > 0f }.sortedByDescending { scores[it] }) {
            if (1 / (1 + exp(-scores[i])) < 0.6f) break
            fun at(k: Int) = boxes[i * 16 + 4 + k] / INPUT + anchors[i * 2 + k % 2]
            val f = Face(floatArrayOf(at(0), at(1), at(2), at(3), at(6), at(7)))
            // Одно лицо отвечает сразу в нескольких клетках.
            if (f.width > 0.012f && found.none { hypot(it.points[4] - f.points[4], it.points[5] - f.points[5]) < it.width * 1.2f }) found += f
            if (found.size == MAX) break
        }
        return found
    }

    /** Ретушь не дрожит и не мигает: точки сглажены, потерянное на несколько кадров лицо остаётся на месте. */
    class Track {
        var faces = emptyList<Face>(); private set
        fun next(seen: List<Face>): List<Face> {
            val left = seen.toMutableList(); val out = ArrayList<Face>()
            for (old in faces) {
                val near = left.minByOrNull { hypot(it.points[4] - old.points[4], it.points[5] - old.points[5]) }?.takeIf { hypot(it.points[4] - old.points[4], it.points[5] - old.points[5]) < old.width * 1.5f }
                if (near == null) { old.missed++; if (old.missed > 8) old.power -= 0.15f; if (old.power > 0f) out += old; continue }
                left -= near
                // Быстрое движение догоняется сразу, дрожание гасится.
                val moved = (0 until 6).maxOf { kotlin.math.abs(near.points[it] - old.points[it]) } / old.width; val k = (0.35f + moved * 4).coerceAtMost(1f)
                out += Face(FloatArray(6) { old.points[it] + (near.points[it] - old.points[it]) * k }, FloatArray(3) { old.tone[it] + (near.tone[it] - old.tone[it]) * 0.08f }, minOf(1f, old.power + 0.15f))
            }
            for (f in left) if (out.size < MAX) out += Face(f.points, f.tone, if (faces.isEmpty()) 1f else 0.15f)
            faces = out; return out
        }
    }

    /** Ровный цвет щёк и носа: светлая половина кожи между глазами и ртом. [rgba] — квадрат [side]×[side], вниз от верхнего края. */
    fun tone(rgba: ByteArray, side: Int, f: Face): FloatArray {
        val p = FloatArray(6) { f.points[it] * side }; val cx = (p[0] + p[2]) / 2; val cy = (p[1] + p[3]) / 2; val d = f.width * side
        val far = hypot(p[4] - cx, p[5] - cy).coerceAtLeast(1f); val nx = (p[4] - cx) / far; val ny = (p[5] - cy) / far
        val skin = ArrayList<FloatArray>()
        for (y in (cy - d * 2).toInt().coerceAtLeast(0)..(cy + d * 2).toInt().coerceAtMost(side - 1)) for (x in (cx - d * 2).toInt().coerceAtLeast(0)..(cx + d * 2).toInt().coerceAtMost(side - 1)) {
            val v = ((x - cx) * nx + (y - cy) * ny) / d; val u = kotlin.math.abs((x - cx) * ny - (y - cy) * nx) / d
            if (u < 0.8f && v > 0.15f && v < 0.95f) { val i = (y * side + x) * 4; skin += FloatArray(3) { (rgba[i + it].toInt() and 255) / 255f } }
        }
        if (skin.isEmpty()) return floatArrayOf(0.75f, 0.6f, 0.52f)
        val bright = skin.sortedBy { it[0] * 0.299f + it[1] * 0.587f + it[2] * 0.114f }.drop(skin.size / 2)
        return FloatArray(3) { c -> bright.sumOf { it[c].toDouble() }.toFloat() / bright.size }
    }
}
