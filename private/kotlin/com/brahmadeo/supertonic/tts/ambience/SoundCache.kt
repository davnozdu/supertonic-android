package com.brahmadeo.supertonic.tts.ambience

import android.content.Context
import android.system.Os
import android.util.Log
import java.io.File

/** One physical disk budget; books/models are outside it. Shared leases also protect :soundgen queues. */
object SoundCache {
    const val LIMIT_GB = "sound_cache_limit_gb"
    const val DEFAULT_GB = 10
    private const val GIB = 1024L * 1024 * 1024
    private val dirs = listOf("freesound-bank", "cloud-bank", "ambience-leveled")
    private var guard: CacheUseLock? = null
    @Synchronized private fun guard(context: Context) = guard ?: CacheUseLock(
        File(context.filesDir, "sound-cache-use.lock")).also { guard = it }
    private fun limitFile(context: Context) = File(context.filesDir, "sound-cache-limit.txt")
    fun limitGb(context: Context) = (runCatching { limitFile(context).readText().trim().toInt() }.getOrNull()
        ?: context.getSharedPreferences("SupertonicPrefs", 0).getInt(LIMIT_GB, DEFAULT_GB)).coerceIn(1, 50)
    fun touch(context: Context, file: File) {
        val path = runCatching { file.relativeTo(context.filesDir).path }.getOrNull() ?: return
        if (path.substringBefore('/') in dirs || path.startsWith("sound-cache/blobs/"))
            runCatching { AudioCacheStore.touch(context, path) }
    }
    private fun scan(context: Context): List<CacheRetention.Entry> {
        val usage = AudioCacheStore.lastUses(context)
        val files = dirs.flatMap { File(context.filesDir, it).listFiles()?.toList().orEmpty() } +
            AudioCacheStore.blobs(context).listFiles().orEmpty()
        return files.filter { it.isFile && it.extension == "m4a" }.map { file ->
            val path = file.relativeTo(context.filesDir).path
            val storage = runCatching { Os.stat(file.path).let { "${it.st_dev}:${it.st_ino}" } }.getOrDefault(path)
            CacheRetention.Entry(path, storage, file.length(), usage[path] ?: file.lastModified())
        }
    }
    fun bytes(context: Context) = CacheRetention.bytes(scan(context))
    fun <T> using(context: Context, work: () -> T): T {
        val lease = guard(context); lease.acquire()
        try { return work() }
        finally { lease.release(); enforce(context) }
    }
    fun enforce(context: Context) {
        try { guard(context).exclusive {
            AudioCacheStore.consolidate(context)
            val removed = CacheRetention.evict(scan(context), limitGb(context) * GIB)
            val deleted = removed.count { File(context.filesDir, it.path).delete() }
            Log.i("SoundCache", "limitGiB=${limitGb(context)} evictedPaths=$deleted bytes=${bytes(context)}")
        } } catch (e: Exception) { Log.w("SoundCache", "retention: ${e.javaClass.simpleName}") }
    }
    fun setLimit(context: Context, gb: Int) {
        val value = gb.coerceIn(1, 50)
        val part = File(context.filesDir, "sound-cache-limit.txt.part")
        part.writeText(value.toString()); check(part.renameTo(limitFile(context)))
        context.getSharedPreferences("SupertonicPrefs", 0).edit().putInt(LIMIT_GB, value).apply()
        enforce(context)
    }
    fun clear(context: Context): Boolean = guard(context).exclusive {
        scan(context).forEach { File(context.filesDir, it.path).delete() }
        true
    } ?: false
}
