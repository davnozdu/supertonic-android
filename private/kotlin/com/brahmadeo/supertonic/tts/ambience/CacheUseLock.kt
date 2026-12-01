package com.brahmadeo.supertonic.tts.ambience

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException

/** App and :soundgen share preparation leases; trimming needs an exclusive lease. */
internal class CacheUseLock(private val file: File) {
    private var users = 0
    private var handle: RandomAccessFile? = null
    private var held: FileLock? = null
    @Synchronized fun acquire() {
        if (users == 0) {
            val opened = RandomAccessFile(file, "rw")
            try { held = opened.channel.lock(0L, Long.MAX_VALUE, true); handle = opened }
            catch (e: Exception) { opened.close(); throw e }
        }
        users++
    }
    @Synchronized fun release() {
        check(users > 0)
        if (--users == 0) { held?.release(); handle?.close(); held = null; handle = null }
    }
    @Synchronized fun <T> exclusive(work: () -> T): T? {
        if (users > 0) return null
        return RandomAccessFile(file, "rw").use { opened ->
            val lock = try { opened.channel.tryLock() } catch (_: OverlappingFileLockException) { null }
            lock?.use { work() }
        }
    }
}
