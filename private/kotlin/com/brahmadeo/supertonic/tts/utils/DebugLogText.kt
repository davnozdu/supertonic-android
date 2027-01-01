package com.brahmadeo.supertonic.tts.utils

import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter

/** Text side of the debug log («Отладка»), free of Android classes so it runs in JVM tests.
 * Every line goes through [clean] twice: when it is written and again when the archive is built. */
object DebugLogText {
    const val HIDDEN = "[скрыто]"
    const val EMAIL = "[почта скрыта]"

    private val patterns: List<Pair<Regex, String>> = listOf(
        // Gemini / Google API keys.
        Regex("AIza[0-9A-Za-z_\\-]{30,}") to HIDDEN,
        // DeepSeek / OpenAI-style keys.
        Regex("\\bsk-[A-Za-z0-9_\\-]{16,}") to HIDDEN,
        // Authorization: Bearer …, Freesound «Token …».
        Regex("(?i)\\b(bearer|token)\\s+[A-Za-z0-9._~+/=\\-]{8,}") to "$1 $HIDDEN",
        // Keys in URLs: ?key=…, &token=….
        Regex("(?i)([?&](?:key|api_key|apikey|token|access_token|auth|signature|sig)=)[^&\\s\"'<>]+") to "$1$HIDDEN",
        // Headers and JSON fields: x-goog-api-key: …, "api_key":"…", authorization=….
        Regex("(?i)\\b(x-goog-api-key|authorization|api[-_]?key|secret|password)(\"?\\s*[:=]\\s*\"?)[^\\s\"',}]+") to "$1$2$HIDDEN",
        Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}") to EMAIL,
    )

    /** Removes API keys, tokens and e-mail addresses. [secrets] are the user's own keys, hidden wherever they appear. */
    fun clean(line: String, secrets: Collection<String> = emptyList()): String {
        var text = line
        for (secret in secrets) if (secret.length >= 8) text = text.replace(secret, HIDDEN)
        for ((regex, replacement) in patterns) text = regex.replace(text, replacement)
        return text
    }

    private val threadtime = Regex("^\\d\\d-\\d\\d\\s+\\d\\d:\\d\\d:\\d\\d\\.\\d+\\s+\\d+\\s+\\d+\\s+([VDIWEFA])\\s")

    /** Priority letter of a `logcat -v threadtime` line (V, D, I, W, E, F), null for other lines. */
    fun priority(line: String): Char? = threadtime.find(line)?.groupValues?.get(1)?.single()

    fun isError(line: String) = priority(line).let { it == 'E' || it == 'F' || it == 'A' }
}

/** One process's log file: appended line by line, rotated to «name.1.log» at [limit] bytes, so a process keeps at most
 * two files. A file deleted by «Очистить журнал» in another process is noticed on [flush] and started again. */
class DebugLogFile(private val file: File, private val limit: Long) {
    private var writer: BufferedWriter? = null
    private var size = 0L

    val rotated: File get() = File(file.parentFile, file.nameWithoutExtension + ".1." + file.extension)

    @Synchronized fun append(line: String) {
        val w = writer ?: open()
        w.write(line)
        w.newLine()
        size += line.toByteArray(Charsets.UTF_8).size + 1
        if (size >= limit) rotate()
    }

    @Synchronized fun flush() {
        runCatching { writer?.flush() }
        if (writer != null && !file.exists()) close()
    }

    @Synchronized fun close() {
        runCatching { writer?.close() }
        writer = null
    }

    private fun open(): BufferedWriter {
        file.parentFile?.mkdirs()
        size = if (file.isFile) file.length() else 0L
        return BufferedWriter(OutputStreamWriter(FileOutputStream(file, true), Charsets.UTF_8)).also { writer = it }
    }

    private fun rotate() {
        close()
        rotated.delete()
        file.renameTo(rotated)
        size = 0L
    }
}
