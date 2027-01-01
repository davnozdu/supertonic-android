package com.brahmadeo.supertonic.tts.books

/** The same normalized windows serve the sound, scene, mood and tension lookups of an utterance. */
internal class WordWindows(val words: List<String>, before: List<String>) {
    private val context = before.takeLast(ReplyIndex.WINDOW - 1)
    val noHistory = context.isEmpty()
    val firstFull = ReplyIndex.WINDOW - 1 - context.size
    val keys by lazy(LazyThreadSafetyMode.NONE) {
        val full = context + words
        val count = (words.size - firstFull).coerceAtLeast(0)
        val native = if (count >= 32) NativeBookIndex.windows(full.joinToString(" ").toCharArray(), count) else null
        native ?: LongArray(count) { start -> ReplyIndex.key(full.subList(start, start + ReplyIndex.WINDOW)) }
    }

    operator fun get(word: Int): Long = keys[word - firstFull]
}
