package com.brahmadeo.supertonic.tts.ambience

import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors

/** Files, not PCM, cross the stage boundary. A slow lookup never holds up another ready clip's encoder. */
internal class ClipRetrievalPipeline<T, R>(
    private val items: List<T>, private val lookupThreads: Int, private val encodeThreads: Int,
    private val lookup: (T) -> R, private val encode: (R) -> Unit,
    private val expand: (R) -> List<R> = { listOf(it) }
) {
    fun run() {
        if (items.isEmpty()) return
        val searches = Executors.newFixedThreadPool(lookupThreads.coerceAtLeast(1)) { r -> Thread(r, "book-lookup").apply { isDaemon = true } }
        val encoders = Executors.newFixedThreadPool(encodeThreads.coerceAtLeast(1)) { r -> Thread(r, "book-bank").apply { isDaemon = true } }
        val ready = ExecutorCompletionService<R>(searches)
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val encoded = mutableListOf<java.util.concurrent.Future<*>>()
        try {
            items.forEach { item -> ready.submit(java.util.concurrent.Callable { lookup(item) }) }
            repeat(items.size) {
                var next: java.util.concurrent.Future<R>? = null
                while (next == null) {
                    failure.get()?.let { throw it }
                    next = ready.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS)
                }
                val result = await(next)
                for (item in expand(result)) encoded += encoders.submit {
                    try { encode(item) } catch (t: Throwable) { failure.compareAndSet(null, t); throw t }
                }
            }
            encoded.forEach { await(it) }
        } finally {
            searches.shutdownNow(); encoders.shutdownNow()
        }
    }
    private fun <V> await(future: java.util.concurrent.Future<V>): V =
        try { future.get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
}
