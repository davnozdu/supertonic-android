package com.brahmadeo.supertonic.tts.ambience

import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File

/** Длительность записи. Нужна, чтобы не брать пустой хвост короткой записи и не принимать находку короче
 * рабочего минимума: такая запись отбрасывается, и поиск идёт дальше. */
object AudioDuration {
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Double>()

    fun of(file: File): Double {
        if (!file.isFile || file.length() == 0L) return 0.0
        val key = "${file.absolutePath}|${file.length()}|${file.lastModified()}"
        cache[key]?.let { return it }
        var seconds = 0.0
        runCatching {
            val ex = MediaExtractor()
            try {
                ex.setDataSource(file.path)
                val track = (0 until ex.trackCount).firstOrNull { i ->
                    ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                }
                if (track != null) {
                    val f = ex.getTrackFormat(track)
                    if (f.containsKey(MediaFormat.KEY_DURATION)) seconds = f.getLong(MediaFormat.KEY_DURATION) / 1_000_000.0
                }
            } finally {
                runCatching { ex.release() }
            }
        }
        if (seconds > 0.0) {
            if (cache.size > 512) cache.clear()
            cache[key] = seconds
        }
        return seconds
    }
}
