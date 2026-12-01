package com.brahmadeo.supertonic.tts.llm

import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.CancellationException

/** A reader can leave a chapter while its cloud request is pending. Never hold its worker until that old deadline. */
internal object ReaderFutureWait {
    fun <T> await(future: Future<T>, timeoutMs: Long, stillWanted: () -> Boolean): T {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            if (!stillWanted()) throw CancellationException("Reader left paragraph")
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw TimeoutException()
            try { return future.get(minOf(TimeUnit.MILLISECONDS.toNanos(250), remaining), TimeUnit.NANOSECONDS) }
            catch (_: TimeoutException) { }
        }
    }
}
