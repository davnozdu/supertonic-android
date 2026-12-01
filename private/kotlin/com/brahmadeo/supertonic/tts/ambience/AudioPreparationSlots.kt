package com.brahmadeo.supertonic.tts.ambience

import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** Retrieval and book encoding overlap, but at most four recordings hold decoded PCM at once. */
internal object AudioPreparationSlots {
    private val slots = Semaphore(4, true)
    fun <T> run(cancelled: () -> Boolean, work: () -> T): T {
        while (!slots.tryAcquire(200, TimeUnit.MILLISECONDS)) {
            if (cancelled()) throw InterruptedException("cancelled")
        }
        try {
            if (cancelled()) throw InterruptedException("cancelled")
            return work()
        } finally { slots.release() }
    }
}
