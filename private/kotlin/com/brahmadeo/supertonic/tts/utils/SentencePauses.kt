package com.brahmadeo.supertonic.tts.utils

import android.content.SharedPreferences

/** The shared punctuation switch and duration for Shtorm and Kokoro; natural model silence is retained.
 * The pause no longer follows the tension of the phrase that is SOUNDING (synthesis runs ahead of playback and the
 * pause is cached with the audio, so a calm phrase got the pause of a tense one). The pace of a scene is
 * [com.brahmadeo.supertonic.tts.ambience.ScenePacing], decided by the phrase itself. */
object SentencePauses {
    fun milliseconds(prefs: SharedPreferences): Int {
        if (!prefs.getBoolean("tera_punctuation_pauses", true)) return 0
        return prefs.getInt("tera_sentence_pause_ms", 420).coerceIn(0, 900)
    }
}
