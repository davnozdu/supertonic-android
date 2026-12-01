package com.brahmadeo.supertonic.tts.ambience

import android.system.Os
import java.io.File

/** Android's native link(2), with atomic replacement; Java NIO links are unsupported on some Androids. */
internal object AudioFileSharing {

    fun share(source: File, target: File): Boolean {
        if (source.canonicalPath == target.canonicalPath) return true
        target.parentFile?.mkdirs()
        val part = File.createTempFile("audio-link-", ".part", target.parentFile)
        try {
            check(part.delete())
            val linked = try { Os.link(source.absolutePath, part.absolutePath); true }
                catch (_: Exception) { source.copyTo(part, overwrite = true); false }
            check(part.renameTo(target)) { "audio link rename" }
            return linked
        } finally { part.delete() }
    }

}
