package com.brahmadeo.supertonic.tts.utils

internal object NativeBookText {
    @Volatile private var available = try {
        System.loadLibrary("supertonic_tts")
        true
    } catch (_: LinkageError) {
        false
    }

    fun prepare(text: String, spacing: Boolean): String? {
        // Per-word fingerprint normalization stays on the JVM.
        if (text.length < 96 || !available) return null
        return try {
            prepareText(text.toCharArray(), spacing)?.concatToString()
        } catch (_: LinkageError) {
            available = false
            null
        }
    }

    private external fun prepareText(text: CharArray, spacing: Boolean): CharArray?
}
