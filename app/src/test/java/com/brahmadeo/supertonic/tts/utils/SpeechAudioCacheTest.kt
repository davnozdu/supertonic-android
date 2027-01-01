package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.*
import org.junit.Test

class SpeechAudioCacheTest {
    @Test fun foregroundFallbackReleasesOnlyItsOwnPrefetchedAudio() {
        val cache=SpeechAudioCache()
        cache.put("one",ByteArray(4),20,true,"request1")
        cache.put("two",ByteArray(4),20,true,"request1")
        cache.put("three",ByteArray(4),20,true,"request2")
        cache.releaseAhead("request1")
        assertEquals(4L,cache.status().aheadBytes)
        assertEquals(12L,cache.status().retainedBytes)
        assertNotNull(cache.get("one"))
    }
    @Test fun shortPhrasesUseByteBudgetBeyondOld256EntryLimit() {
        val cache=SpeechAudioCache()
        val budget=4*1024*1024L
        for(i in 1..512) cache.put("$i",ByteArray(8192),budget)
        assertEquals(512,cache.get("512")!!.entries)
        assertEquals(budget,cache.get("1")!!.retainedBytes)
        cache.put("513",ByteArray(8192),budget)
        assertNotNull(cache.get("1"));assertNull(cache.get("2"))
        assertEquals(budget,cache.status().retainedBytes)
    }
    @Test fun unplayedAheadAudioSurvivesEvictionAndConsumedAudioMakesRoom() {
        val cache=SpeechAudioCache()
        cache.put("next",ByteArray(4),8,true)
        cache.put("later",ByteArray(4),8,true)
        cache.put("tooFar",ByteArray(4),8,true)
        assertNull(cache.get("tooFar"));assertEquals(8L,cache.status().aheadBytes)
        assertNotNull(cache.get("next",consumeAhead=false));assertEquals(8L,cache.status().aheadBytes)
        assertNotNull(cache.get("next"));assertEquals(4L,cache.status().aheadBytes)
        cache.put("new",ByteArray(4),8,true)
        assertNull(cache.get("next"));assertNotNull(cache.get("later",consumeAhead=false))
        assertEquals(8L,cache.status().aheadBytes)
        cache.clear();assertEquals(0L,cache.status().aheadBytes)
    }
    @Test fun replacementDoesNotDoubleCountMemory() {
        val cache=SpeechAudioCache()
        cache.put("a",ByteArray(4),20)
        cache.put("a",ByteArray(7),20)
        assertEquals(7L,cache.get("a")!!.retainedBytes)
        assertEquals(1,cache.get("a")!!.entries)
    }
    @Test fun replacingAheadAudioUpdatesBudgetAndOwnership() {
        val cache = SpeechAudioCache()
        cache.put("x", ByteArray(4), 20, true, "old")
        cache.put("x", ByteArray(7), 20, true, "new")
        cache.releaseAhead("old")
        assertEquals(7L, cache.status().aheadBytes)
        cache.releaseAhead("new")
        assertEquals(0L, cache.status().aheadBytes)
        cache.get("x", consumeAhead = false)
        assertEquals(7L, cache.status().aheadBytes)
        cache.put("x", ByteArray(3), 20)
        assertEquals(0L, cache.status().aheadBytes)
    }

    @Test fun evictionUsesByteBudgetAndRecentAccess() {
        val cache=SpeechAudioCache()
        cache.put("a",ByteArray(4),8);cache.put("b",ByteArray(4),8)
        cache.get("a")
        cache.put("c",ByteArray(4),8)
        assertNull(cache.get("b"));assertNotNull(cache.get("a"));assertNotNull(cache.get("c"))
        assertEquals(8L,cache.get("c")!!.retainedBytes)
    }
    @Test fun oversizedAndEmptyAudioCannotDisplaceUsefulEntries() {
        val cache=SpeechAudioCache(maxEntryBytes=5)
        cache.put("a",ByteArray(4),20)
        cache.put("a",ByteArray(6),20);cache.put("b",ByteArray(0),20)
        assertEquals(4,cache.get("a")!!.pcm.size);assertNull(cache.get("b"))
        cache.put("c",ByteArray(5),4);assertNull(cache.get("c"))
    }
    @Test fun entryCountAndClearAreBounded() {
        val cache=SpeechAudioCache(maxEntries=2)
        for(i in 1..3) cache.put("$i",ByteArray(1),100)
        assertNull(cache.get("1"));assertEquals(2,cache.get("2")!!.entries)
        cache.clear();assertNull(cache.get("2"))
        cache.put("new",ByteArray(1),100);assertEquals(1L,cache.get("new")!!.retainedBytes)
    }

    @Test fun heardAudioIsKeptForAFewMinutesOnlyAndTheAudioAheadStays() {
        val cache = SpeechAudioCache()
        cache.put("next", ByteArray(50), 1000, preparedAhead = true, playedLimitBytes = 30)
        repeat(10) { cache.put("heard$it", ByteArray(10), 1000, playedLimitBytes = 30) }
        val status = cache.status()
        assertEquals(80L, status.retainedBytes)
        assertEquals(50L, status.aheadBytes)
        assertNotNull(cache.get("heard9", consumeAhead = false))
        assertNull(cache.get("heard0"))
    }

    @Test fun leavingTheWindowIsNoMemoryShortage() {
        assertEquals(MemoryPressure.NONE, MemoryPressure.of(20))   // TRIM_MEMORY_UI_HIDDEN
        assertEquals(MemoryPressure.LIGHT, MemoryPressure.of(5))
        assertEquals(MemoryPressure.HEAVY, MemoryPressure.of(10))
        assertEquals(MemoryPressure.HEAVY, MemoryPressure.of(15))
        assertEquals(MemoryPressure.HEAVY, MemoryPressure.of(40))
        assertEquals(MemoryPressure.HEAVY, MemoryPressure.of(80))
    }
}
