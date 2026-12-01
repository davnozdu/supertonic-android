package com.brahmadeo.supertonic.tts.gliner

import android.content.Context
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * The GLiNER2.5 encoder is 1.12 GB, so it is not shipped in the APK: it is downloaded once, verified by SHA-256 and
 * kept in files/gliner. Everything else about it (vocabulary, added tokens) is a small asset.
 */
object GlinerModel {
    private const val TAG = "GlinerModel"
    const val MODEL_URL = "https://huggingface.co/nicolasembleton/gliner2.5-multi-v1-onnx/resolve/main/onnx/model.onnx"
    const val SHA256 = "4d42b04535a40d5f1da5e1fde57fdf5fc96d897a083895acc58734c7612bc5fb"
    const val BYTES = 1_121_494_477L

    fun file(ctx: Context): File = GlinerExtractor.modelFile(ctx)

    fun installed(ctx: Context): Boolean = file(ctx).length() == BYTES && marker(ctx).exists()

    private fun marker(ctx: Context) = File(ctx.filesDir, "gliner/verified-$SHA256")

    /**
     * Downloads the model when it is missing. [progress] receives bytes downloaded so far and the total.
     * Returns true only when a verified file is in place.
     */
    fun ensure(ctx: Context, progress: (Long, Long) -> Unit = { _, _ -> }): Boolean {
        val target = file(ctx)
        if (installed(ctx)) return true
        if (target.exists() && target.length() == BYTES && sha256(target) == SHA256) {
            marker(ctx).writeText(SHA256)
            return true
        }
        target.parentFile?.mkdirs()
        val part = File(target.parentFile, target.name + ".part")
        var connection: HttpURLConnection? = null
        try {
            if (part.exists() && part.length() >= BYTES) part.delete()
            connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "MyTTS")
                // resume a broken download instead of starting the 1.1 GB again
                val have = if (part.exists()) part.length() else 0L
                if (have > 0) setRequestProperty("Range", "bytes=$have-")
            }
            connection.connect()
            if (connection.responseCode == 416) {
                part.delete()
                Log.e(TAG, "HTTP 416, partial file cleared")
                return false
            }
            if (connection.responseCode !in 200..206) {
                Log.e(TAG, "HTTP ${connection.responseCode}")
                return false
            }
            val append = part.exists() && connection.responseCode == 206
            var done = if (append) part.length() else 0L
            connection.inputStream.use { input ->
                java.io.FileOutputStream(part, append).use { output ->
                    val buffer = ByteArray(1 shl 16)
                    var last = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        done += read
                        if (done - last >= 8L * 1024 * 1024) {
                            last = done
                            progress(done, BYTES)
                        }
                    }
                }
            }
            progress(done, BYTES)
            if (part.length() != BYTES) {
                Log.e(TAG, "скачано ${part.length()} из $BYTES байт")
                return false
            }
            val digest = sha256(part)
            if (digest != SHA256) {
                Log.e(TAG, "SHA не совпал: $digest")
                part.delete()
                return false
            }
            if (!part.renameTo(target)) {
                Log.e(TAG, "не удалось переименовать ${part.name} в ${target.name}")
                return false
            }
            marker(ctx).writeText(SHA256)
            return true
        } catch (e: Exception) {
            Log.e(TAG, "загрузка не удалась: ${e.javaClass.simpleName}: ${e.message}")
            return false
        } finally {
            connection?.disconnect()
        }
    }

    fun delete(ctx: Context): Boolean {
        val target = file(ctx)
        val part = File(target.parentFile, target.name + ".part")
        val ok = (!target.exists() || target.delete()) && (!part.exists() || part.delete())
        marker(ctx).delete()
        return ok
    }

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                md.update(buffer, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
