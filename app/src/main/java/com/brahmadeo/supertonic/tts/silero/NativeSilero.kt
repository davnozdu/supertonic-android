package com.brahmadeo.supertonic.tts.silero

import java.io.File

/** Silero v5.6 RU on the Skaz C engine (silero_engine.h): one mmap of FP16 weights, no PyTorch/ExecuTorch. */
internal class NativeSilero(file: File, threads: Int) : AutoCloseable {
    companion object {
        const val KEY = "silero_c_engine"
        /** Weights for the RU v5.6 pack only; other packs keep PyTorch. */
        fun file(root: File) = File(root, "skaz-c/silero_f16.bin")
    }
    init {
        // Loaded on first use only: libpockettts_jni needs libonnxruntime (Shtorm's decoder) to resolve.
        System.loadLibrary("onnxruntime")
        System.loadLibrary("pockettts_jni")
    }
    private var handle = nativeOpen(file.path, threads).also { require(it != 0L) { "Silero C engine did not open" } }

    /** 48 kHz PCM; ids/types include sos/eos; durations: token index -> frames. */
    fun synthesize(ids: IntArray, types: IntArray, speaker: Int, rate: Float, durations: Map<Int, Int>): FloatArray {
        check(handle != 0L)
        val keys = durations.keys.toIntArray()
        return nativeSynthesize(handle, ids, types, speaker, rate, keys, IntArray(keys.size) { durations.getValue(keys[it]) })
            ?: error("Silero C engine failed")
    }

    override fun close() { if (handle != 0L) { nativeClose(handle); handle = 0L } }

    private external fun nativeOpen(path: String, threads: Int): Long
    private external fun nativeSynthesize(handle: Long, ids: IntArray, types: IntArray, speaker: Int, rate: Float,
        durIdx: IntArray, durVal: IntArray): FloatArray?
    private external fun nativeClose(handle: Long)
}
