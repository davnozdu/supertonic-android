package com.brahmadeo.supertonic.tts.llm

import android.content.Context
import com.brahmadeo.supertonic.tts.cards.CardMaker
import com.brahmadeo.supertonic.tts.ruaccent.RuAccent2
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** Diagnostics only (SpeechDiagnosticsActivity --ez cloudProbe true): просьбы из cache/cloud-probe.json — [{system,prompt,schema,temperature}] —
 * уходят выбранному облаку, ответы и тот же текст с ударениями ложатся в cache/cloud-probe-out.json. Настройки не меняются. */
object CloudProbe {
    fun run(ctx: Context) {
        val out = File(ctx.cacheDir, "cloud-probe-out.json").apply { delete() }
        val asks = JSONArray(File(ctx.cacheDir, "cloud-probe.json").readText()); val (config, providers) = checkNotNull(CardMaker.writers(ctx))
        val pool = Executors.newFixedThreadPool(3)
        try {
            val made = (0 until asks.length()).map { i -> pool.submit<JSONObject> {
                val a = asks.getJSONObject(i); val started = System.currentTimeMillis()
                val level = a.optString("effort", config.chatgptEffort); val asked = config.copy(chatgptModel = a.optString("model").ifEmpty { config.chatgptModel }, chatgptThinking = if (a.has("effort")) level != "none" else config.chatgptThinking, chatgptEffort = level)
                val made = JSONObject(); val errors = StringBuilder()
                for (p in providers) try {
                    made.put("answer", LlmProviders.cloudRequest(asked, a.getString("prompt"), a.getString("system"), a.getJSONObject("schema"), p == "gemini", tokens = 3000, deadlineMs = 150_000,
                        cancellation = LlmProviders.CloudCancellation(), provider = p, temperature = a.optDouble("temperature", 0.7))).put("provider", p).put("model", if (p == "chatgpt") asked.chatgptModel else ""); break
                } catch (e: Exception) { errors.append(p).append(' ').append(e.message.orEmpty().take(60)).append("; ") }
                made.put("ms", System.currentTimeMillis() - started).put("error", errors.toString())
            } }.map { it.get() }
            for (m in made) runCatching { m.put("marked", RuAccent2.mark(ctx, JSONObject(m.getString("answer")).getString("text"), true) ?: "") }
            val part = File(out.path + ".part"); part.writeText(JSONObject().put("answers", JSONArray(made)).toString()); part.renameTo(out)
        } finally { pool.shutdownNow() }
    }
}
