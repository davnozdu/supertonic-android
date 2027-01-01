package com.brahmadeo.supertonic.tts.utils

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Shared delay storage for the native and JVM processors. */
internal class RoomReverb(rate: Int, size: Float, damp: Float, wet: Float, muffle: Float,
                          echoMs: Int, echoFeedback: Float, echoLevel: Float, strength: Int) {
    private val amount = strength / 100f
    private val params = floatArrayOf(size, damp, (wet * amount).coerceAtMost(0.4f),
        if (muffle > 0f) (1f - muffle * 0.85f).coerceIn(0.02f, 1f) else 0f,
        echoFeedback, echoLevel, amount)
    private val ends = IntArray(13).apply {
        val scale = rate / 44100f
        val delays = intArrayOf(1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617, 556, 441, 341, 225)
        var end = 0
        for (i in delays.indices) {
            end += (delays[i] * scale).toInt().coerceAtLeast(if (i < 8) 8 else 4)
            this[i] = end
        }
        this[12] = end + if (echoMs > 0) maxOf(1, echoMs * rate / 1000) else 0
    }
    private val storage = ByteBuffer.allocateDirect(ends.last() * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
    private val buffer = storage.asFloatBuffer()
    private val cursor = IntArray(13)
    private val signal = FloatArray(10)
    private var odd: Byte? = null

    @Synchronized fun feed(bytes: ByteArray): ByteArray {
        var data = odd?.let { byteArrayOf(it) + bytes } ?: bytes
        odd = if (data.size and 1 == 1) data.last() else null
        if (odd != null) data = data.copyOf(data.size - 1)
        if (data.size >= 512) NativeAudioDsp.reverb(data, storage, ends, cursor, signal, params)?.let { return it }
        val out = ByteArray(data.size)
        val wetMix = params[2]
        for (k in data.indices step 2) {
            val raw = ((data[k].toInt() and 255) or (data[k + 1].toInt() shl 8)).toShort() / 32768f
            val x = if (params[3] > 0f) {
                val a = params[3]
                signal[8] += a * (raw - signal[8])
                signal[9] += a * (signal[8] - signal[9])
                signal[9]
            } else raw
            var start = 0
            var wet = 0f
            for (i in 0 until 8) {
                val at = start + cursor[i]
                val y = buffer.get(at)
                signal[i] = y * (1f - params[1]) + signal[i] * params[1]
                buffer.put(at, x * 0.015f + signal[i] * params[0])
                cursor[i] = if (at + 1 == ends[i]) 0 else cursor[i] + 1
                start = ends[i]
                wet += y
            }
            for (i in 8 until 12) {
                val at = start + cursor[i]
                val b = buffer.get(at)
                buffer.put(at, wet + b * 0.5f)
                wet = -wet + b
                cursor[i] = if (at + 1 == ends[i]) 0 else cursor[i] + 1
                start = ends[i]
            }
            var value = x * (1f - wetMix) + wet * 3f * wetMix
            if (start < ends[12]) {
                val at = start + cursor[12]
                val echo = buffer.get(at)
                buffer.put(at, x + echo * params[4])
                cursor[12] = if (at + 1 == ends[12]) 0 else cursor[12] + 1
                value += echo * params[5] * amount
            }
            val sample = (value.coerceIn(-1f, 1f) * 32767f).toInt()
            out[k] = sample.toByte()
            out[k + 1] = (sample shr 8).toByte()
        }
        return out
    }
}
