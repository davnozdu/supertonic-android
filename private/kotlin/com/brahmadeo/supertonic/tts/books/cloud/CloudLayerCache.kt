package com.brahmadeo.supertonic.tts.books.cloud

import android.content.Context
import com.brahmadeo.supertonic.tts.books.cloud.CloudLibraryClient.Companion.sha
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/** Downloaded gzip metadata survives deletion of a prepared book. It contains no book file or audio. */
internal class CloudLayerCache(private val dir: File, private val now: () -> Long = System::currentTimeMillis) {
    companion object {
        const val LIFETIME_MS = 7 * 86400_000L
        const val MISS_MS = 2 * 3600_000L
        private const val LIMIT = 512 * 1024
        private val hash = Regex("[a-f0-9]{64}")
        private val layer = Regex("[a-z][a-z0-9]*(?:[.-][a-z0-9]+)*")
        fun of(ctx: Context) = CloudLayerCache(File(ctx.noBackupFilesDir, "cloud-book-cache"))
    }

    private fun pack(key: String) = File(dir, "$key.pack")
    private fun link(key: String) = File(dir, "$key.link")
    private fun miss(key: String) = File(dir, "$key.miss")
    private fun File.fresh(lifetime: Long = LIFETIME_MS) = isFile && now() - lastModified() in 0 until lifetime

    private fun prune() {
        dir.listFiles()?.forEach { file ->
            val expired = when (file.extension) {
                "pack", "link" -> !file.fresh()
                "miss" -> !file.fresh(MISS_MS)
                else -> false
            }
            if (expired) file.delete()
        }
    }

    fun recentlyMissing(key: String): Boolean = hash.matches(key) && miss(key).fresh(MISS_MS)

    @Synchronized fun rememberMissing(key: String) {
        require(hash.matches(key) && (dir.isDirectory || dir.mkdirs()))
        prune()
        miss(key).apply { createNewFile(); setLastModified(now()) }
    }

    fun clearMissing(key: String) { if (hash.matches(key)) miss(key).delete() }

    @Synchronized fun save(key: String, localKey: String, segments: Map<String, ByteArray>) {
        require(hash.matches(key) && hash.matches(localKey) && segments.size in 1..16 &&
            segments.values.sumOf { it.size } <= LIMIT)
        require(dir.isDirectory || dir.mkdirs())
        prune()
        val tmp = File.createTempFile("download-", ".tmp", dir)
        try {
            DataOutputStream(tmp.outputStream().buffered()).use { out ->
                out.writeInt(1)
                out.writeInt(segments.size)
                for ((name, data) in segments) {
                    require(name.length <= 48 && layer.matches(name) && data.size >= 20)
                    out.writeUTF(name)
                    out.writeInt(data.size)
                    out.writeUTF(sha(data))
                    out.write(data)
                }
            }
            check(tmp.renameTo(pack(key)))
            pack(key).setLastModified(now())
            link(localKey).writeText(key)
            link(localKey).setLastModified(now())
            clearMissing(key)
        } finally { tmp.delete() }
    }

    @Synchronized fun load(key: String): Map<String, ByteArray>? {
        require(hash.matches(key))
        prune()
        val file = pack(key).takeIf { it.fresh() && it.length() <= LIMIT + 2048 } ?: return null
        return runCatching {
            DataInputStream(file.inputStream().buffered()).use { input ->
                require(input.readInt() == 1)
                val count = input.readInt()
                require(count in 1..16)
                val data = linkedMapOf<String, ByteArray>()
                var remaining = LIMIT
                repeat(count) {
                    val name = input.readUTF()
                    val length = input.readInt()
                    val digest = input.readUTF()
                    require(name.length <= 48 && layer.matches(name) && name !in data &&
                        length in 20..remaining && hash.matches(digest))
                    val bytes = ByteArray(length)
                    input.readFully(bytes)
                    require(sha(bytes) == digest)
                    data[name] = bytes
                    remaining -= length
                }
                require(input.read() == -1)
                data
            }
        }.getOrNull()
    }

    @Synchronized fun retainAfterRemoval(localKey: String) {
        if (!hash.matches(localKey)) return
        val link = link(localKey).takeIf { it.fresh() && it.length() == 64L } ?: return
        val key = link.readText().takeIf(hash::matches) ?: return
        val file = pack(key)
        if (file.fresh()) {
            file.setLastModified(now())
            link.setLastModified(now())
        }
    }
}
