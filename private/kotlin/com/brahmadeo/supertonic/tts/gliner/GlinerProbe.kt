package com.brahmadeo.supertonic.tts.gliner

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File

/**
 * Diagnostics: runs GLiNER2.5 over a list of paragraphs and writes what it found and how long it took.
 * The vendor throttles app logs, so every step also goes to files/gliner/probe-result.txt.
 */
object GlinerProbe {
    private const val TAG = "GlinerProbe"

    /** Проверка загрузки модели: скачивает, проверяет SHA-256 и пишет шаги в probe-download.txt. */
    fun runDownload(ctx: Context) {
        val out = File(ctx.filesDir, "gliner/probe-download.txt")
        out.parentFile?.mkdirs()
        val lines = ArrayList<String>()
        fun note(line: String) { lines += line; runCatching { out.writeText(lines.joinToString("\n")) } }
        note("начало ${System.currentTimeMillis()}")
        note("уже установлена: ${GlinerModel.installed(ctx)}, файл ${GlinerModel.file(ctx).length()} байт")
        val started = SystemClock.elapsedRealtime()
        val ok = GlinerModel.ensure(ctx) { done, all ->
            if (done / (32L * 1024 * 1024) != (done - 1) / (32L * 1024 * 1024) || done == all) {
                note("скачано ${done / (1024 * 1024)} из ${all / (1024 * 1024)} МБ за ${(SystemClock.elapsedRealtime() - started) / 1000} с")
            }
        }
        note("итог: ${if (ok) "модель на месте" else "не удалось"}, ${SystemClock.elapsedRealtime() - started} мс, " +
            "файл ${GlinerModel.file(ctx).length()} байт, установлена=${GlinerModel.installed(ctx)}")
    }

    /** Прогон по книге: персонажи и места так, как их увидит подготовка, с записью в probe-book.txt. */
    fun runBook(ctx: Context) {
        val out = File(ctx.filesDir, "gliner/probe-book.txt")
        out.parentFile?.mkdirs()
        val file = File(ctx.filesDir, "role-probe/paragraphs.txt")
        if (!file.exists()) {
            out.writeText("нет файла ${file.absolutePath}\n")
            return
        }
        val paragraphs = file.readLines().map { it.trim() }.filter { it.isNotEmpty() }
        val extractor = GlinerExtractor.open(ctx)
        if (extractor == null) {
            out.writeText("модель не загружена\n")
            return
        }
        val lines = ArrayList<String>()
        try {
            val result = GlinerEntities.extract(extractor, paragraphs, progress = { done, all ->
                // пишем по ходу: длинную книгу иначе не отличить от зависшей
                if (done % 20 == 0 || done == all) {
                    lines += "прогресс $done/$all"
                    runCatching { out.writeText(lines.joinToString("\n")) }
                }
            })
            lines += "итог: персонажей ${result.persons.size}, мест ${result.places.size}, абзацев с находками ${result.paragraphs.size}, ${result.ms} мс, кусков ${result.chunks}"
            lines += "персонажи: " + result.persons.take(20).joinToString("; ") { "${it.name}×${it.count} [${it.forms.take(4).joinToString(", ")}]" }
            lines += "места: " + result.places.take(12).joinToString("; ") { "${it.name}×${it.count}" }
            lines += "json: " + GlinerEntities.toJson(result).toString().take(400)
        } catch (t: Throwable) {
            lines += "ОШИБКА ${t.javaClass.name}: ${t.message}"
        } finally {
            extractor.close()
        }
        out.writeText(lines.joinToString("\n"))
        Log.i(TAG, lines.lastOrNull() ?: "")
    }

    fun run(ctx: Context) {
        val out = File(ctx.filesDir, "gliner/probe-result.txt")
        val log = StringBuilder()
        fun note(line: String) {
            log.append(line).append('\n')
            out.parentFile?.mkdirs()
            runCatching { out.writeText(log.toString()) }
            Log.i(TAG, line)
        }
        try {
            note("start ${System.currentTimeMillis()}")
            val file = File(ctx.filesDir, "role-probe/paragraphs.txt")
            if (!file.exists()) {
                note("нет файла ${file.absolutePath}")
                return
            }
            val paragraphs = file.readLines().map { it.trim() }.filter { it.isNotEmpty() }
            note("абзацев ${paragraphs.size}, модель ${GlinerExtractor.modelFile(ctx).length()} байт")
            val started = SystemClock.elapsedRealtime()
            val extractor = GlinerExtractor.open(ctx)
            if (extractor == null) {
                note("модель не загружена: ${GlinerExtractor.modelFile(ctx).absolutePath}")
                return
            }
            val loadMs = SystemClock.elapsedRealtime() - started
            note("входы: " + extractor.inputTypes)
            val timings = ArrayList<Long>()
            var found = 0
            try {
                for ((i, paragraph) in paragraphs.withIndex()) {
                    val t0 = SystemClock.elapsedRealtime()
                    val entities = extractor.extract(paragraph)
                    timings.add(SystemClock.elapsedRealtime() - t0)
                    found += entities.size
                    note("p$i\t${timings.last()}ms\tкусков=${extractor.lastChunks}\t" + entities.joinToString("; ") {
                        "${it.field}='${it.text}' ${"%.2f".format(it.score)}"
                    })
                    if (i < 3) note("   статистика p$i: ${extractor.lastStats}")
                }
            } finally {
                extractor.close()
            }
            val total = SystemClock.elapsedRealtime() - started
            val avg = if (timings.isEmpty()) 0 else timings.sum() / timings.size
            note("итог\tабзацев=${paragraphs.size}\tсущностей=$found\tзагрузка=${loadMs}ms\tвсего=${total}ms\tсреднее=${avg}ms\tпикRSS=${peakRssMb()}МБ")
        } catch (t: Throwable) {
            note("ОШИБКА ${t.javaClass.name}: ${t.message}")
            t.stackTrace.take(8).forEach { note("  at $it") }
        }
    }

    private fun peakRssMb(): Int = runCatching {
        File("/proc/self/status").readLines()
            .firstOrNull { it.startsWith("VmHWM:") }
            ?.filter { it.isDigit() }
            ?.toInt()
            ?.div(1024) ?: 0
    }.getOrDefault(0)
}
