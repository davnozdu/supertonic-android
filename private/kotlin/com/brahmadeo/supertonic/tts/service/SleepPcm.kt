package com.brahmadeo.supertonic.tts.service

/**
 * Sleep gain and the warm «Домашний уют» filter for one stream of little-endian 16-bit PCM. The filter keeps its state
 * between blocks (one request reaches the reader in many) and separately for each interleaved channel: a state shared by
 * the channels leaked the left side into the right, and a fresh one per block clicked at every joint.
 */
class SleepPcm {
    private val previous = FloatArray(2)
    private var primed = 0

    /** [length] bytes of [data] from [offset], shaped into a new array; null when nothing has to change (daytime). */
    fun process(data: ByteArray, gain: Float, cozy: Boolean, channels: Int, offset: Int = 0, length: Int = data.size - offset): ByteArray? {
        if (!cozy) primed = 0
        if ((gain >= 0.999f && !cozy) || length < 2) return null
        val g = gain.coerceIn(0f, 1f)
        val lanes = channels.coerceIn(1, 2)
        if (primed != lanes) primed = 0
        val out = ByteArray(length)
        var i = 0
        var lane = 0
        while (i + 1 < length) {
            val raw = ((data[offset + i].toInt() and 0xFF) or (data[offset + i + 1].toInt() shl 8)).toShort().toFloat()
            var shaped = raw
            if (cozy) {
                // The first frame of a stream starts the filter at its own level, not at zero.
                if (primed == 0) previous[lane] = raw
                // alpha = 0.68: a soft roll-off that takes the edge off «с/ш/щ/ц» and keeps the speech clear.
                shaped = previous[lane] + SMOOTHING * (raw - previous[lane])
                previous[lane] = shaped
            }
            val scaled = (shaped * g).toInt().coerceIn(-32768, 32767)
            out[i] = scaled.toByte()
            out[i + 1] = (scaled shr 8).toByte()
            i += 2
            if (++lane == lanes) { lane = 0; if (cozy) primed = lanes }
        }
        return out
    }

    private companion object { const val SMOOTHING = 0.68f }
}
