package com.brahmadeo.supertonic.tts.llm

import org.json.JSONObject

/** Gemini API (generativelanguage.googleapis.com, v1beta): request shape, reply reading and error texts.
 * Provider bodies never reach the user or the logs as they are: only fixed texts and enum names are kept. */
object GeminiApi {
    /** Thinking that cannot be switched off (Gemini 3+ minimum level, 2.5 Pro minimum budget) shares
     * maxOutputTokens with the answer: «max_output_tokens applies to the combined total of thinking tokens and
     * output tokens» (ai.google.dev/gemini-api/docs/thinking). Without headroom a short JSON answer ends as
     * MAX_TOKENS with no text. */
    fun outputTokens(model: String, thinking: Boolean, tokens: Int): Int {
        val control = ThinkingPolicy.gemini(model, thinking) ?: return tokens
        if (thinking) return tokens
        val reserve = when (val v = control.value) {
            is Int -> v
            "MINIMAL" -> 1024
            "LOW" -> 4096
            else -> 0
        }
        return tokens + reserve
    }

    /** Gemini 3+: «we strongly recommend keeping the temperature parameter at its default value of 1.0 … Changing
     * the temperature (setting it below 1.0) may lead to unexpected behavior, such as looping or degraded
     * performance» (ai.google.dev/gemini-api/docs/gemini-3). Older models keep the requested value. */
    fun temperature(model: String, requested: Double): Double {
        val major = major(model) ?: return requested
        return if (major >= 3) 1.0 else requested
    }

    /** Major version of a Gemini model id: «gemini-4-argon» → 4, «models/gemini-3.1-pro» → 3, anything else → null. */
    fun major(model: String): Int? =
        Regex("^gemini-(\\d+)").find(model.lowercase().removePrefix("models/"))?.groupValues?.get(1)?.toIntOrNull()

    /** Gemini models whose markup may go to Skaz Cloud: text models of version 4 and newer (Ilya, 18.12.2026). */
    const val CONTRIBUTOR_MAJOR = 4

    fun contributor(model: String): Boolean = textModel(model) && (major(model) ?: 0) >= CONTRIBUTOR_MAJOR

    fun generationConfig(model: String, thinking: Boolean, temperature: Double, tokens: Int, schema: JSONObject?): JSONObject {
        val config = JSONObject().put("temperature", temperature(model, temperature))
            .put("maxOutputTokens", outputTokens(model, thinking, tokens))
        if (schema != null) config.put("responseMimeType", "application/json").put("responseJsonSchema", schema)
        ThinkingPolicy.gemini(model, thinking)?.let {
            config.put("thinkingConfig", JSONObject().put(it.field, it.value).put("includeThoughts", false))
        }
        return config
    }

    /** Answer text without thoughts. A blocked prompt, a stopped answer or an empty one is a clear error, not
     * «No value for candidates». */
    fun content(response: JSONObject): String {
        val candidate = response.optJSONArray("candidates")?.optJSONObject(0)
        if (candidate == null) {
            val reason = response.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
            throw IllegalStateException(if (reason.isNotEmpty()) "LLM Gemini отклонил запрос: ${enum(reason)}"
                else "LLM Gemini вернул пустой ответ")
        }
        val finish = candidate.optString("finishReason")
        if (finish == "MAX_TOKENS") throw LlmProviders.CloudOutputLimitException()
        val text = text(candidate)
        if (text.isBlank()) throw IllegalStateException(stopped(finish) ?: "LLM Gemini вернул пустой ответ")
        stopped(finish)?.let { throw IllegalStateException(it) }
        return text
    }

    /** Text of one candidate (a whole reply or one streamed piece), thoughts left out. */
    fun text(candidate: JSONObject): String {
        val parts = candidate.optJSONObject("content")?.optJSONArray("parts") ?: return ""
        return (0 until parts.length()).mapNotNull { parts.optJSONObject(it) }
            .filter { !it.optBoolean("thought") }.joinToString("") { it.optString("text") }
    }

    /** Error text for a finish reason that cut the answer, null for a normal end. */
    fun stopped(finish: String): String? = when (finish) {
        "", "STOP", "FINISH_REASON_UNSPECIFIED" -> null
        "MAX_TOKENS" -> null
        "RECITATION" -> "LLM Gemini прервал ответ: RECITATION (ответ совпал с известным текстом; так бывает с цитатами из книг)"
        else -> "LLM Gemini прервал ответ: ${enum(finish)}"
    }

    /** User text for an HTTP error, from the status and the error body (old Google format with status/details
     * and the newer snake_case code). Null — no Gemini-specific text, the caller's generic one applies.
     * Messages with «отказал в доступе» are treated like 401/403: a wrong key or a region Google does not serve
     * will not pass on a retry (see [CloudErrors.accessDenied]). */
    fun errorMessage(code: Int, body: String?): String? {
        val error = runCatching { JSONObject(body.orEmpty()).optJSONObject("error") }.getOrNull()
        val message = error?.optString("message").orEmpty().lowercase()
        val status = (error?.opt("status")?.toString().orEmpty() + " " + error?.opt("code")?.toString().orEmpty()).lowercase()
        val reasons = error?.optJSONArray("details")?.let { d ->
            (0 until d.length()).mapNotNull { d.optJSONObject(it)?.optString("reason")?.lowercase() }
        }.orEmpty()
        return when {
            "api_key_invalid" in reasons || "authentication" in status || code == 401 ||
                Regex("api key (not valid|expired|not found)").containsMatchIn(message) ->
                "API HTTP $code: Gemini отказал в доступе: ключ не принят; проверьте ключ в Google AI Studio"
            "location is not supported" in message || "not available in your country" in message ->
                "API HTTP $code: Gemini отказал в доступе: Google не обслуживает Gemini API в вашей стране или сети"
            code == 402 || "payment_required" in status ->
                "API HTTP 402: у Gemini закончились предоплаченные средства; пополните баланс в Google AI Studio"
            code == 403 ->
                "API HTTP 403: Gemini отказал в доступе: проект не подтверждён, без оплаты или ключ заблокирован"
            code == 404 -> "API HTTP 404: модель Gemini не найдена; выберите другую модель"
            "failed_precondition" in status ->
                "API HTTP $code: Gemini отказал в доступе: для проекта не выполнено условие (оплата или регион)"
            else -> null
        }
    }

    private fun enum(value: String) = value.uppercase().filter { it in 'A'..'Z' || it == '_' }.take(40).ifEmpty { "OTHER" }

    /** Text models only: Gemma, embedding, TTS, image, audio and live models do not take this request
     * (Gemma has no system instruction and JSON schema mode). */
    fun textModel(name: String): Boolean {
        val n = name.lowercase().removePrefix("models/")
        if (!n.startsWith("gemini-")) return false
        return listOf("-tts", "image", "embedding", "-live", "native-audio", "aqa", "robotics", "computer-use")
            .none { it in n }
    }

}
