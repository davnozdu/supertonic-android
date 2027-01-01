package com.brahmadeo.supertonic.tts.books.cloud

import android.os.SystemClock
import com.brahmadeo.supertonic.tts.llm.GeminiApi
import com.brahmadeo.supertonic.tts.llm.LlmConfig
import com.brahmadeo.supertonic.tts.llm.LlmProviders
import com.brahmadeo.supertonic.tts.llm.cloudOrder
import com.brahmadeo.supertonic.tts.llm.withCloudThinking
import org.json.JSONObject
import java.net.URI
import java.util.UUID

/** Authorize community contributions on the device. Provider credentials never reach Skaz Cloud. */
internal object CloudContributionAccess {
    private data class Evidence(val checkedAt: Long, val ready: Boolean)
    private val evidence = object : LinkedHashMap<String, Evidence>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Evidence>?) = size > 8
    }

    /** Only known hosted paths are eligible. DNS names that happen to be remote do not qualify.
     * Gemini qualifies only with a model of version 4 and newer ([GeminiApi.contributor]): older ones may still prepare
     * books on the phone, but their markup is not sent to the shared base. */
    private fun credentials(config: LlmConfig, provider: String): Pair<String, String>? = when (provider) {
        "deepseek" -> (config.deepseekModel to config.deepseekKey)
        "gemini" -> if (GeminiApi.contributor(config.geminiModel)) config.geminiModel to config.geminiKey else null
        "ollama" -> {
            val url = runCatching { URI(config.ollamaEndpoint) }.getOrNull()
            if (url?.scheme == "https" && url.host.equals("ollama.com", true) &&
                url.port in setOf(-1, 443) && url.userInfo == null && url.path.orEmpty().trimEnd('/').isEmpty() &&
                url.rawQuery == null && url.rawFragment == null) config.ollamaModel to config.ollamaKey else null
        }
        else -> null
    }?.takeIf { (model, key) -> model.isNotBlank() && key.isNotBlank() }

    fun configured(config: LlmConfig) = config.cloudOrder().any { credentials(config, it) != null }

    fun modelSource(config: LlmConfig, provider: String): CloudModelSource? =
        credentials(config, provider)?.first?.let { CloudModelSource.hosted(provider, it) }

    @Synchronized fun provider(config: LlmConfig, cancel: LlmProviders.CloudCancellation? = null): String? {
        for (provider in config.cloudOrder()) {
            cancel?.check()
            val (model, key) = credentials(config, provider) ?: continue
            val fingerprint = CloudLibraryClient.sha("$provider\u0000$model\u0000$key".encodeToByteArray())
            val now = SystemClock.elapsedRealtime()
            val previous = evidence[fingerprint]
            if (previous != null && now - previous.checkedAt < (if (previous.ready) 15 * 60_000L else 2 * 60_000L)) {
                if (previous.ready) return provider else continue
            }
            val nonce = UUID.randomUUID().toString().take(8)
            val ok = runCatching {
                if (provider == "deepseek" && !LlmProviders.deepSeekHasFunds(config, cancel)) return@runCatching false
                val response = LlmProviders.cloudRequest(config.withCloudThinking(false),
                    """Верни JSON {"probe":"$nonce"}.""", "Верни только JSON.",
                    JSONObject("""{"type":"object","properties":{"probe":{"type":"string"}},"required":["probe"]}"""),
                    // Модели Ollama с обязательным размышлением (gpt-oss: минимум «low») тратят токены ответа на мысли:
                    // при 96 токенах ответ может оборваться (done_reason=length), и платный участник считается «не подтверждён».
                    // Лимит — потолок, а не расход: короткий ответ без размышления стоит столько же.
                    gemini = provider == "gemini", tokens = 1024, deadlineMs = 20_000, cancellation = cancel, provider = provider)
                val from = response.indexOf('{')
                val end = response.lastIndexOf('}')
                from >= 0 && end > from && JSONObject(response.substring(from, end + 1)).optString("probe") == nonce
            }.getOrDefault(false)
            cancel?.check()
            evidence[fingerprint] = Evidence(SystemClock.elapsedRealtime(), ok)
            if (ok) return provider
        }
        return null
    }

}
