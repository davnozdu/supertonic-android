package com.brahmadeo.supertonic.tts.llm

/** Classification of the fixed cloud error texts made in [LlmProviders] (no Android, testable on the JVM). */
object CloudErrors {
    /** The server refused access and a retry will not help: wrong key, no rights, unknown model, or (Gemini)
     * a country Google does not serve (Gemini answers these with HTTP 400, see [GeminiApi.errorMessage]).
     * Such a provider is skipped for the rest of the job. */
    fun accessDenied(message: String): Boolean =
        Regex("^API HTTP (401|403|404)").containsMatchIn(message) || message.contains("отказал в доступе")
}
