package com.brahmadeo.supertonic.tts.ambience

import java.io.File
import java.security.MessageDigest

internal object AudioBlobs {
    fun hash(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
    /** The caller has already durably recorded the alias before requesting a move. */
    fun publish(source: File, blob: File, move: Boolean) {
        if (source.canonicalPath == blob.canonicalPath) return
        blob.parentFile?.mkdirs()
        if (blob.isFile && blob.length() > 0) {
            if (move) check(source.delete())
            return
        }
        if (move && source.renameTo(blob)) return
        val part = File.createTempFile("blob-", ".part", blob.parentFile)
        try {
            source.copyTo(part, overwrite = true)
            check(part.renameTo(blob))
            if (move) check(source.delete())
        } finally { part.delete() }
    }
}
