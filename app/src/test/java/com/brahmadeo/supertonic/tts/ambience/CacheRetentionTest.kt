package com.brahmadeo.supertonic.tts.ambience

import org.junit.Assert.*
import org.junit.Test

class CacheRetentionTest {
    private fun f(path: String, inode: String, size: Long, use: Long) = CacheRetention.Entry(path, inode, size, use)
    @Test fun sharedStorageCountsOnceAndAllEvictedAliasesGoTogether() {
        val a = f("fs/a", "1", 60, 1); val b = f("cloud/b", "1", 60, 1)
        val c = f("leveled/c", "2", 50, 2)
        assertEquals(110L, CacheRetention.bytes(listOf(a,b,c)))
        assertEquals(listOf(a,b), CacheRetention.evict(listOf(a,b,c),100))
    }
    @Test fun recentlyUsedAliasProtectsTheSharedRecording() {
        val files = listOf(f("fs/a", "1", 60, 1), f("cloud/a", "1", 60, 9), f("leveled/b", "2", 50, 2))
        assertEquals(listOf(files[2]), CacheRetention.evict(files,100))
    }
    @Test fun exactBudgetAndEmptyCacheNeedNoRemoval() {
        assertTrue(CacheRetention.evict(emptyList(),0).isEmpty())
        assertTrue(CacheRetention.evict(listOf(f("a","1",100,1)),100).isEmpty())
    }
    @Test fun budgetUsesLongArithmeticForFiftyGigabytes() {
        val gb=1024L*1024*1024
        val files=listOf(f("a","1",30*gb,1),f("b","2",30*gb,2),f("c","3",10*gb,3))
        assertEquals(70*gb,CacheRetention.bytes(files))
        assertEquals(listOf(files[0]),CacheRetention.evict(files,50*gb))
    }
    @Test fun independentFilesWithEqualSizeAreNotMistakenForHardLinks() {
        val a=f("a","1",60,2);val b=f("b","2",60,1)
        assertEquals(120L,CacheRetention.bytes(listOf(a,b)))
        assertEquals(listOf(b),CacheRetention.evict(listOf(a,b),100))
    }
}
