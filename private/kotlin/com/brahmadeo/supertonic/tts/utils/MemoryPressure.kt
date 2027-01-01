package com.brahmadeo.supertonic.tts.utils

import android.content.ComponentCallbacks2

/** What a system memory notice asks for. TRIM_MEMORY_UI_HIDDEN (20) is no shortage: it only says that Skaz's window was
 * left, usually to go back to the reader. Its number lies above RUNNING_LOW, and a plain comparison threw away the audio
 * made ahead and the resident models in the middle of a book. */
enum class MemoryPressure { NONE, LIGHT, HEAVY;
    companion object {
        @Suppress("DEPRECATION")
        fun of(level: Int): MemoryPressure = when {
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> NONE
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> HEAVY
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> LIGHT
            else -> NONE
        }
    }
}
