package com.brahmadeo.supertonic.tts.spatial

import java.io.InputStream
import kotlin.math.*

/** Measured, diffuse-field equalised MIT KEMAR HRIRs. Positive azimuth is right, ±180 is behind.
 * Pure streaming DSP: no Android state, no chunk-dependent resets, no added frames or artificial speech gaps. */
class BinauralBank(input: InputStream) {
    private val source: Array<Pair<FloatArray, FloatArray>>
    init {
        val bytes = input.use { it.readBytes() }
        val b = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        require(b.int == 44100 && b.int == 37 && b.int == 128 && bytes.size == 18956)
        source = Array(37) {
            val l = FloatArray(128); val r = FloatArray(128)
            for (i in 0..127) { l[i] = b.short / 32768f; r[i] = b.short / 32768f }
            l to r
        }
    }
    private val rates = java.util.concurrent.ConcurrentHashMap<Int, Array<Pair<FloatArray, FloatArray>>>()

    fun kernels(rate: Int, angle: Float): Pair<FloatArray, FloatArray> {
        require(rate in 8000..96000 && angle.isFinite())
        val bank = rates.getOrPut(rate) { Array(37) { i ->
            val (l, r) = source[i]
            val a = resample(l, rate); val b = resample(r, rate)
            // ONE gain for both ears: preserve head shadow and interaural differences. Equal-power reference.
            val energy = (a.sumOf { (it * it).toDouble() } + b.sumOf { (it * it).toDouble() }) / 2
            val gain = (0.85 / sqrt(energy.coerceAtLeast(1e-9))).toFloat()
            a.forEachIndexed { k, v -> a[k] = v * gain }; b.forEachIndexed { k, v -> b[k] = v * gain }
            a to b
        } }
        val k = bank[(abs(angle).coerceAtMost(180f) / 5f).roundToInt()]
        return if (angle < 0) k.second to k.first else k
    }

    private fun resample(x: FloatArray, rate: Int): FloatArray {
        if (rate == 44100) return x.copyOf()
        val ratio = rate / 44100.0
        val cutoff = minOf(1.0, ratio)
        return FloatArray(ceil(x.size * ratio).toInt()) { i ->
            val at = i / ratio; var sum = 0.0
            val radius = 16 / cutoff
            for (j in maxOf(0, ceil(at - radius).toInt())..minOf(x.lastIndex, floor(at + radius).toInt())) {
                val d = (at - j) * cutoff
                val sinc = if (abs(d) < 1e-9) 1.0 else sin(PI * d) / (PI * d)
                sum += x[j] * cutoff * sinc * (0.5 + 0.5 * cos(PI * d / 16))
            }
            sum.toFloat()
        }
    }
}

/** A point source; the delay and ear-specific spectral cues come from the measurements themselves. */
class BinauralPoint(private val bank: BinauralBank, private val rate: Int, angle: Float, private val maxMs: Float = 0f) {
    private fun atAngle(angle: Float) = bank.kernels(rate, angle).let { k ->
        // A diffuse bed needs only the first ~1.2 ms (ITD and the main pinna notches): a third of the work.
        val n = if (maxMs > 0f) minOf(k.first.size, (rate * maxMs / 1000f).toInt().coerceAtLeast(8)) else k.first.size
        if (n == k.first.size) k else {
            val fade = 8
            val l = k.first.copyOf(n); val r = k.second.copyOf(n)
            for (i in 0 until fade) { val g = (i + 1f) / (fade + 1); l[n - 1 - i] *= g; r[n - 1 - i] *= g }
            l to r
        }
    }
    private var kernels = atAngle(angle)
    /** Change the filters without losing the source's convolution history. */
    fun place(angle: Float) { kernels = atAngle(angle) }
    private val history = FloatArray(kernels.first.size * 2)
    private var at = 0
    var left = 0f; private set
    var right = 0f; private set
    fun push(x: Float) {
        val n = kernels.first.size
        history[at] = x; history[at + n] = x
        var l = 0f; var r = 0f
        var p = at + n
        for (i in 0 until n) { val v = history[p--]; l += v * kernels.first[i]; r += v * kernels.second[i] }
        left = l; right = r
        if (++at == n) at = 0
    }

    /** Render one speech chunk without calling across JNI per sample. Null leaves the scalar state untouched. */
    internal fun render(bytes: ByteArray, frames: Int, silent: Boolean = false): FloatArray? {
        if (frames < 64) return null
        val samples = com.brahmadeo.supertonic.tts.utils.NativeAudioDsp.binaural(bytes, frames, silent,
            history, at, kernels.first, kernels.second) ?: return null
        at = (at + frames) % kernels.first.size
        left = samples[samples.size - 2]
        right = samples.last()
        return samples
    }

}

/** Virtual 5.1 in headphones for background and music, as virtual-surround renderers do: the stereo bed is played
 * through virtual loudspeakers — front L/R at ±30° (music) or ±40° (location), a phantom centre stays between them —
 * and decorrelated surrounds at ±110°, each one a measured HRIR, all of them in the same virtual room as the voices but
 * farther away: depth moves the bed back (1.8 → 4 m), adds wall reflections and the surround field. Voices stand at
 * 1.5 m and the author is close, so the scene has three depth planes. Bass below 160 Hz bypasses everything (no
 * cancellation, full body); depth 0 is the original stereo, bit-exact. */
class BinauralBed(bank: BinauralBank, rate: Int, private val music: Boolean, depth: Int) {
    private val amount = depth.coerceIn(0, 100) / 100f
    private val front = if (music) 30f else 40f
    private val frontL = BinauralPoint(bank, rate, -front, BED_MS)
    private val frontR = BinauralPoint(bank, rate, front, BED_MS)
    private val rearL = BinauralPoint(bank, rate, -110f, BED_MS)
    private val rearR = BinauralPoint(bank, rate, 110f, BED_MS)
    private val delayL = AllPass(maxOf(1, (rate * 0.0137).toInt()), 0.55f)
    private val delayR = AllPass(maxOf(1, (rate * 0.0191).toInt()), 0.55f)
    private val roomL = VoiceRoomRender(rate, (amount * 100).toInt())
    private val roomR = VoiceRoomRender(rate, (amount * 100).toInt())
    // Surrounds: an ambience is mostly field, music keeps its frontal image.
    private val surround = (if (music) 0.35f else 0.75f) * amount
    // Measured kernels carry 0.85 of the energy; the dry share fades out as the bed moves into the room.
    private val dry = 1f - amount
    private val virtual = amount / 0.85f
    private val bassAlpha = (1.0 - exp(-2.0 * PI * 160.0 / rate)).toFloat()
    private var bassL = 0f
    private var bassR = 0f
    private var gain = 1f
    init {
        val distance = 1.2f + 1.5f * amount   // ×1.5 m: 1.8 m … 4 m
        roomL.place(-front, distance); roomR.place(front, distance)
        if (amount > 0f && calibrating.get() != true) gain = calibrated(rate, music, depth) {
            val probe = try { calibrating.set(true); BinauralBed(bank, rate, music, depth) } finally { calibrating.set(false) }
            // Level match on a fixed noise (partly correlated, like real beds); a farther bed is up to 1 dB quieter.
            val rnd = java.util.Random(7); var ein = 0.0; var eout = 0.0
            repeat(rate / 3) {
                val c = rnd.nextGaussian().toFloat(); val l = 0.1f * (0.7f * c + 0.3f * rnd.nextGaussian().toFloat())
                val r = 0.1f * (0.7f * c + 0.3f * rnd.nextGaussian().toFloat())
                probe.push(l, r); ein += l * l + r * r; eout += probe.left * probe.left + probe.right * probe.right
            }
            (sqrt(ein / eout.coerceAtLeast(1e-12)) * 10.0.pow(-amount / 20.0)).toFloat()
        }
    }
    var left = 0f; private set
    var right = 0f; private set
    fun push(l: Float, r: Float) {
        if (amount == 0f) { left = l; right = r; return }
        // Preserve the original low-frequency bed. Mixing a measured, delayed HRIR with dry bass can cancel
        // it (measurement polarity and delay are arbitrary), making a wide atmosphere sound thin.
        bassL += bassAlpha * (l - bassL); bassR += bassAlpha * (r - bassR)
        val midL = l - bassL; val midR = r - bassR
        frontL.push(midL); frontR.push(midR)
        roomL.push(midL); roomR.push(midR)
        // Surround channels: the side (difference) content plus a little of each side, decorrelated.
        val side = (midL - midR) * 0.5f
        rearL.push(delayL.push(midL * 0.5f + side)); rearR.push(delayR.push(midR * 0.5f - side))
        val vl = frontL.left + frontR.left; val vr = frontL.right + frontR.right
        val sl = rearL.left + rearR.left; val sr = rearL.right + rearR.right
        left = bassL + (midL * dry + vl * virtual + sl * surround + roomL.left + roomR.left) * gain
        right = bassR + (midR * dry + vr * virtual + sr * surround + roomL.right + roomR.right) * gain
    }
    private class AllPass(n: Int, val feedback: Float) {
        val data = FloatArray(n); var at = 0
        fun push(x: Float): Float {
            val delayed = data[at]; val y = delayed - feedback * x
            data[at] = x + feedback * y
            if (++at == data.size) at = 0
            return y
        }
    }
    private companion object {
        const val BED_MS = 1.2f
        val calibrating = ThreadLocal<Boolean>()
        val gains = java.util.concurrent.ConcurrentHashMap<String, Float>()
        fun calibrated(rate: Int, music: Boolean, depth: Int, measure: () -> Float) =
            gains.getOrPut("$rate/$music/$depth") { measure() }
    }
}

/** The virtual room around the listener for characters' voices. Without it a measured HRTF is anechoic: voices
 * tend to sit close to / inside the head. Early reflections of a 5.2 × 4.4 × 2.8 m room (image sources of four walls,
 * floor and ceiling) arrive from their own directions with interaural delay and head shadow, then a short
 * decorrelated late tail (4-line FDN, RT60 ≈ 0.4 s). The tail survives speaker changes and decays naturally.
 * Cheap on purpose: reflections use an ITD/ILD panner, only the direct sound uses the measured HRIR. */
class VoiceRoomRender(private val rate: Int, amount: Int, private val early: Float = 1f,
                      private val late: Float = 1f, decay: Float = 0.4f) {
    private val scale = amount.coerceIn(0, 100) / 50f
    private val size = Integer.highestOneBit((rate * 0.06).toInt().coerceAtLeast(64)) * 2
    private val line = FloatArray(size)
    private var at = 0
    private var wallLp = 0f
    private val wallAlpha = onePole(4500.0)
    private class Tap(val near: Float, val far: Float, val gain: Float, val farAlpha: Float, val right: Boolean) { var lp = 0f }
    private var taps: Array<Tap> = emptyArray()
    private var previousAngle = Float.NaN
    private var previousDistance = Float.NaN
    // Late tail: Hadamard FDN, mutually prime delays, damped feedback.
    private val fdnLen = doubleArrayOf(0.0297, 0.0371, 0.0411, 0.0437).let { d -> IntArray(4) { maxOf(8, (d[it] * rate).toInt()) } }
    private val fdn = Array(4) { FloatArray(fdnLen[it]) }
    private val fdnAt = IntArray(4)
    private val fdnLp = FloatArray(4)
    private val fdnGain = FloatArray(4) { 10f.pow(-3f * fdnLen[it] / rate / decay.coerceIn(0.12f, 1.4f)) }
    private val fdnAlpha = onePole(3500.0)
    private val tailGain = 0.16f * scale
    private val taps0 = FloatArray(4)
    private val taps1 = FloatArray(4)
    private var silent = Int.MAX_VALUE / 2
    var left = 0f; private set
    var right = 0f; private set
    /** True while reflections or the tail still sound (the dry author path can then stay bit-exact). */
    val ringing get() = silent < rate / 4
    private fun onePole(hz: Double) = (1.0 - exp(-2.0 * PI * hz / rate)).toFloat()

    /** [angle] in degrees (0 front, + right), [distance] relative to the stage distance (1 = 1.5 m). */
    fun place(angle: Float, distance: Float) {
        if (angle == previousAngle && distance == previousDistance) return
        previousAngle = angle; previousDistance = distance
        if (scale == 0f) { taps = emptyArray(); return }
        val d = 1.5f * distance.coerceIn(0.4f, 2f)
        val th = Math.toRadians(angle.toDouble())
        val x = d * sin(th); val y = d * cos(th)
        val a = 2.6; val b = 2.2; val ear = 1.2; val ceiling = 2.8
        // x, y, height offset, wall reflection coefficient
        val images = listOf(
            doubleArrayOf(2 * a - x, y, 0.0, 0.62), doubleArrayOf(-2 * a - x, y, 0.0, 0.62),
            doubleArrayOf(x, 2 * b - y, 0.0, 0.58), doubleArrayOf(x, -2 * b - y, 0.0, 0.58),
            doubleArrayOf(x, y, 2 * ear, 0.35), doubleArrayOf(x, y, 2 * (ceiling - ear), 0.5))
        taps = images.map { (ix, iy, dz, k) ->
            val horizontal = sqrt(ix * ix + iy * iy)
            val r = sqrt(horizontal * horizontal + dz * dz)
            val lateral = (ix / r.coerceAtLeast(1e-6)).coerceIn(-1.0, 1.0)   // sine of the lateral angle
            val delay = (r - d) / 343.0 * rate
            val itd = 0.0875 / 343.0 * (asin(abs(lateral)) + abs(lateral)) * rate
            val behind = iy < 0
            val gain = (k * d / r * scale).toFloat() * (if (behind) 0.85f else 1f)
            val shadowHz = 16000.0 - 13500.0 * abs(lateral)
            Tap(delay.toFloat().coerceAtLeast(1f), (delay + itd).toFloat().coerceAtLeast(1f),
                gain, onePole(shadowHz), lateral > 0)
        }.toTypedArray()
    }

    private fun read(delay: Float): Float {
        val i = delay.toInt(); val f = delay - i
        val m = size - 1
        val a = line[(at - i) and m]; val b = line[(at - i - 1) and m]
        return a + (b - a) * f
    }

    /** One input sample of the character's voice (0 for the author / silence). */
    fun push(x: Float) {
        wallLp += wallAlpha * (x - wallLp)
        line[at] = wallLp
        var l = 0f; var r = 0f
        for (t in taps) {
            val n = read(t.near) * t.gain
            t.lp += t.farAlpha * (read(t.far) * t.gain * 0.72f - t.lp)
            if (t.right) { r += n; l += t.lp } else { l += n; r += t.lp }
        }
        // Late tail from the early field.
        val v = taps0
        for (k in 0..3) v[k] = fdn[k][fdnAt[k]]
        val mixed = taps1
        mixed[0] = v[0] + v[1] + v[2] + v[3]; mixed[1] = v[0] - v[1] + v[2] - v[3]
        mixed[2] = v[0] + v[1] - v[2] - v[3]; mixed[3] = v[0] - v[1] - v[2] + v[3]
        val input = (l + r) * 0.5f
        for (k in 0..3) {
            fdnLp[k] += fdnAlpha * (mixed[k] * 0.5f * fdnGain[k] - fdnLp[k])
            fdn[k][fdnAt[k]] = fdnLp[k] + input * 0.5f
            if (++fdnAt[k] == fdnLen[k]) fdnAt[k] = 0
        }
        l = l * early + (v[0] - v[2]) * tailGain * late
        r = r * early + (v[1] - v[3]) * tailGain * late
        at = (at + 1) and (size - 1)
        left = l; right = r
        if (abs(x) > 1e-5f || abs(l) > 1e-5f || abs(r) > 1e-5f) silent = 0 else if (silent < Int.MAX_VALUE / 2) silent++
    }
}

/** One renderer per TTS request. A voice's history survives chunks and resets only when its place changes; the old
 * place's HRIR tail fades out instead of being cut (no click between speakers). The centred author bypasses the HRTF
 * and the room to stay close and clear; with [room] = 0 the output equals the anechoic renderer. Partial PCM16
 * samples are carried over. */
/** Turns the mono PCM of a TTS request into the headphone scene: [angle] 0 is the author (centre, dry). */
interface SpeechRenderer : AutoCloseable {
    /** [space]: the scene's space («outdoor» — open air, no room; null — an ordinary room). */
    fun feed(bytes: ByteArray, angle: Float, distance: Float = 1f, space: String? = null, elevation: Float = 0f, near: Float = 1f, who: Int = 1): ByteArray
    /** A new request on a renderer that lives across requests: a byte left by a cancelled one must not shift it. */
    fun newRequest() {}
    /** End of PCM input: return delayed direct samples, without adding a long inter-phrase pause. */
    fun finish(): ByteArray = ByteArray(0)
    override fun close() {}
}

class BinauralSpeech(private val bank: BinauralBank, private val rate: Int, room: Int = 0,
                     early: Float = 1f, late: Float = 1f) : SpeechRenderer {
    override fun newRequest() { odd = null }
    private var point: BinauralPoint? = null
    private var tail: BinauralPoint? = null
    private var tailLeft = 0
    private var lastAngle = Float.NaN
    private var lastDistance = Float.NaN
    private var odd: Byte? = null
    private var lastNear = Float.NaN
    private var farLpL = 0f; private var farLpR = 0f
    private val room = if (room > 0) VoiceRoomRender(rate, room, early, late) else null
    override fun feed(bytes: ByteArray, angle: Float, distance: Float, space: String?, elevation: Float, near: Float, who: Int): ByteArray {
        val outdoor = space == "outdoor"
        if (angle != lastAngle) {
            point?.let { tail = it; tailLeft = bank.kernels(rate, lastAngle).first.size }
            point = if (angle == 0f) null else BinauralPoint(bank, rate, angle); lastAngle = angle; lastDistance = Float.NaN
        }
        if (distance != lastDistance || near != lastNear) { if (angle != 0f) room?.place(angle, near); lastDistance = distance; lastNear = near }
        val data = odd?.let { byteArrayOf(it) + bytes } ?: bytes
        odd = if (data.size % 2 != 0) data.last() else null
        val out = ByteArray(data.size / 2 * 4)
        val p = point
        val t = tail
        val pointSamples = p?.render(data, data.size / 2)
        val tailSamples = t?.render(data, minOf(tailLeft, data.size / 2), silent = true)
        val gain = (1f / near.coerceAtLeast(0.3f)).pow(0.6f).coerceIn(0.6f, 1.4f)
        val muffle = ((near * 1.2f - 2.6f) / 1.5f).coerceIn(0f, 0.8f)
        val alpha = (1.0 - exp(-2.0 * PI * 1200.0 / rate)).toFloat()
        for (i in 0 until data.size / 2) {
            val x = ((data[2 * i].toInt() and 255) or (data[2 * i + 1].toInt() shl 8)).toShort() / 32768f
            var l: Float; var r: Float
            if (pointSamples != null) {
                l = pointSamples[i * 2]
                r = pointSamples[i * 2 + 1]
            } else if (p != null) {
                p.push(x)
                l = p.left
                r = p.right
            }
            else if (tailLeft == 0 && room?.ringing != true) {
                out[i * 4] = data[i * 2]; out[i * 4 + 1] = data[i * 2 + 1]; out[i * 4 + 2] = data[i * 2]; out[i * 4 + 3] = data[i * 2 + 1]
                continue
            } else { l = x; r = x }
            if (tailLeft > 0 && t != null) {
                if (tailSamples != null) {
                    l += tailSamples[i * 2]
                    r += tailSamples[i * 2 + 1]
                } else {
                    t.push(0f)
                    l += t.left
                    r += t.right
                }
                if (--tailLeft == 0) tail = null
            }
            if (room != null) { room.push(if (p != null && !outdoor) x else 0f); l += room.left; r += room.right }
            if (p != null) {
                farLpL += alpha * (l - farLpL); farLpR += alpha * (r - farLpR)
                l = (l + muffle * (farLpL - l)) * gain; r = (r + muffle * (farLpR - r)) * gain
            }
            pcm16(out, i * 4, l); pcm16(out, i * 4 + 2, r)
        }
        return out
    }
}

/** Transparent below −1 dBFS, smooth overload protection above it (no hard clipping). */
internal fun safeSample(value: Float): Float {
    if (!value.isFinite()) return 0f
    val a = abs(value)
    return if (a <= 0.89f) value else sign(value) * (0.89f + 0.11f * tanh((a - 0.89f) / 0.11f))
}
internal fun pcm16(bytes: ByteArray, at: Int, value: Float) {
    val s = (safeSample(value) * 32767f).roundToInt()
    bytes[at] = s.toByte(); bytes[at + 1] = (s shr 8).toByte()
}

/** Deterministic book cast order, independent of request order, prefetching or process restart. */
object StagePlaces {
    /** Front first: the most talkative pair stands clearly left and right in front (±45° — a clear side, still in
     * front, at the default width 70 %), then the sides, the rear for the minor ones. Consecutive slots always alternate sides; 14 distinct places before any repeat. */
    private val angles = floatArrayOf(-65f, 65f, -105f, 105f, -145f, 145f, -35f, 35f, -165f, 165f, -85f, 85f, -125f, 125f)
    val size get() = angles.size
    fun angle(index: Int, width: Int): Float =
        (angles[Math.floorMod(index, angles.size)] * (width.coerceIn(0, 100) / 70f).coerceAtMost(1.15f)).coerceIn(-180f, 180f)
}
