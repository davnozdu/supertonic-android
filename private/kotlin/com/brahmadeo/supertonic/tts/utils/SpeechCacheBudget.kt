package com.brahmadeo.supertonic.tts.utils

/** PCM is stored in Java byte arrays; leave space for synthesis and playback allocations. */
object SpeechCacheBudget {
    private const val MB = 1024L*1024L
    /** The phone's memory decides too: on a small one a large cache only brings nearer the moment the system closes the
     * reader or Skaz (64 MB is about 20 minutes of speech). */
    fun forDevice(ramBytes: Long): Int = when {
        ramBytes <= 0 -> 1024
        ramBytes < 3584*MB -> 64
        ramBytes < 5632*MB -> 96
        ramBytes < 7680*MB -> 160
        else -> 1024
    }
    @Volatile private var ram = -1L
    fun ram(context: android.content.Context?): Long {
        if (ram < 0 && context != null) ram = runCatching {
            android.app.ActivityManager.MemoryInfo().also { context.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(it) }.totalMem
        }.getOrDefault(0L)
        return ram
    }
    fun limit(requestedMb: Int, heapBytes: Long, ramBytes: Long): Long = limit(minOf(requestedMb, forDevice(ramBytes)), heapBytes)
    fun limit(requestedMb: Int, heapBytes: Long): Long {
        val reserve = (heapBytes/3).coerceIn(64*MB,128*MB)
        return minOf(requestedMb.coerceIn(64,1024)*MB,(heapBytes-reserve).coerceAtLeast(16*MB))
    }
}
