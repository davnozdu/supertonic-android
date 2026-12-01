package com.brahmadeo.supertonic.tts.llm

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ReaderFutureWaitTest {
    @Test fun readyTextIsReturned() {
        assertEquals("готово", ReaderFutureWait.await(CompletableFuture.completedFuture("готово"), 1000) { true })
    }
    @Test fun aJumpRetiresTheWaitWithoutCancellingSharedPreparation() {
        val wanted = AtomicBoolean(true)
        val future = CompletableFuture<String>()
        val entered = java.util.concurrent.CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val waiting = worker.submit<Boolean> {
                try { ReaderFutureWait.await(future, 120_000) { entered.countDown(); wanted.get() }; false }
                catch (_: CancellationException) { true }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            wanted.set(false)
            assertTrue(waiting.get(2, TimeUnit.SECONDS))
            assertFalse(future.isCancelled)
            future.complete("доступно для перекрывающегося окна")
            assertEquals("доступно для перекрывающегося окна", future.get())
        } finally { worker.shutdownNow() }
    }
    @Test fun staleReadyTextIsRejectedToo() {
        try { ReaderFutureWait.await(CompletableFuture.completedFuture("старое"), 1000) { false }; fail() }
        catch (_: CancellationException) { }
    }
    @Test fun unavailableProviderHonoursDeadline() {
        try { ReaderFutureWait.await(CompletableFuture<String>(), 20) { true }; fail() }
        catch (_: TimeoutException) { }
    }
}
