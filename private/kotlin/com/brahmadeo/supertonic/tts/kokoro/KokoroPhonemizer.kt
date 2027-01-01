package com.brahmadeo.supertonic.tts.kokoro

internal object KokoroPhonemizer {
    init { System.loadLibrary("kokoro_g2p") }
    external fun initialize(dataPath: String): Boolean
    external fun phonemes(marked: String): String
    /** Piper: a line per clause, its closing mark (or «-») and IPA. [dataPath] and [voice] are taken for this call only. */
    external fun foreign(dataPath: String, voice: String, text: String): String
}
