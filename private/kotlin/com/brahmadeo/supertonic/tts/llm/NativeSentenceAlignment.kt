package com.brahmadeo.supertonic.tts.llm

internal object NativeSentenceAlignment {
    private fun loadLibrary(): Boolean = try {
        System.loadLibrary("supertonic_tts")
        true
    } catch (_: LinkageError) {
        false
    }

    @Volatile private var available = loadLibrary()

    fun align(source: IntArray, target: IntArray): IntArray? {
        if (!available) return null
        return try {
            alignTokens(source, target)
        } catch (_: LinkageError) {
            available = false
            null
        }
    }

    private external fun alignTokens(source: IntArray, target: IntArray): IntArray?
}
