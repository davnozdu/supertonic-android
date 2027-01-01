package com.brahmadeo.supertonic.tts.bridge

import android.content.Context
import android.content.pm.PackageManager
import java.security.MessageDigest

/** Кому открыт мост кроме «Раи»: программу разрешает человек в «Сторонних читалках». Запоминается вместе с подписью. */
object BridgeAccess {
    private const val KEY = "bridge_allowed"
    private val asked = LinkedHashSet<String>()
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE)

    fun allowed(ctx: Context, name: String) = name.isNotEmpty() && prefs(ctx).getStringSet(KEY, null)?.contains("$name:${sign(ctx, name)}") == true
    @Synchronized fun refused(name: String) { if (name.isNotEmpty() && asked.size < 20) asked += name }
    /** Просившие и уже разрешённые программы. */
    @Synchronized fun list(ctx: Context) = (prefs(ctx).getStringSet(KEY, null).orEmpty().map { it.substringBefore(':') } + asked).distinct().sorted()
    fun set(ctx: Context, name: String, on: Boolean) {
        val kept = prefs(ctx).getStringSet(KEY, null).orEmpty().filter { it.substringBefore(':') != name }
        val sign = sign(ctx, name); prefs(ctx).edit().putStringSet(KEY, (if (on && sign.isNotEmpty()) kept + "$name:$sign" else kept).toSet()).apply()
        if (!on) refused(name)
    }
    fun title(ctx: Context, name: String) = runCatching { ctx.packageManager.run { getApplicationLabel(getApplicationInfo(name, 0)).toString() } }.getOrDefault(name)

    private fun sign(ctx: Context, name: String): String = runCatching {
        @Suppress("DEPRECATION", "PackageManagerGetSignatures")
        val all = if (android.os.Build.VERSION.SDK_INT >= 28) ctx.packageManager.getPackageInfo(name, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo!!.apkContentsSigners
            else ctx.packageManager.getPackageInfo(name, PackageManager.GET_SIGNATURES).signatures!!
        all.map { s -> MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) } }.sorted().joinToString(",")
    }.getOrDefault("")
}
