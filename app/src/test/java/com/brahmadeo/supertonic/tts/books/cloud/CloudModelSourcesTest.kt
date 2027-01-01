package com.brahmadeo.supertonic.tts.books.cloud

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CloudModelSourcesTest {
    private val ollama = requireNotNull(CloudModelSource.hosted("ollama", "deepseek-v4.1-flash:cloud"))
    private val deepSeek = requireNotNull(CloudModelSource.hosted("deepseek", "deepseek-chat"))

    @Test fun onlySingleKnownModelQualifies() {
        val trace = CloudModelTrace()
        assertNull(trace.result("dialogue-v1"))
        trace.record(ollama)
        trace.record(ollama)
        assertEquals(CloudLayerSource(ollama, "dialogue-v1"), trace.result("dialogue-v1"))
        trace.record(deepSeek)
        assertNull(trace.result("dialogue-v1"))

        val cached = CloudModelTrace()
        cached.record(null)
        cached.record(ollama)
        assertNull(cached.result("dialogue-v1"))
        assertNull(CloudModelSource.hosted("ollama", "https://example.invalid"))
        assertEquals("google", CloudModelSource.hosted("gemini", "gemini-4-argon")?.provider)
        assertNull(CloudModelSource.hosted("apinex", "deepseek-chat"))
    }

    @Test fun headerDescribesOnlyChangedLayersAndUsesCatalogProviderId() {
        val sources = mapOf("dialogue" to CloudLayerSource(ollama, "dialogue-v1"),
            "text" to CloudLayerSource(deepSeek, "text-v1"))
        assertNull(CloudLayerSource.header(sources, emptySet()))
        val signed = JSONObject(requireNotNull(CloudLayerSource.header(sources, setOf("dialogue"))))
        assertEquals(listOf("dialogue"), signed.keys().asSequence().toList())
        val layer = signed.getJSONObject("dialogue")
        assertEquals("ollama-cloud", layer.getString("provider"))
        assertEquals("deepseek-v4.1-flash:cloud", layer.getString("model"))
        assertEquals("dialogue-v1", layer.getString("pipeline"))
    }

    @Test fun sourceHeaderAddsExactlyOneSignedLine() {
        val headers = mapOf("If-None-Match" to "*", "X-Skaz-Layers" to "text=28")
        val header = requireNotNull(CloudLayerSource.header(mapOf("text" to CloudLayerSource(deepSeek, "text-v1")), setOf("text")))
        val old = CloudDeviceSigner.canonical("PUT", "/v1/books/example", "token", "1", "nonce", "body", headers)
        assertEquals("skaz-sign-v1\nPUT\n/v1/books/example\ntoken\n1\nnonce\nbody\n\n*\ntext=28\n\n", old)
        assertEquals("$old\n$header", CloudDeviceSigner.canonical("PUT", "/v1/books/example", "token", "1", "nonce", "body",
            headers + (CloudLayerSource.HEADER to header)))
    }
}
