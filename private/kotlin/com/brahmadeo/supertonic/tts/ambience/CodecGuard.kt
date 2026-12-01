package com.brahmadeo.supertonic.tts.ambience

import android.util.Log
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Работа с MediaCodec под сторожем. Платформенный кодек может зависнуть внутри нативного вызова
 * (11 ноября, «Идиот»: dequeueInputBuffer AAC-кодировщика не вернулся 15 часов, хотя таймаут ему 10 мс), и
 * никакой таймаут в нашем цикле это не ловит. Поэтому операция идёт в своём потоке, а вызывающий ждёт не дольше
 * [timeoutMs]: зависший кодек роняет один клип, а не всю подготовку книги. Его поток остаётся висеть (вызов не
 * прервать), поэтому после [MAX_HANGS] зависаний подряд следующие операции сразу отказывают на [COOLDOWN_MS] —
 * не копим зависшие потоки и не ждём по минуте на каждый клип.
 */
object CodecGuard {
    class Hung(name: String) : IllegalStateException("Кодек завис: $name")

    private const val MAX_HANGS = 2
    private const val COOLDOWN_MS = 10 * 60_000L
    @Volatile private var hangs = 0
    @Volatile private var blockedUntil = 0L

    /** Для тестов: забыть прошлые зависания. */
    internal fun reset() { hangs = 0; blockedUntil = 0L }

    fun <T> run(name: String, timeoutMs: Long, block: () -> T): T {
        if (System.currentTimeMillis() < blockedUntil) throw Hung("$name (кодеки недавно зависали)")
        val task = FutureTask(block)
        Thread(task, "codec-$name").apply { isDaemon = true }.start()
        try {
            val result = task.get(timeoutMs, TimeUnit.MILLISECONDS)
            hangs = 0
            return result
        } catch (e: TimeoutException) {
            task.cancel(true)
            if (++hangs >= MAX_HANGS) blockedUntil = System.currentTimeMillis() + COOLDOWN_MS
            runCatching { Log.w("Ambience", "codec hung: $name after $timeoutMs ms (in a row: $hangs)") }
            throw Hung(name)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (e: InterruptedException) {
            task.cancel(true); throw e
        }
    }
}
