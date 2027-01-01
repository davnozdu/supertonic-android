package com.brahmadeo.supertonic.tts.utils

/** PCM ownership is independent of inference. Byte budget drives eviction;
 * a high metadata safeguard must not cap a 256 MB short-phrase cache at ~20 MB. */
internal class SpeechAudioCache(private val maxEntries: Int = 16_384, private val maxEntryBytes: Int = 16*1024*1024) {
    data class Hit(val pcm: ByteArray, val entries: Int, val retainedBytes: Long)
    data class Status(val entries: Int, val retainedBytes: Long, val aheadBytes: Long)
    private val entries=LinkedHashMap<String,ByteArray>(32,.75f,true)
    private val ahead = HashMap<String, Int>()
    private val owners = HashMap<String, String>()
    private var retainedBytes=0L
    private var aheadBytes=0L

    private fun markAhead(key: String, size: Int, owner: String?) {
        aheadBytes += size - (ahead.put(key, size) ?: 0)
        if (owner != null) owners[key] = owner
    }

    private fun unmarkAhead(key: String) {
        aheadBytes -= ahead.remove(key) ?: 0
        owners.remove(key)
    }

    @Synchronized fun get(key: String, consumeAhead: Boolean = true, aheadOwner: String? = null): Hit? = entries[key]?.let {
        if (consumeAhead) unmarkAhead(key)
        else markAhead(key, it.size, aheadOwner)
        Hit(it,entries.size,retainedBytes)
    }
    @Synchronized fun status() = Status(entries.size, retainedBytes, aheadBytes)
    @Synchronized fun releaseAhead(owner: String) {
        val iterator = owners.entries.iterator()
        while (iterator.hasNext()) {
            val (key, entryOwner) = iterator.next()
            if (entryOwner == owner) {
                aheadBytes -= ahead.remove(key) ?: 0
                iterator.remove()
            }
        }
    }
    @Synchronized fun clear() { entries.clear(); ahead.clear(); owners.clear(); retainedBytes=0; aheadBytes=0 }
    @Synchronized fun put(key: String, pcm: ByteArray, limitBytes: Long, preparedAhead: Boolean = false, aheadOwner: String? = null,
                          playedLimitBytes: Long = Long.MAX_VALUE) {
        if(pcm.isEmpty() || pcm.size>maxEntryBytes || pcm.size>limitBytes) return
        entries.remove(key)?.let { retainedBytes-=it.size }
        entries[key]=pcm; retainedBytes+=pcm.size
        if (preparedAhead) markAhead(key, pcm.size, aheadOwner)
        else unmarkAhead(key)
        // Audio already heard is kept only for a step back; the byte limit is there for the audio made ahead.
        if (retainedBytes - aheadBytes > playedLimitBytes) {
            val played = entries.entries.iterator()
            while (retainedBytes - aheadBytes > playedLimitBytes && played.hasNext()) {
                val old = played.next()
                if (old.key in ahead || old.key == key) continue
                retainedBytes -= old.value.size
                played.remove()
            }
        }
        while(retainedBytes>limitBytes || entries.size>maxEntries) {
            // Keep imminent, unplayed audio. Played LRU entries make room first.
            // If all entries are future audio, reject newest instead of evicting the next phrase.
            val victim=entries.entries.firstOrNull { it.key !in ahead && it.key != key }
                ?: entries.entries.firstOrNull { it.key == key } ?: entries.entries.last()
            retainedBytes-=victim.value.size; unmarkAhead(victim.key); entries.remove(victim.key)
        }
    }
}
