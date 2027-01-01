package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/** Optional clean-up of the synthesized speech, each filter with its own switch in «Обработка звука».
 * All of them are a few operations per sample (a minute of audio in ~25 ms on a desktop JVM, a fraction of a percent
 * of the synthesis work), streaming, with a 5 ms delay:
 * edge fades (clicks where a phrase starts or ends off zero), a 70 Hz high-pass (hum, DC offset), a soft limiter
 * instead of hard clipping, and a pause gate that lowers hiss between words (off by default: it can soften quiet
 * word endings). */
object SpeechFilters {
    const val FADE = "filter_edge_fade"
    const val HIGH_PASS = "filter_high_pass"
    const val LIMITER = "filter_soft_limiter"
    const val GATE = "filter_pause_gate"
    val keys = setOf(FADE, HIGH_PASS, LIMITER, GATE)
    private val defaults = mapOf(FADE to true, HIGH_PASS to true, LIMITER to true, GATE to false)
    fun enabled(ctx: Context, key: String) = ctx.applicationContext.getSharedPreferences("SupertonicPrefs", 0).getBoolean(key, defaults.getValue(key))

    /** Read by [SpeechLoudness.pcm], where the float samples are still unclipped; refreshed per request. */
    @Volatile var softLimit = true

    /** The stream stage for one request at the output [rate], or null when its filters are all off. */
    fun stream(ctx: Context, rate: Int): Stream? {
        softLimit = enabled(ctx, LIMITER)
        val fade = enabled(ctx, FADE); val highPass = enabled(ctx, HIGH_PASS); val gate = enabled(ctx, GATE)
        return if (fade || highPass || gate) Stream(rate, fade, highPass, gate) else null
    }

    /** Soft knee above 0.8 of full scale towards the 0.98 ceiling; slope 1 at the knee, so quieter samples are exact. */
    fun limit(x: Float): Float {
        val a = abs(x)
        if (a <= KNEE) return x
        val y = KNEE + (CEILING - KNEE) * tanh((a - KNEE) / (CEILING - KNEE))
        return if (x < 0) -y else y
    }
    private const val KNEE = .8f
    private const val CEILING = .98f

    /** Mono PCM16. Every input sample comes out exactly once: [feed] holds back the last 5 ms, [finish] releases them. */
    class Stream(rate: Int, private val fade: Boolean, private val highPass: Boolean, private val gate: Boolean) {
        private val delay = IntArray(maxOf(1, rate / 200))   // 5 ms: fade-out length and the gate's look-ahead
        // The JVM fallback and Rust share this state, so chunk size can vary during a stream.
        private val cursor = LongArray(3)
        private val signal = doubleArrayOf(0.0, 0.0, 0.0, 0.0, 0.0, 1.0)
        private var held: Int
            get() = cursor[0].toInt()
            set(value) { cursor[0] = value.toLong() }
        private var head: Int
            get() = cursor[1].toInt()
            set(value) { cursor[1] = value.toLong() }
        private var emitted: Long
            get() = cursor[2]
            set(value) { cursor[2] = value }
        private val flags = (if (fade) 1 else 0) or (if (highPass) 2 else 0) or (if (gate) 4 else 0)
        private val coefficients: DoubleArray
        // Butterworth high-pass, 70 Hz (RBJ biquad, direct form I).
        private val b0: Double; private val b1: Double; private val b2: Double; private val a1: Double; private val a2: Double
        // Pause gate: peak envelope, -15 dB below -48 dBFS, opens in 2 ms (with the look-ahead), closes in 80 ms.
        private val envelopeRelease = exp(-1.0 / (rate * .08))
        private val gainOpen = exp(-1.0 / (rate * .002))
        private val gainClose = exp(-1.0 / (rate * .08))
        init {
            val w = 2 * PI * 70.0 / rate
            val alpha = sin(w) / (2 * sqrt(.5))
            val a0 = 1 + alpha
            b0 = (1 + cos(w)) / 2 / a0; b1 = -(1 + cos(w)) / a0; b2 = b0
            a1 = -2 * cos(w) / a0; a2 = (1 - alpha) / a0
            coefficients = doubleArrayOf(b0, b1, b2, a1, a2, envelopeRelease, gainOpen, gainClose)
        }

        fun feed(bytes: ByteArray): ByteArray {
            require(bytes.size % 2 == 0)
            if (bytes.size >= 512) {
                NativeAudioDsp.clean(bytes, delay, cursor, signal, coefficients, flags, finish = false)?.let { return it }
            }
            val queued = (delay.size - held).coerceAtMost(bytes.size / 2)
            val out = ByteArray(bytes.size - queued * 2)
            var position = 0
            for (i in 0 until bytes.size / 2) {
                var x = ((bytes[i * 2].toInt() and 255) or (bytes[i * 2 + 1].toInt() shl 8)).toShort().toDouble()
                if (highPass) {
                    val y = b0 * x + b1 * signal[0] + b2 * signal[1] - a1 * signal[2] - a2 * signal[3]
                    signal[1] = signal[0]
                    signal[0] = x
                    signal[3] = signal[2]
                    signal[2] = y
                    x = y
                }
                if (gate) {
                    val a = abs(x)
                    val envelope = signal[4]
                    signal[4] = if (a > envelope) a else a + (envelope - a) * envelopeRelease
                }
                val sample = x.toInt().coerceIn(-32768, 32767)
                if (held < delay.size) {
                    delay[(head + held) % delay.size] = sample
                    held++
                    continue
                }
                write(out, position, delay[head], 1.0)
                position += 2
                delay[head] = sample
                head++
                if (head == delay.size) head = 0
            }
            return out
        }

        fun finish(): ByteArray {
            if (held > 0) {
                NativeAudioDsp.clean(ByteArray(0), delay, cursor, signal, coefficients, flags, finish = true)?.let { return it }
            }
            val out = ByteArray(held * 2)
            val n = held
            for (i in 0 until n) {
                write(out, i * 2, delay[head], if (fade) (n - i).toDouble() / (n + 1) else 1.0)
                head = (head + 1) % delay.size
            }
            held = 0
            return out
        }

        private fun write(out: ByteArray, offset: Int, sample: Int, tail: Double) {
            var g = tail
            if (fade && emitted < delay.size) g *= (emitted + 1).toDouble() / (delay.size + 1)
            if (gate) {
                val target = if (signal[4] >= GATE_THRESHOLD) 1.0 else GATE_FLOOR
                val gain = signal[5]
                val next = target + (gain - target) * if (target > gain) gainOpen else gainClose
                signal[5] = next
                g *= next
            }
            emitted++
            val v = Math.round(sample * g).toInt().coerceIn(-32768, 32767)
            out[offset] = v.toByte()
            out[offset + 1] = (v shr 8).toByte()
        }
        private companion object {
            const val GATE_THRESHOLD = 32768 * .004   // -48 dBFS
            const val GATE_FLOOR = .18                // -15 dB
        }
    }
}
