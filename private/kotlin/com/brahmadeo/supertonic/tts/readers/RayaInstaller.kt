package com.brahmadeo.supertonic.tts.readers

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Голосовой помощник «Рая» (davnozdu/raya): предложить один раз, скачать, проверить и отдать установщику Android. */
object RayaInstaller {
    const val PACKAGE = "com.davnozdu.openvision"
    private const val SITE = "https://github.com/davnozdu/raya/releases/download/apk"
    private const val CERT = "576be2d698f6832999fd17a2064aaaaa337461a05f22669855a8f676417f8738"
    private const val OFFERED = "raya_offered"

    fun installed(ctx: Context) = runCatching { ctx.packageManager.getPackageInfo(PACKAGE, 0) }.isSuccess
    /** Её сборка есть только для Android 12+ и arm64. */
    fun possible(ctx: Context) = Build.VERSION.SDK_INT >= 31 && "arm64-v8a" in Build.SUPPORTED_ABIS && !installed(ctx)
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE)
    /** О ней ещё не рассказывали: новая установка Skaz или первый запуск после обновления. */
    fun toOffer(ctx: Context) = !prefs(ctx).getBoolean(OFFERED, false) && possible(ctx)
    fun offered(ctx: Context) = prefs(ctx).edit().putBoolean(OFFERED, true).apply()

    /** Программа с этим uid и правда «Рая»: имя пакета может занять любой, подпись нет. */
    fun trusted(ctx: Context, uid: Int): Boolean = Build.VERSION.SDK_INT >= 28 &&
        PACKAGE in ctx.packageManager.getPackagesForUid(uid).orEmpty() &&
        ctx.packageManager.hasSigningCertificate(PACKAGE, CERT.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), PackageManager.CERT_INPUT_SHA256)

    fun download(ctx: Context, onProgress: (Int) -> Unit): File {
        val connection = (URL("$SITE/raya.json").openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 20_000; setRequestProperty("User-Agent", "Skaz-Android")
        }
        val sum = try {
            check(connection.responseCode == 200) { "GitHub ответил ${connection.responseCode}" }
            JSONObject(connection.inputStream.bufferedReader().use { it.readText() }).getString("sha256")
        } finally { connection.disconnect() }
        val file = File(File(ctx.cacheDir, "updates").apply { mkdirs() }, "raya.apk")
        if (!file.isFile || sha256(file) != sum) KoreaderInstaller.download("$SITE/raya.apk", file, onProgress)
        try {
            check(sha256(file) == sum) { "файл скачался с ошибкой, попробуйте ещё раз" }
            check(genuine(ctx, file)) { "подпись файла не та" }
        } catch (e: IllegalStateException) { file.delete(); throw e }
        return file
    }

    private fun genuine(ctx: Context, file: File): Boolean {
        if (Build.VERSION.SDK_INT < 28) return false
        val info = ctx.packageManager.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES) ?: return false
        return info.packageName == PACKAGE && info.signingInfo?.apkContentsSigners?.any { hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())) == CERT } == true
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        return hex(digest.digest())
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
}
