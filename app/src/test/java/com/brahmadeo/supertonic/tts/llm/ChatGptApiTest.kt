package com.brahmadeo.supertonic.tts.llm

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatGptApiTest {
    @Test fun requestHasOnlyWhatThePlanTakes() {
        val body = ChatGptApi.request("gpt-6.2-luna", "Правила", "Текст", "none")
        assertEquals(setOf("model", "instructions", "store", "stream", "input", "reasoning"), body.keys().asSequence().toSet())
        assertFalse(body.getBoolean("store")); assertTrue(body.getBoolean("stream"))
        assertEquals("user", body.getJSONArray("input").getJSONObject(0).getString("role"))
        assertFalse(ChatGptApi.request("m", "s", "p", null).has("reasoning"))
    }

    @Test fun answerIsReadToItsEnd() {
        val out = StringBuilder()
        val reader = ChatGptApi.Reader { out.append(it) }
        listOf("event: response.output_text.delta", """data: {"type":"response.output_text.delta","delta":"При"}""", "",
            """data: {"type":"response.output_text.delta","delta":"вет"}""").forEach(reader::line)
        assertFalse(reader.done)
        reader.line("""data: {"type":"response.completed","response":{}}""")
        assertTrue(reader.done); assertEquals("Привет", out.toString())
        val failed = runCatching { reader.line("""data: {"type":"response.failed","response":{"error":{"code":"rate_limit_exceeded","message":"secret"}}}""") }
        assertEquals("API HTTP 429: лимит запросов; повторите позже", failed.exceptionOrNull()?.message)
        assertTrue(runCatching { reader.line("""data: {"type":"response.incomplete"}""") }.exceptionOrNull() is LlmProviders.CloudOutputLimitException)
    }

    @Test fun errorsKeepTheirCodes() {
        assertTrue(ChatGptApi.explain(429, """{"error":{"code":"subscription_sharing_usage_limit_exceeded"}}""").startsWith("API HTTP 402"))
        assertTrue(ChatGptApi.explain(403, """{"error":{"code":"subscription_sharing_user_not_eligible"}}""").startsWith("API HTTP 403"))
        assertTrue(ChatGptApi.explain(401, "").startsWith("API HTTP 401"))
        assertFalse("secret" in ChatGptApi.explain(400, """{"error":{"message":"secret"}}"""))
    }

    @Test fun modelsAndThinking() {
        val list = JSONObject("""{"models":[{"slug":"a-astra","visibility":"list"},{"slug":"a-terra","visibility":"list"},{"slug":"a-luna","visibility":"list"},{"slug":"x","visibility":"hide"}]}""")
        assertEquals(listOf("a-astra", "a-terra", "a-luna"), ChatGptApi.models(list))
        assertEquals("a-luna", ChatGptApi.model("") { emptyList() })
        assertEquals("a-astra", ChatGptApi.model("a-astra") { emptyList() })
        assertEquals("none", ChatGptApi.effort("a-luna", "none")); assertEquals("low", ChatGptApi.effort("a-sol", "none"))
        assertTrue(ChatGptApi.refuse("a-luna", "none", "API HTTP 400: x")); assertEquals("low", ChatGptApi.effort("a-luna", "none"))
        assertTrue(ChatGptApi.refuse("a-luna", "low", "API HTTP 400: x")); assertNull(ChatGptApi.effort("a-luna", "none"))
        assertFalse(ChatGptApi.refuse("a-luna", null, "API HTTP 400: x")); assertFalse(ChatGptApi.refuse("a-terra", "low", "API HTTP 500: x"))
    }

    @Test fun planIsOneOfTheClouds() {
        val c = LlmConfig(mode = LlmMode.CHATGPT, chatgptSigned = true, ollamaModel = "m")
        assertEquals("chatgpt", c.cloudOrder().first())
        assertTrue(c.cloudReady("chatgpt")); assertFalse(LlmConfig().cloudReady("chatgpt"))
        // Signed in, but not put into the queue: the plan is the last resort.
        assertEquals("chatgpt", c.copy(mode = LlmMode.AUTO, priority = listOf("ollama")).cloudOrder().last())
    }
}
