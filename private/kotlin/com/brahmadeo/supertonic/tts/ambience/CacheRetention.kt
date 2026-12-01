package com.brahmadeo.supertonic.tts.ambience

/** Plan against unique storage, deleting all cache aliases of an evicted inode together. */
internal object CacheRetention {
    data class Entry(val path: String, val storage: String, val bytes: Long, val used: Long)
    fun evict(files: List<Entry>, limit: Long): List<Entry> {
        val groups = files.groupBy { it.storage }.values
        var bytes = groups.sumOf { group -> group.maxOf { it.bytes } }
        val result = mutableListOf<Entry>()
        for (group in groups.sortedBy { it.maxOf { file -> file.used } }) {
            if (bytes <= limit.coerceAtLeast(0)) break
            result += group
            bytes -= group.maxOf { it.bytes }
        }
        return result
    }
    fun bytes(files: List<Entry>) = files.groupBy { it.storage }.values.sumOf { group -> group.maxOf { it.bytes } }
}
