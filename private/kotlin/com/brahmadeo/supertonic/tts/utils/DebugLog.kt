package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** «Отладка»: while the switch is on, every app process (main, :soundgen, :gemma_npu) copies its own logcat into
 * files/debug-logs and records crashes; «Создать архив из логов» zips them for the developer.
 *
 * An app reads only its own log without READ_LOGS; `--pid` (logcat since Android 7.0, minSdk 24) keeps each process to
 * its own lines. The switch is a flag file, not SharedPreferences, because those are not shared between processes.
 * Keys, tokens and e-mail addresses are removed from every line ([DebugLogText.clean]). */
object DebugLog {
    /** Public repository of the app: the archive's instructions point here. */
    const val PROJECT_URL = "https://github.com/davnozdu/supertonic-android"
    private const val MAX_FILE = 1_000_000L
    private const val MAX_CRASHES = 5

    fun dir(ctx: Context) = File(ctx.applicationContext.filesDir, "debug-logs")
    private fun flag(ctx: Context) = File(dir(ctx), "enabled")
    fun enabled(ctx: Context) = flag(ctx).isFile

    @Volatile private var collector: Thread? = null
    @Volatile private var logcat: java.lang.Process? = null
    @Volatile private var out: DebugLogFile? = null
    @Volatile private var keys: List<String> = emptyList()
    @Volatile private var keysAt = 0L
    private var crashHandler = false

    /** Called from [com.brahmadeo.supertonic.tts.MyTtsApp] in every process. */
    fun startIfEnabled(ctx: Context) {
        if (!enabled(ctx)) return
        DiagLog.debug(ctx, true)
        start(ctx.applicationContext)
    }

    fun setEnabled(ctx: Context, on: Boolean) {
        val app = ctx.applicationContext
        if (on) {
            dir(app).mkdirs()
            flag(app).writeText(System.currentTimeMillis().toString())
            DiagLog.debug(app, true)
            start(app)
        } else {
            flag(app).delete()
            DiagLog.debug(app, false)
            // This process stops at once; the others stop at their next line (the flag is checked every few seconds).
            logcat?.destroy()
        }
    }

    @Synchronized private fun start(ctx: Context) {
        installCrashHandler(ctx)
        if (collector?.isAlive == true) return
        collector = Thread({ collect(ctx) }, "skaz-debug-log").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    private fun label(ctx: Context): String {
        val process = Npu.processName()
        return when {
            process.isEmpty() || process == ctx.packageName -> "main"
            ':' in process -> process.substringAfterLast(':').filter { it.isLetterOrDigit() || it == '_' }.ifEmpty { "other" }
            else -> "other"
        }
    }

    private fun collect(ctx: Context) {
        val file = DebugLogFile(File(dir(ctx), "${label(ctx)}.log"), MAX_FILE)
        out = file
        var first = true
        var failures = 0
        try {
            while (enabled(ctx) && failures < 5) {
                val started = SystemClock.elapsedRealtime()
                // The first run takes this process's whole buffer (what happened before the switch, too); a restart
                // takes only new lines, so nothing is written twice.
                val command = mutableListOf("logcat", "-v", "threadtime", "--pid=${Process.myPid()}")
                if (!first) command += listOf("-T", "1")
                first = false
                val process = runCatching { ProcessBuilder(command).redirectErrorStream(true).start() }.getOrNull()
                if (process == null) { failures++; Thread.sleep(5_000); continue }
                logcat = process
                try {
                    process.inputStream.bufferedReader().use { reader ->
                        var checked = SystemClock.elapsedRealtime()
                        while (true) {
                            val line = reader.readLine() ?: break
                            file.append(DebugLogText.clean(line, keys(ctx)))
                            val now = SystemClock.elapsedRealtime()
                            if (now - checked > 5_000) {
                                checked = now
                                file.flush()
                                if (!enabled(ctx)) break
                            }
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    process.destroy()
                    logcat = null
                    file.flush()
                }
                failures = if (SystemClock.elapsedRealtime() - started < 10_000) failures + 1 else 0
                if (enabled(ctx)) Thread.sleep(2_000)
            }
        } catch (_: InterruptedException) {
        } finally {
            file.close()
            out = null
            synchronized(this) { collector = null }
            // Switched off and on again while this run was ending: start a fresh one.
            if (failures < 5 && enabled(ctx)) start(ctx)
        }
    }

    /** The user's own keys, re-read at most once a minute: hidden even where no pattern recognizes them. */
    private fun keys(ctx: Context): List<String> {
        val now = SystemClock.elapsedRealtime()
        if (keysAt == 0L || now - keysAt > 60_000) {
            keysAt = now
            keys = runCatching {
                val c = com.brahmadeo.supertonic.tts.llm.LlmSettings.load(ctx)
                listOf(c.ollamaKey, c.geminiKey, c.deepseekKey, c.apinexKey, c.tokenharborKey, c.customKey,
                    com.brahmadeo.supertonic.tts.ambience.FreesoundSettings.key(ctx))
            }.getOrDefault(emptyList()).filter { it.length >= 8 }
        }
        return keys
    }

    private fun stamp() = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

    @Synchronized private fun installCrashHandler(ctx: Context) {
        if (crashHandler) return
        crashHandler = true
        val app = ctx.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                if (enabled(app)) {
                    out?.flush()
                    val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
                    val text = "Сбой ${SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.US).format(Date())} " +
                        "процесс ${label(app)} поток ${thread.name}\n$trace"
                    File(dir(app), "crash-${label(app)}-${stamp()}.txt").writeText(DebugLogText.clean(text, keys))
                    dir(app).listFiles { f -> f.name.startsWith("crash-") }?.sortedByDescending { it.lastModified() }
                        ?.drop(MAX_CRASHES)?.forEach { it.delete() }
                }
            }
            if (previous != null) previous.uncaughtException(thread, error)
            else { Process.killProcess(Process.myPid()); kotlin.system.exitProcess(10) }
        }
    }

    data class Stats(val bytes: Long, val errors: Int, val crashes: Int)

    private fun logs(ctx: Context): List<File> =
        dir(ctx).listFiles { f -> f.isFile && (f.name.endsWith(".log") || f.name.startsWith("crash-")) }
            ?.sortedBy { it.name }.orEmpty()

    /** The app's diagnostic files that «Отладка» turns on ([DiagLog.files]). */
    private fun diagnostics(ctx: Context): List<File> {
        val cache = ctx.cacheDir
        val tmp = File(System.getProperty("java.io.tmpdir") ?: cache.path)
        return listOf("ambience-state.txt", "ambience-memory.txt", "ambience-trace.txt", "npu-janitor.txt", "book-prep-error.txt")
            .map { File(cache, it) }.plus(File(tmp, "scene-error.txt")).distinctBy { it.absolutePath }.filter { it.isFile }
    }

    fun stats(ctx: Context): Stats {
        out?.flush()
        var errors = 0
        var crashes = 0
        var bytes = 0L
        for (f in logs(ctx)) {
            bytes += f.length()
            if (f.name.startsWith("crash-")) crashes++
            else runCatching { f.useLines { lines -> errors += lines.count(DebugLogText::isError) } }
        }
        return Stats(bytes, errors, crashes)
    }

    fun clear(ctx: Context) {
        out?.close()
        logs(ctx).forEach { it.delete() }
    }

    /** A zip in cache/debug (shared through the FileProvider): info.txt, the logs, crash reports and diagnostic files,
     * each line cleaned again with the keys as they are now. */
    fun archive(ctx: Context): File {
        out?.flush()
        keysAt = 0L
        val secrets = keys(ctx)
        val folder = File(ctx.cacheDir, "debug").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val zip = File(folder, "skaz-logs-${stamp()}.zip")
        ZipOutputStream(zip.outputStream().buffered()).use { z ->
            z.putNextEntry(ZipEntry("info.txt"))
            z.write(DebugLogText.clean(info(ctx), secrets).toByteArray(Charsets.UTF_8))
            z.closeEntry()
            val files = logs(ctx).map { it.name to it } + diagnostics(ctx).map { "diag/${it.name}" to it }
            for ((name, file) in files) {
                z.putNextEntry(ZipEntry(name))
                runCatching {
                    file.useLines { lines ->
                        for (line in lines) z.write((DebugLogText.clean(line, secrets) + "\n").toByteArray(Charsets.UTF_8))
                    }
                }
                z.closeEntry()
            }
        }
        return zip
    }

    /** Device and app facts that help to reproduce a problem. No account, key or personal data. */
    private fun info(ctx: Context): String {
        val pkg = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0) }.getOrNull()
        val since = runCatching { flag(ctx).readText().trim().toLong() }.getOrNull()
            ?.let { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.US).format(Date(it)) } ?: "запись выключена"
        val llm = runCatching {
            val c = com.brahmadeo.supertonic.tts.llm.LlmSettings.load(ctx)
            "режим ${c.mode}; Gemini ${c.geminiModel.ifBlank { "—" }}; Ollama ${c.ollamaModel.ifBlank { "—" }}; " +
                "DeepSeek ${c.deepseekModel.ifBlank { "—" }}"
        }.getOrDefault("не прочитано")
        val cloud = runCatching { com.brahmadeo.supertonic.tts.books.cloud.CloudLibrarySettings.enabled(ctx) }.getOrNull()
        return buildString {
            appendLine("Skaz ${pkg?.versionName ?: "?"} (${pkg?.let { androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(it) } ?: "?"})")
            appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Устройство: ${Build.MANUFACTURER} ${Build.MODEL}; ABI ${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("Журнал включён: $since")
            appendLine("LLM: $llm")
            appendLine("Skaz Cloud: ${when (cloud) { true -> "включён"; false -> "выключен"; null -> "?" }}")
        }
    }
}
