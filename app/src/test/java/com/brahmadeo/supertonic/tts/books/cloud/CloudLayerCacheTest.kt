package com.brahmadeo.supertonic.tts.books.cloud

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CloudLayerCacheTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun deletionRenewsTheVerifiedPackageForSevenDays() {
        var clock = 1_800_000_000_000L
        val cache = CloudLayerCache(folder.root) { clock }
        val book = "1".repeat(64)
        val local = "2".repeat(64)
        val data = ByteArray(24) { it.toByte() }
        cache.save(book, local, mapOf("text" to data))
        clock += CloudLayerCache.LIFETIME_MS - 1000
        assertArrayEquals(data, cache.load(book)?.get("text"))
        cache.retainAfterRemoval(local)
        clock += CloudLayerCache.LIFETIME_MS - 1000
        assertArrayEquals(data, cache.load(book)?.get("text"))
        clock += 1000
        assertNull(cache.load(book))
        assertFalse(File(folder.root, "$book.pack").exists())
    }

    @Test fun corruptedPackageIsNeverReturned() {
        val cache = CloudLayerCache(folder.root)
        val key = "a".repeat(64)
        cache.save(key, "b".repeat(64), mapOf("smart" to ByteArray(32)))
        val file = File(folder.root, "$key.pack")
        val bytes = file.readBytes().also { it[it.lastIndex] = 1 }
        file.writeBytes(bytes)
        assertNull(cache.load(key))
    }

    @Test fun missingBookExpiresInTwoHoursAndIsClearedByADownload() {
        var clock = 1_800_000_000_000L
        val cache = CloudLayerCache(folder.root) { clock }
        val key = "a".repeat(64)
        val other = "c".repeat(64)
        cache.rememberMissing(key)
        assertTrue(cache.recentlyMissing(key))
        assertFalse(cache.recentlyMissing(other))
        clock += CloudLayerCache.MISS_MS
        assertFalse(cache.recentlyMissing(key))
        cache.rememberMissing(key)
        cache.save(key, "b".repeat(64), mapOf("smart" to ByteArray(32)))
        assertFalse(cache.recentlyMissing(key))
        assertNotNull(cache.load(key))
    }
}
