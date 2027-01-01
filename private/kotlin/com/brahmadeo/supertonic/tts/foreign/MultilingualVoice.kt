package com.brahmadeo.supertonic.tts.foreign

/** Voices for readers that set a voice explicitly (Readest, KOReader's audiobook plugin): they list the voices of the
 * book's language and pick one (Readest takes the first by name). Advertised under Russian for every Russian model,
 * with or without other languages: "Skaz…" sorts before "ru-supertonic-…", «Мультиголос» before «Один голос».
 * - [NAME] reads like a reader that only sets the language (Moon+): the voice chosen in Skaz, the book's and the
 *   characters' voices; other languages connected in «Мультиязычная озвучка» through their engines.
 * - [SINGLE] the voice chosen in Skaz alone, no role voices, for readers whose user wants one narrator.
 * [LEGACY] is the name of 5.0.4-beta14…5.0.5-beta1, still accepted as [NAME]. */
object MultilingualVoice {
    const val NAME = "Skaz Мультиголос"
    const val SINGLE = "Skaz Один голос"
    const val LEGACY = "Skaz Мультиязычный"
    fun matches(voiceName: String?) = voiceName == NAME || voiceName == SINGLE || voiceName == LEGACY
    /** Голос, записанный самим человеком («ru-supertonic-my_…»), просят ради него самого: он читает всё один. */
    fun single(voiceName: String?) = voiceName == SINGLE || voiceName?.contains("-supertonic-my_") == true
}
