package com.brahmadeo.supertonic.tts.books

import org.junit.Assert.assertEquals
import org.junit.Test

class WordWindowsTest {
    @Test fun sharedWindowKeysKeepTheExistingFingerprint() {
        val history = ReplyIndex.words("Вот длинная исходная фраза")
        val words = ReplyIndex.words("И всё, наконец, затихло. Ча́сы пробили два.")
        for (size in 0..history.size) {
            val before = history.takeLast(size)
            val actual = WordWindows(words, before)
            val expected = (before.takeLast(3) + words).windowed(4).map {
                BookFingerprint.hash(it.joinToString(" "))
            }
            assertEquals(expected, (actual.firstFull until words.size).map { actual[it] })
        }
    }

    @Test fun longWindowsAndSignedLookupUseTheSamePackedKeys() {
        val words = List(48) { "слово$it" }
        val wanted = words.windowed(4).map { BookFingerprint.hash(it.joinToString(" ")) }
        val windows = WordWindows(words, emptyList())
        assertEquals(wanted, windows.keys.toList())
        val sorted = wanted.sorted()
        val queries = longArrayOf(wanted[3], Long.MIN_VALUE, wanted.last(), wanted[3])
        assertEquals(listOf(sorted.indexOf(wanted[3]), -1, sorted.indexOf(wanted.last()), sorted.indexOf(wanted[3])),
            BookIndexKeys(sorted.toLongArray()).lookup(queries).toList())
        assertEquals(47, EventIndex.anchorStart(words, listOf("слово47")))
        assertEquals(null, EventIndex.anchorStart(words + "слово47", listOf("слово47")))
    }

    @Test fun headingBeatUsesTheUtteranceWithoutItsPreviousWords() {
        val text = "Зазвенело стекло и тишина исчезла."
        val index = TensionIndex.Companion.Builder().apply { add(text, 2, 1) }.build()
        val before = ReplyIndex.words("Это было перед началом")
        val windows = WordWindows(ReplyIndex.words(text), before)
        assertEquals(1, index.beat(windows))
        assertEquals(index.find(text, before), index.find(windows))
    }
}
