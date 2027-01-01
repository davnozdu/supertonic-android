package com.brahmadeo.supertonic.tts.llm

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiApiTest {
    private fun fails(response: String): String = try {
        GeminiApi.content(JSONObject(response)); throw AssertionError("must fail: $response")
    } catch (e: IllegalStateException) { if (e is LlmProviders.CloudOutputLimitException) "limit" else e.message.orEmpty() }

    @Test fun answerTextLeavesThoughtsOut() {
        assertEquals("{\"a\":1}", GeminiApi.content(JSONObject(
            """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"план","thought":true},{"text":"{\"a\":"},{"text":"1}"}]}}]}""")))
    }
    @Test fun blockedPromptAndStoppedAnswerAreClearErrors() {
        assertEquals("LLM Gemini отклонил запрос: PROHIBITED_CONTENT", fails("""{"promptFeedback":{"blockReason":"PROHIBITED_CONTENT"}}"""))
        assertEquals("LLM Gemini вернул пустой ответ", fails("""{}"""))
        assertTrue(fails("""{"candidates":[{"finishReason":"RECITATION"}]}""").startsWith("LLM Gemini прервал ответ: RECITATION"))
        assertEquals("LLM Gemini прервал ответ: SAFETY", fails("""{"candidates":[{"finishReason":"SAFETY","content":{"parts":[{"text":"{\"a\""}]}}]}"""))
        assertEquals("limit", fails("""{"candidates":[{"finishReason":"MAX_TOKENS","content":{"parts":[{"text":"план","thought":true}]}}]}"""))
        // A body never gets into the message: only an enum-like name.
        assertEquals("LLM Gemini отклонил запрос: OTHERSECRET", fails("""{"promptFeedback":{"blockReason":"other <secret>"}}"""))
    }
    @Test fun keyAndRegionErrorsAreAccessDenials() {
        val key = GeminiApi.errorMessage(400, """{"error":{"code":400,"message":"API key not valid. Please pass a valid API key.","status":"INVALID_ARGUMENT","details":[{"@type":"type.googleapis.com/google.rpc.ErrorInfo","reason":"API_KEY_INVALID"}]}}""")!!
        assertTrue(key.startsWith("API HTTP 400: Gemini отказал в доступе: ключ"))
        assertTrue(CloudErrors.accessDenied(key))
        val region = GeminiApi.errorMessage(400, """{"error":{"code":400,"message":"User location is not supported for the API use.","status":"FAILED_PRECONDITION"}}""")!!
        assertTrue(region.contains("в вашей стране"))
        assertTrue(CloudErrors.accessDenied(region))
        assertTrue(CloudErrors.accessDenied(GeminiApi.errorMessage(401, """{"error":{"code":"authentication","message":"x"}}""")!!))
        assertTrue(GeminiApi.errorMessage(404, "")!!.startsWith("API HTTP 404"))
        assertTrue(GeminiApi.errorMessage(402, null)!!.startsWith("API HTTP 402"))
        // The text never echoes the provider message.
        assertFalse(key.contains("Please pass"))
    }
    @Test fun otherErrorsKeepTheGenericTextAndStayRetryable() {
        assertNull(GeminiApi.errorMessage(400, """{"error":{"code":400,"message":"Invalid JSON payload","status":"INVALID_ARGUMENT"}}"""))
        assertNull(GeminiApi.errorMessage(429, """{"error":{"code":429,"status":"RESOURCE_EXHAUSTED"}}"""))
        assertNull(GeminiApi.errorMessage(503, "not json"))
        assertFalse(CloudErrors.accessDenied("API HTTP 429: лимит запросов; повторите позже"))
        assertFalse(CloudErrors.accessDenied("API HTTP 400"))
        assertTrue(CloudErrors.accessDenied("API HTTP 401: сервер отказал в доступе; проверьте ключ и разрешения аккаунта"))
    }
    @Test fun gemini3UsesDefaultTemperatureAndThinkingGetsHeadroom() {
        assertEquals(1.0, GeminiApi.temperature("gemini-3.5-flash", 0.0), 0.0)
        assertEquals(1.0, GeminiApi.temperature("models/gemini-4-argon", 0.6), 0.0)
        assertEquals(0.6, GeminiApi.temperature("gemini-2.5-flash", 0.6), 0.0)
        assertEquals(2400 + 4096, GeminiApi.outputTokens("gemini-3.8-flash", false, 2400))
        assertEquals(2400 + 1024, GeminiApi.outputTokens("gemini-3.5-flash-lite", false, 2400))
        assertEquals(2400 + 128, GeminiApi.outputTokens("gemini-2.5-pro", false, 2400))
        assertEquals(2400, GeminiApi.outputTokens("gemini-2.5-flash", false, 2400))
        assertEquals(2400, GeminiApi.outputTokens("gemini-3.8-flash", true, 2400))
        val config = GeminiApi.generationConfig("gemini-3.8-flash", false, 0.0, 96, JSONObject().put("type", "object"))
        assertEquals("LOW", config.getJSONObject("thinkingConfig").getString("thinkingLevel"))
        assertEquals("application/json", config.getString("responseMimeType"))
        assertFalse(GeminiApi.generationConfig("gemini-2.0-flash", false, 0.0, 96, null).has("responseMimeType"))
    }
    @Test fun modelListKeepsTextModelsOnly() {
        assertTrue(GeminiApi.textModel("gemini-3.5-flash"))
        assertTrue(GeminiApi.textModel("models/gemini-2.5-pro"))
        for (m in listOf("gemma-3-27b-it", "gemini-2.5-flash-preview-tts", "gemini-2.5-flash-image", "gemini-embedding-001",
                "gemini-2.5-flash-native-audio-latest", "gemini-live-2.5-flash-preview")) assertFalse(m, GeminiApi.textModel(m))
    }
    @Test fun onlyGeminiFourAndNewerContributeToSharedBase() {
        assertEquals(4, GeminiApi.major("models/gemini-4-argon"))
        assertEquals(3, GeminiApi.major("gemini-3.8-flash"))
        assertEquals(null, GeminiApi.major("gemma-3-27b-it"))
        assertTrue(GeminiApi.contributor("gemini-4-argon"))
        assertTrue(GeminiApi.contributor("models/gemini-5-flash"))
        assertFalse(GeminiApi.contributor("gemini-3.8-flash"))
        assertFalse(GeminiApi.contributor("gemini-2.5-pro"))
        assertFalse(GeminiApi.contributor("gemini-4-flash-tts"))
        assertFalse(GeminiApi.contributor(""))
    }
}
