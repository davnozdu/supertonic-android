package com.brahmadeo.supertonic.tts.books

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One compact copy of sorted signed keys, available to Rust without copying the book per lookup. */
internal class BookIndexKeys(keys: LongArray) {
    val size = keys.size
    val indices get() = 0 until size
    private val bytes = ByteBuffer.allocateDirect(Math.multiplyExact(size, Long.SIZE_BYTES))
        .order(ByteOrder.LITTLE_ENDIAN).apply { asLongBuffer().put(keys) }

    fun isEmpty() = size == 0
    fun isNotEmpty() = size != 0
    operator fun get(index: Int): Long = bytes.getLong(index * Long.SIZE_BYTES)

    fun binarySearch(key: Long): Int {
        var low = 0
        var high = size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (get(mid) < key) low = mid + 1 else high = mid
        }
        return if (low < size && get(low) == key) low else -1
    }

    fun lookup(queries: LongArray): IntArray {
        if (queries.isEmpty()) return IntArray(0)
        if (isEmpty()) return IntArray(queries.size) { -1 }
        return NativeBookIndex.lookup(bytes, queries) ?: IntArray(queries.size) { binarySearch(queries[it]) }
    }
}

internal object NativeBookIndex {
    @Volatile private var available = try {
        System.loadLibrary("supertonic_tts")
        true
    } catch (_: LinkageError) {
        false
    }

    private inline fun <T> call(block: () -> T?): T? {
        if (!available) return null
        return try { block() } catch (_: LinkageError) {
            available = false
            null
        }
    }

    fun lookup(sorted: ByteBuffer, queries: LongArray): IntArray? = call { lookupSorted(sorted, queries) }
    fun windows(text: CharArray, count: Int): LongArray? = call { hashWindows(text, count) }

    fun uniqueQuote(text: CharArray, quote: CharArray): Int? =
        call { findUniqueQuote(text, quote).takeUnless { it == -2 } }

    fun roles(matches: IntArray, offsets: IntArray, anchoredStart: Boolean): IntArray? =
        call { resolveRoles(matches, offsets, anchoredStart) }

    private external fun resolveRoles(matches: IntArray, offsets: IntArray, anchoredStart: Boolean): IntArray?

    private external fun findUniqueQuote(text: CharArray, quote: CharArray): Int

    private external fun lookupSorted(sorted: ByteBuffer, queries: LongArray): IntArray?
    private external fun hashWindows(text: CharArray, count: Int): LongArray?
}
