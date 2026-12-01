package com.brahmadeo.supertonic.tts.llm

import android.content.Context
import android.os.Build
import java.io.File

/** Gemma 4 E2B Q4_0 on the Hexagon NPU via llama.cpp ggml-hexagon (cpp/gemma_npu). Experimental local engine,
 * an alternative to LiteRT GPU; never both. The DSP loads its skel from the app's native library directory,
 * so ADSP_LIBRARY_PATH must be set before libggml is loaded. */
internal object GemmaHexagon {
    private var loaded = false
    fun supported(ctx: Context) = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" &&
        File(ctx.applicationInfo.nativeLibraryDir, "libgemma_npu.so").isFile

    @Synchronized private fun library(ctx: Context) {
        if (loaded) return
        val dir = ctx.applicationInfo.nativeLibraryDir
        android.system.Os.setenv("ADSP_LIBRARY_PATH", "$dir;/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/dsp", true)
        System.loadLibrary("gemma_npu")
        loaded = true
    }

    /** In-process llama.cpp model. Used only inside GemmaNpuService's own process (see [GemmaNpuClient]). */
    class Model internal constructor(initialHandle: Long) : AutoCloseable {
        private val handle = java.util.concurrent.atomic.AtomicLong(initialHandle)
        /** Greedy completion of an already templated prompt; throws on cancel, context overflow or NPU errors.
         * [slot]: KV sequence of this prompt kind (0 text, 1 roles), each keeps its own instruction prefix cached. */
        fun generate(prompt: String, maxTokens: Int, slot: Int = 0): String {
            val h = handle.get()
            if (h == 0L) throw IllegalStateException("Gemma NPU закрыта")
            return String(nativeGenerate(h, prompt, maxTokens, slot) ?: ByteArray(0), Charsets.UTF_8)
        }
        fun cancel() { val h = handle.get(); if (h != 0L) nativeCancel(h) }
        fun stats(): String { val h = handle.get(); return if (h != 0L) nativeStats(h) else "" }
        override fun close() { val h = handle.getAndSet(0L); if (h != 0L) nativeFree(h) }
    }

    fun load(ctx: Context, model: File, contextTokens: Int = 4096, threads: Int = 2): Model {
        library(ctx)
        return Model(nativeLoad(model.absolutePath, contextTokens, threads, "HTP0"))
    }

    /** Gemma 4 chat format (verified byte-exact by the model's authors); instructions go into the user turn. */
    fun prompt(system: String, user: String) = "<|turn>user\n$system\n\n$user<turn|>\n<|turn>model\n"

    @JvmStatic private external fun nativeLoad(model: String, contextTokens: Int, threads: Int, device: String): Long
    @JvmStatic private external fun nativeGenerate(handle: Long, prompt: String, maxTokens: Int, slot: Int): ByteArray?
    @JvmStatic private external fun nativeCancel(handle: Long)
    @JvmStatic private external fun nativeStats(handle: Long): String
    @JvmStatic private external fun nativeFree(handle: Long)
}
