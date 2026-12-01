package com.brahmadeo.supertonic.tts.spatial

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** «Голова слушателя» for the headphone scene: Steam Audio's own HRTF or a measured head (SOFA). Hearing in 3D depends
 * on the listener's own ears, so a different head often fixes «voices behind sound in front» or «inside the head».
 * Measured heads are downloaded on choice from the resource release headphone-hrtf-v1 (sha256 checked); every head is
 * level-matched natively, so switching never changes loudness. Licenses: NOTICE.txt in that release, CREDITS.md. */
object Heads {
    const val KEY = "headphone_hrtf"
    private const val BASE = "https://github.com/davnozdu/supertonic-android/releases/download/headphone-hrtf-v1/"
    data class Head(val id: String, val title: String, val note: String, val file: String?, val sha256: String?, val bytes: Long)
    val ALL = listOf(
        Head("steam", "Steam Audio", "Стандартная голова Valve, встроена.", null, null, 0),
        Head("ku100", "Neumann KU100", "Студийная искусственная голова (TH Köln). Чёткие стороны, хорошо «снаружи головы». 3,4 МБ.",
            "ku100.sofa", "d33e675d20f5456426bf79560187122e4278fecb5aaa1b2608f1727acb91e974", 3_435_036),
        Head("sadie_h3", "Человек 1 (SADIE II)", "Измерено на живом человеке (University of York). 11,7 МБ.",
            "sadie_h3.sofa", "55a4c119a89f1eb35799d0f23a1ef2cf4676042beff9386d84c74a767806d24e", 11_654_654),
        Head("sadie_h6", "Человек 2 (SADIE II)", "Другой человек, другие уши: попробуйте, если спереди и сзади путаются. 11,7 МБ.",
            "sadie_h6.sofa", "785738cb0285a224d898d3f1cf84a81aaf6843c6ddefcdde7dcaaf9b772f5f80", 11_654_654),
    )
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("SupertonicPrefs", 0)
    fun selectedId(ctx: Context) = prefs(ctx).getString(KEY, "steam") ?: "steam"
    fun select(ctx: Context, id: String) { prefs(ctx).edit().putString(KEY, id).apply(); cache = null }
    private fun file(ctx: Context, head: Head) = File(File(ctx.filesDir, "hrtf"), head.file ?: "")
    /** Downloaded and verified (a marker is written only after the hash matched). */
    fun ready(ctx: Context, head: Head) = head.file == null ||
        (file(ctx, head).length() == head.bytes && File(file(ctx, head).path + ".verified").isFile)
    /** The SOFA file of the chosen head, or null for Steam Audio's own (also while a chosen head is not downloaded). */
    fun path(ctx: Context): String? {
        val id = selectedId(ctx)
        cache?.takeIf { it.first == id }?.let { return it.second }   // read per audio buffer: no disk access
        val p = ALL.firstOrNull { it.id == id }?.takeIf { it.file != null && ready(ctx, it) }?.let { file(ctx, it).absolutePath }
        cache = id to p
        return p
    }
    @Volatile private var cache: Pair<String, String?>? = null
    /** Identity of the head in use: part of the renderers' signature (they are recreated after a change). */
    fun signature(ctx: Context) = path(ctx)?.let { File(it).name } ?: "steam"

    /** Downloads [head] (atomically, sha256-checked). [progress] 0..1; [done] true on success. Runs on its own thread. */
    fun download(ctx: Context, head: Head, progress: (Float) -> Unit, done: (Boolean) -> Unit) {
        val app = ctx.applicationContext
        Thread({
            val ok = runCatching {
                val target = file(app, head); target.parentFile?.mkdirs()
                val part = File(target.path + ".part")
                val conn = URL(BASE + head.file).openConnection() as HttpURLConnection
                conn.connectTimeout = 20_000; conn.readTimeout = 30_000; conn.instanceFollowRedirects = true
                val digest = MessageDigest.getInstance("SHA-256")
                var got = 0L
                conn.inputStream.use { input -> part.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        out.write(buf, 0, n); digest.update(buf, 0, n); got += n
                        progress((got.toFloat() / head.bytes).coerceIn(0f, 1f))
                    }
                } }
                val hex = digest.digest().joinToString("") { "%02x".format(it) }
                require(hex == head.sha256 && got == head.bytes) { "hash" }
                require(part.renameTo(target))
                File(target.path + ".verified").writeText(hex)
                cache = null
                true
            }.getOrElse {
                android.util.Log.w("HeadphoneScene", "Head download failed: ${head.id} ${it.javaClass.simpleName}")
                File(file(app, head).path + ".part").delete(); false
            }
            done(ok)
        }, "hrtf-download").start()
    }
}
