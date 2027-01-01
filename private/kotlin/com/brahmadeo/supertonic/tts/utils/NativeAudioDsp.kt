package com.brahmadeo.supertonic.tts.utils

internal object NativeAudioDsp {
    @Volatile private var available = try {
        System.loadLibrary("supertonic_tts")
        true
    } catch (_: LinkageError) {
        false
    }

    fun clean(bytes: ByteArray, delay: IntArray, cursor: LongArray, signal: DoubleArray,
              coefficients: DoubleArray, flags: Int, finish: Boolean): ByteArray? =
        withNative { cleanPcm16(bytes, delay, cursor, signal, coefficients, flags, finish) }

    fun interpolate(bytes: ByteArray, history: IntArray, start: Long, emitted: Long, until: Long,
                    source: Int, target: Int): ByteArray? =
        withNative { interpolatePcm16(bytes, history, start, emitted, until, source, target) }

    private inline fun <T> withNative(call: () -> T?): T? {
        if (!available) return null
        return try {
            call()
        } catch (_: LinkageError) {
            available = false
            null
        }
    }

    private external fun cleanPcm16(bytes: ByteArray, delay: IntArray, cursor: LongArray, signal: DoubleArray,
                                    coefficients: DoubleArray, flags: Int, finish: Boolean): ByteArray?

    private external fun interpolatePcm16(bytes: ByteArray, history: IntArray, start: Long, emitted: Long, until: Long,
                                          source: Int, target: Int): ByteArray?

    fun filter(history: ShortArray, input: ByteArray, taps: DoubleArray, skip: Int): ByteArray? =
        withNative { filterPcm16(history, input, taps, skip) }

    fun stretch(input: FloatArray, rate: Float, window: FloatArray, tolerance: Int): FloatArray? =
        withNative { stretchFloats(input, rate, window, tolerance) }

    fun quantize(input: FloatArray, scale: Float, soft: Boolean): ByteArray? =
        withNative { quantizeFloats(input, scale, soft) }

    fun loudness(input: FloatArray, threshold: Float, energy: Double = 0.0, count: Long = 0): DoubleArray? =
        withNative { loudnessStats(input, threshold, energy, count) }

    private external fun loudnessStats(input: FloatArray, threshold: Float, energy: Double, count: Long): DoubleArray?

    fun reverb(input: ByteArray, ring: java.nio.ByteBuffer, ends: IntArray, cursor: IntArray,
               signal: FloatArray, parameters: FloatArray): ByteArray? =
        withNative { reverbPcm16(input, ring, ends, cursor, signal, parameters) }

    private external fun reverbPcm16(input: ByteArray, ring: java.nio.ByteBuffer, ends: IntArray, cursor: IntArray,
                                      signal: FloatArray, parameters: FloatArray): ByteArray?

    fun stereo(input: ByteArray, left: Float, right: Float): ByteArray? =
        withNative { stereoPcm16(input, left, right) }

    fun binaural(input: ByteArray, frames: Int, silent: Boolean, history: FloatArray, at: Int,
                 left: FloatArray, right: FloatArray): FloatArray? =
        withNative { binauralPcm16(input, frames, silent, history, at, left, right) }

    private external fun stereoPcm16(input: ByteArray, left: Float, right: Float): ByteArray?

    private external fun binauralPcm16(input: ByteArray, frames: Int, silent: Boolean, history: FloatArray,
                                      at: Int, left: FloatArray, right: FloatArray): FloatArray?

    fun trailingSilence(input: ByteArray, limit: Int): Int? =
        withNative { countTrailingSilence(input, limit).takeIf { it >= 0 } }

    fun speechDuration(input: ByteArray, frameSamples: Int): Long? =
        withNative { measureSpeechDuration(input, frameSamples).takeIf { it >= 0 } }

    private external fun countTrailingSilence(input: ByteArray, limit: Int): Int

    private external fun measureSpeechDuration(input: ByteArray, frameSamples: Int): Long

    private external fun quantizeFloats(input: FloatArray, scale: Float, soft: Boolean): ByteArray?

    private external fun stretchFloats(input: FloatArray, rate: Float, window: FloatArray, tolerance: Int): FloatArray?

    private external fun filterPcm16(history: ShortArray, input: ByteArray, taps: DoubleArray, skip: Int): ByteArray?
}
