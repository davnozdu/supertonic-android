package com.brahmadeo.supertonic.tts.ambience

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ClipRetrievalPipelineTest {
    @Test fun readyFileIsEncodedWhileAnotherLookupIsStillWaiting() {
        val encoded = CountDownLatch(1)
        val slowStarted = CountDownLatch(1)
        val results = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
        ClipRetrievalPipeline(listOf(0, 1), 2, 2,
            lookup = { n ->
                if (n == 0) { slowStarted.countDown(); check(encoded.await(3, TimeUnit.SECONDS)) }
                else check(slowStarted.await(3, TimeUnit.SECONDS))
                n
            }, encode = { n -> results.add(n); if (n == 1) encoded.countDown() }).run()
        assertEquals(setOf(0, 1), results)
    }
    @Test fun lookupAndEncoderOverlapWithoutRetainingPcmInTheQueue() {
        val reading = AtomicInteger(); val writing = AtomicInteger(); val overlap = AtomicInteger()
        ClipRetrievalPipeline((0..15).toList(), 2, 2, lookup = { n ->
            reading.incrementAndGet(); Thread.sleep(10); if (writing.get() > 0) overlap.incrementAndGet(); reading.decrementAndGet(); n
        }, encode = { writing.incrementAndGet(); Thread.sleep(25); if (reading.get() > 0) overlap.incrementAndGet(); writing.decrementAndGet() }).run()
        assertTrue(overlap.get() > 0)
    }
    @Test fun encoderFailureInterruptsPendingLookups() {
        val failed = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val slowStarted = CountDownLatch(1)
        try {
            ClipRetrievalPipeline(listOf(0, 1), 2, 1, lookup = { n ->
                if (n == 1) { slowStarted.countDown(); try { CountDownLatch(1).await() } finally { stopped.countDown() } }
                else check(slowStarted.await(3, TimeUnit.SECONDS)); n
            }, encode = { failed.countDown(); error("encoder failed") }).run()
            fail("failure was swallowed")
        } catch (e: IllegalStateException) { assertEquals("encoder failed", e.message) }
        assertTrue(failed.await(1, TimeUnit.SECONDS)); assertTrue(stopped.await(1, TimeUnit.SECONDS))
    }
    @Test fun pcmSlotsAreSharedAcrossDownloadConversionAndBookEncoding() {
        val current = AtomicInteger(); val peak = AtomicInteger()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        try {
            (0..15).map { pool.submit { AudioPreparationSlots.run({ false }) {
                val n = current.incrementAndGet(); peak.accumulateAndGet(n, ::maxOf)
                try { Thread.sleep(15) } finally { current.decrementAndGet() }
            } } }.forEach { it.get() }
        } finally { pool.shutdownNow() }
        assertTrue(peak.get() in 2..4)
    }
    @Test fun oneLocationLookupStillFeedsThreeParallelVariantEncoders() {
        val started = CountDownLatch(3)
        val encoded = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
        ClipRetrievalPipeline(listOf(listOf(0, 1, 2)), 1, 3, lookup = { it },
            expand = { group -> group.map { listOf(it) } }, encode = { one ->
                started.countDown(); check(started.await(3, TimeUnit.SECONDS)); encoded.add(one.single())
            }).run()
        assertEquals(setOf(0, 1, 2), encoded)
    }

}
