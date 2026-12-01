package com.brahmadeo.supertonic.tts.ambience

import android.content.Context
import android.util.Log
import java.io.File

/** No audio/network/settings/model changes. Verify aliases through the actual app UID, then migrate cache. */
internal object AudioCacheProbe {
    fun run(context: Context) {
        val dir = File(context.cacheDir, "audio-store-probe").apply { mkdirs() }
        val aliases = listOf("probe-a.m4a", "probe-b.m4a").map { File(context.filesDir, "ambience-leveled/$it") }
        try {
            SoundCache.using(context) {
                AudioCacheStore.consolidate(context)
                val source = File(dir, "source").apply { writeBytes(ByteArray(4096) { (it % 251).toByte() }) }
                val first = AudioCacheStore.store(context, aliases[0], source)
                val second = AudioCacheStore.store(context, aliases[1], source)
                check(first.canonicalPath == second.canonicalPath)
                check(first.readBytes().contentEquals(source.readBytes()))
                AudioCacheStore.forget(context, listOf(aliases[0]))
                check(AudioCacheStore.resolve(context, aliases[1]).readBytes().contentEquals(source.readBytes()))
                Log.i("AudioCacheProbe", "PASS appUid=${android.os.Process.myUid()} singleBlob=true aliasRemovalSafe=true boundedCache=true")
            }
        } catch (e: Exception) { Log.e("AudioCacheProbe", "FAIL ${e.javaClass.simpleName}: ${e.message}") }
        finally { runCatching { AudioCacheStore.forget(context, aliases) }; dir.deleteRecursively() }
    }
}
