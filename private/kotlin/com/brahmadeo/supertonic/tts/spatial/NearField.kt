package com.brahmadeo.supertonic.tts.spatial

/**
 * «ASMR-близость»: what a sound right at the head does, which the measured heads (taken at 1–2 m) do not have.
 * Closer than [START] metres:
 *  - the far ear is shadowed by the head even at low frequencies (near-field ILD, Brungart & Rabinowitz): a low shelf
 *    on the contralateral ear, up to [CONTRA_DB] at the ear-side (±90°) and at [FULL] m;
 *  - the near ear gets the proximity warmth (a low shelf, up to [WARM_DB]) and a little «air» above 6 kHz;
 *  - the sound is a little louder ([LOUDER_DB]) — the voice is right there.
 * Stateful (biquads per ear): one instance per renderer. Interleaved stereo float in place.
 */
class NearField(private val rate: Int) {
    private val lowL = Shelf(); private val lowR = Shelf()
    private val warmL = Shelf(); private val warmR = Shelf()
    private val airL = Shelf(); private val airR = Shelf()
    private var lastNear = Float.NaN
    private var lastAngle = Float.NaN

    /** [angle] degrees (0 ahead, + right, may pass ±180), [meters] to the head. */
    fun process(y: FloatArray, n: Int, angle: Float, meters: Float) {
        val near = amount(meters)
        if (near <= 0f) { if (!lastNear.isNaN()) reset(); return }
        val s = kotlin.math.sin(Math.toRadians(angle.toDouble())).toFloat()
        val lateral = kotlin.math.abs(s)
        if (near != lastNear || angle != lastAngle) {
            lastNear = near
            lastAngle = angle
            val contra = -CONTRA_DB * lateral * near
            val warm = WARM_DB * near
            val air = AIR_DB * near
            // Right side (s > 0): the right ear is near, the left is shadowed.
            val (cL, cR) = if (s >= 0f) contra to 0f else 0f to contra
            val (wL, wR) = if (s >= 0f) warm * (1f - lateral) to warm else warm to warm * (1f - lateral)
            lowL.lowShelf(rate, 1000f, cL); lowR.lowShelf(rate, 1000f, cR)
            warmL.lowShelf(rate, 250f, wL); warmR.lowShelf(rate, 250f, wR)
            airL.highShelf(rate, 6000f, air); airR.highShelf(rate, 6000f, air)
        }
        val g = Math.pow(10.0, LOUDER_DB * near / 20.0).toFloat()
        for (i in 0 until n) {
            y[2 * i] = airL.run(warmL.run(lowL.run(y[2 * i]))) * g
            y[2 * i + 1] = airR.run(warmR.run(lowR.run(y[2 * i + 1]))) * g
        }
    }

    private fun reset() { lastNear = Float.NaN; lastAngle = Float.NaN; listOf(lowL, lowR, warmL, warmR, airL, airR).forEach { it.clear() } }

    companion object {
        const val START = 0.8f
        const val FULL = 0.2f
        const val CONTRA_DB = 10f
        const val WARM_DB = 4f
        const val AIR_DB = 2f
        const val LOUDER_DB = 3f
        /** 0 at [START] m and farther, 1 at [FULL] m and nearer. */
        fun amount(meters: Float) = ((START - meters) / (START - FULL)).coerceIn(0f, 1f)
    }

    /** RBJ shelf biquad (slope 1). */
    private class Shelf {
        private var b0 = 1f; private var b1 = 0f; private var b2 = 0f; private var a1 = 0f; private var a2 = 0f
        private var x1 = 0f; private var x2 = 0f; private var y1 = 0f; private var y2 = 0f
        fun clear() { x1 = 0f; x2 = 0f; y1 = 0f; y2 = 0f }
        fun lowShelf(rate: Int, f: Float, db: Float) = set(rate, f, db, true)
        fun highShelf(rate: Int, f: Float, db: Float) = set(rate, f, db, false)
        private fun set(rate: Int, f: Float, db: Float, low: Boolean) {
            if (kotlin.math.abs(db) < 0.01f) { b0 = 1f; b1 = 0f; b2 = 0f; a1 = 0f; a2 = 0f; return }
            val a = Math.pow(10.0, db / 40.0)
            val w = 2 * Math.PI * f.coerceAtMost(rate * 0.45f) / rate
            val cs = kotlin.math.cos(w); val sn = kotlin.math.sin(w)
            val alpha = sn / 2 * kotlin.math.sqrt(2.0)
            val sq = 2 * kotlin.math.sqrt(a) * alpha
            val (nb0, nb1, nb2, na0, na1, na2) = if (low) listOf(
                a * ((a + 1) - (a - 1) * cs + sq), 2 * a * ((a - 1) - (a + 1) * cs), a * ((a + 1) - (a - 1) * cs - sq),
                (a + 1) + (a - 1) * cs + sq, -2 * ((a - 1) + (a + 1) * cs), (a + 1) + (a - 1) * cs - sq)
            else listOf(
                a * ((a + 1) + (a - 1) * cs + sq), -2 * a * ((a - 1) + (a + 1) * cs), a * ((a + 1) + (a - 1) * cs - sq),
                (a + 1) - (a - 1) * cs + sq, 2 * ((a - 1) - (a + 1) * cs), (a + 1) - (a - 1) * cs - sq)
            b0 = (nb0 / na0).toFloat(); b1 = (nb1 / na0).toFloat(); b2 = (nb2 / na0).toFloat()
            a1 = (na1 / na0).toFloat(); a2 = (na2 / na0).toFloat()
        }
        fun run(x: Float): Float {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x; y2 = y1; y1 = y
            return y
        }
        private operator fun List<Double>.component6() = this[5]
    }
}
