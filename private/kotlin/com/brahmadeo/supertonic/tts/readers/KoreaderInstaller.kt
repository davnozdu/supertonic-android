package com.brahmadeo.supertonic.tts.readers

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/** Установка KOReader из официального GitHub-релиза и плагина audiobook.koplugin из davnozdu/audiobook.koplugin. */
object KoreaderInstaller {
    private const val KOREADER_API = "https://api.github.com/repos/koreader/koreader/releases/latest"
    private const val PLUGIN_API = "https://api.github.com/repos/davnozdu/audiobook.koplugin/releases/latest"
    private const val PREF_TREE_URI = "koreader_tree_uri"
    private val PACKAGES = listOf("org.koreader.launcher", "org.koreader.launcher.fdroid")

    data class ReleaseAsset(val tag: String, val name: String, val url: String, val size: Long)

    fun isInstalled(ctx: Context): Boolean = PACKAGES.any { pkg ->
        runCatching { ctx.packageManager.getPackageInfo(pkg, 0) }.isSuccess
    }

    fun savedTreeUri(ctx: Context): Uri? {
        val raw = ctx.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE).getString(PREF_TREE_URI, null) ?: return null
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return null
        val ok = ctx.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
        return if (ok) uri else null
    }

    fun saveTreeUri(ctx: Context, uri: Uri) {
        runCatching {
            ctx.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        ctx.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE).edit().putString(PREF_TREE_URI, uri.toString()).apply()
    }

    fun canDirectWriteSdcard(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager() else false

    fun initialKoreaderUri(): Uri =
        Uri.parse("content://com.android.externalstorage.documents/document/primary%3Akoreader")

    fun latestKoreaderApk(): ReleaseAsset {
        val obj = fetchJson(KOREADER_API)
        val tag = obj.optString("tag_name")
        val assets = obj.getJSONArray("assets")
        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        val wantPrefix = when {
            abi.startsWith("arm64") -> "koreader-android-arm64-"
            abi.startsWith("armeabi") -> "koreader-android-arm-"
            abi.startsWith("x86") -> "koreader-android-x86-"
            else -> "koreader-android-arm64-"
        }
        var fallback: ReleaseAsset? = null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val name = a.optString("name")
            if (!name.endsWith(".apk")) continue
            val item = ReleaseAsset(tag, name, a.getString("browser_download_url"), a.optLong("size", 0L))
            if (name.startsWith(wantPrefix)) return item
            if (fallback == null && name.startsWith("koreader-android-")) fallback = item
        }
        return fallback ?: error("APK KOReader для $abi не найден в релизе $tag")
    }

    fun latestPluginZip(): ReleaseAsset {
        val obj = fetchJson(PLUGIN_API)
        val tag = obj.optString("tag_name")
        val assets = obj.getJSONArray("assets")
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val name = a.optString("name")
            if (name.endsWith(".zip")) {
                return ReleaseAsset(tag, name, a.getString("browser_download_url"), a.optLong("size", 0L))
            }
        }
        error("Архив плагина не найден в релизе $tag")
    }

    fun download(url: String, target: File, onProgress: (Int) -> Unit = {}): File {
        target.parentFile?.mkdirs()
        val part = File(target.parentFile, target.name + ".part")
        var current = url
        var redirects = 0
        while (redirects++ < 8) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 45_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "MyTTS-Android")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val next = conn.getHeaderField("Location") ?: error("Пустой редирект ($code)")
                conn.disconnect()
                current = next
                continue
            }
            if (code != 200) {
                conn.disconnect()
                error("Ошибка загрузки HTTP $code")
            }
            val total = conn.contentLengthLong
            var done = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                part.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = ((done * 100) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                        }
                    }
                }
            }
            conn.disconnect()
            if (target.exists()) target.delete()
            check(part.renameTo(target)) { "Не удалось сохранить ${target.name}" }
            return target
        }
        error("Слишком много перенаправлений при загрузке")
    }

    fun apkCacheFile(ctx: Context): File = File(File(ctx.cacheDir, "updates").apply { mkdirs() }, "koreader-latest.apk")
    fun pluginCacheFile(ctx: Context): File = File(File(ctx.cacheDir, "updates").apply { mkdirs() }, "audiobook-koplugin.zip")

    /** Открывает стандартный системный установщик Android для APK KOReader. Возвращает true, если открыт установщик,
     * и false, если сначала открыт экран выдачи разрешения «Установка неизвестных приложений». */
    fun openInstaller(ctx: Context, apk: File): Boolean {
        if (Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return false
        }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apk)
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
        return true
    }

    /** Распаковывает архив плагина напрямую в /sdcard/koreader/plugins/, если у приложения есть доступ к общей памяти. */
    fun installPluginDirect(zipFile: File): Int {
        val pluginsDir = File(Environment.getExternalStorageDirectory(), "koreader/plugins").apply { mkdirs() }
        val baseCanonical = pluginsDir.canonicalPath + File.separator
        var count = 0
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val rel = sanitizeZipPath(entry.name) ?: continue
                val out = File(pluginsDir, rel)
                if (!out.canonicalPath.startsWith(baseCanonical)) continue
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { zis.copyTo(it) }
                    count++
                }
            }
        }
        return count
    }

    /** Распаковывает архив плагина в выбранную через SAF папку `koreader` (или `koreader/plugins`). */
    fun installPluginToTree(ctx: Context, treeUri: Uri, zipFile: File): Int {
        val cr = ctx.contentResolver
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        val rootName = queryDisplayName(ctx, rootUri)?.lowercase().orEmpty()
        val pluginsUri = when {
            rootName == "plugins" -> rootUri
            rootName == "koreader" -> ensureDir(ctx, treeUri, rootUri, "plugins")
            else -> ensureDir(ctx, treeUri, ensureDir(ctx, treeUri, rootUri, "koreader"), "plugins")
        }
        val dirCache = HashMap<String, Uri>()
        dirCache[""] = pluginsUri
        var count = 0
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val rel = sanitizeZipPath(entry.name) ?: continue
                if (entry.isDirectory) {
                    ensureNestedDir(ctx, treeUri, dirCache, rel.trimEnd('/'))
                    continue
                }
                val slash = rel.lastIndexOf('/')
                val dirRel = if (slash > 0) rel.substring(0, slash) else ""
                val fileName = if (slash > 0) rel.substring(slash + 1) else rel
                val parentUri = ensureNestedDir(ctx, treeUri, dirCache, dirRel)
                val existing = findChild(ctx, treeUri, parentUri, fileName)
                val fileUri = if (existing != null && !existing.second) {
                    existing.first
                } else {
                    if (existing != null) runCatching { DocumentsContract.deleteDocument(cr, existing.first) }
                    DocumentsContract.createDocument(cr, parentUri, mimeFor(fileName), fileName)
                        ?: error("Не удалось создать файл $rel")
                }
                cr.openOutputStream(fileUri, "wt")?.use { out -> zis.copyTo(out) }
                    ?: error("Не удалось записать файл $rel")
                count++
            }
        }
        return count
    }

    private fun sanitizeZipPath(name: String): String? {
        val clean = name.replace('\\', '/').trimStart('/')
        if (clean.isEmpty() || clean.split('/').any { it == ".." || it == "." || it.isEmpty() && !clean.endsWith("/") }) return null
        return if (clean.startsWith("audiobook.koplugin/")) clean else "audiobook.koplugin/$clean"
    }

    private fun mimeFor(name: String): String = when {
        name.endsWith(".lua") || name.endsWith(".md") || name.endsWith(".txt") -> "text/plain"
        name.endsWith(".svg") -> "image/svg+xml"
        else -> "application/octet-stream"
    }

    private fun ensureNestedDir(ctx: Context, treeUri: Uri, cache: MutableMap<String, Uri>, rel: String): Uri {
        if (rel.isEmpty()) return cache[""]!!
        cache[rel]?.let { return it }
        var current = cache[""]!!
        val acc = StringBuilder()
        for (part in rel.split('/')) {
            if (part.isEmpty()) continue
            if (acc.isNotEmpty()) acc.append('/')
            acc.append(part)
            val key = acc.toString()
            current = cache[key] ?: ensureDir(ctx, treeUri, current, part).also { cache[key] = it }
        }
        return current
    }

    private fun ensureDir(ctx: Context, treeUri: Uri, parentUri: Uri, name: String): Uri {
        val existing = findChild(ctx, treeUri, parentUri, name)
        if (existing != null && existing.second) return existing.first
        return DocumentsContract.createDocument(
            ctx.contentResolver, parentUri, DocumentsContract.Document.MIME_TYPE_DIR, name
        ) ?: error("Не удалось создать папку $name")
    }

    private fun findChild(ctx: Context, treeUri: Uri, parentUri: Uri, name: String): Pair<Uri, Boolean>? {
        val parentDocId = DocumentsContract.getDocumentId(parentUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val proj = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        ctx.contentResolver.query(childrenUri, proj, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == name) {
                    val docId = c.getString(0)
                    val isDir = c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
                    return DocumentsContract.buildDocumentUriUsingTree(treeUri, docId) to isDir
                }
            }
        }
        return null
    }

    private fun queryDisplayName(ctx: Context, docUri: Uri): String? {
        return runCatching {
            ctx.contentResolver.query(docUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }

    private fun fetchJson(url: String): JSONObject {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "MyTTS-Android")
        }
        try {
            val code = conn.responseCode
            if (code != 200) error("GitHub API вернул HTTP $code")
            return JSONObject(conn.inputStream.bufferedReader().readText())
        } finally {
            conn.disconnect()
        }
    }
}
