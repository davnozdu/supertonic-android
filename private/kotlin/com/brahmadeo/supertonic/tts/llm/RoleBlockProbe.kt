package com.brahmadeo.supertonic.tts.llm

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File

/**
 * Diagnostics only: one block of numbered paragraphs is sent to the local Gemma 4 in a single request, and the
 * answer (who speaks each paragraph) is timed and written next to the input. The point is to measure the batch
 * prompt the cloud LLM is tested with, but on the phone and without any network.
 *
 * Input files in files/role-probe: paragraphs.txt (one paragraph per line) and cast.tsv
 * (id<TAB>name<TAB>gender<TAB>forms separated by comma). The answer goes to answer-<backend>.txt.
 */
object RoleBlockProbe {
    private const val TAG = "RoleBlockProbe"

    const val INSTRUCTION =
        "Ты размечаешь художественную прозу: для каждого пронумерованного абзаца определи, кто произносит " +
            "основную реплику. Обращение или упоминание персонажа внутри реплики НЕ значит, что говорит этот " +
            "персонаж; реплика в кавычках без тире — мысль того, кто её думает. " +
            "Ответ — только JSON-массив вида [{\"n\":1,\"speaker\":\"id\"}] без пояснений."

    fun run(ctx: Context, backend: String) {
        val dir = File(ctx.filesDir, "role-probe")
        dir.mkdirs()
        val paras = File(dir, "paragraphs.txt").readLines().map { it.trim() }.filter { it.isNotEmpty() }
        require(paras.isNotEmpty()) { "Нет абзацев для пробы" }
        val cast = File(dir, "cast.tsv").readLines().filter { it.isNotBlank() && !it.startsWith("#") }
        require(cast.isNotEmpty()) { "Нет каста для пробы" }

        val castText = cast.joinToString("\n") { row ->
            val f = row.split('\t')
            val id = f.getOrNull(0).orEmpty()
            val name = f.getOrNull(1).orEmpty()
            val gender = f.getOrNull(2).orEmpty()
            val forms = f.getOrNull(3).orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
            "- $id: $name, $gender" + if (forms.isEmpty()) "" else " (в тексте: ${forms.joinToString(", ")})"
        }
        val text = buildString {
            append("Персонажи:\n").append(castText).append("\n\nАбзацы:\n")
            paras.forEachIndexed { i, p -> append(i + 1).append(") ").append(p).append('\n') }
        }

        LocalModelDownload.engineOverride = backend
        try {
            val config = LlmSettings.load(ctx).copy(mode = LlmMode.LOCAL, gpu = backend == "gpu", localThinking = false)
            val tokens = 80 + paras.size * 45
            val started = SystemClock.elapsedRealtime()
            val answer = LlmProviders.localRaw(ctx, config, INSTRUCTION, text, deadlineMs = 900_000, tokens = tokens)
            val ms = SystemClock.elapsedRealtime() - started
            val out = File(dir, "answer-$backend.txt")
            runCatching { out.writeText(answer) }
            val numbers = Regex("\"n\"\\s*:\\s*(\\d+)").findAll(answer).map { it.groupValues[1].toInt() }.toList()
            Log.i(
                TAG,
                "backend=$backend paragraphs=${paras.size} promptChars=${text.length} ms=$ms " +
                    "answers=${numbers.size} distinct=${numbers.distinct().size} file=${out.name}"
            )
            Log.i(TAG, "ANSWER $answer")
        } finally {
            LocalModelDownload.engineOverride = null
        }
    }
}
