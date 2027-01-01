package com.brahmadeo.supertonic.tts.books.cloud

import org.json.JSONObject

internal data class CloudModelSource(val provider: String, val model: String) {
    companion object {
        private val modelId = Regex("[A-Za-z0-9][A-Za-z0-9._+@-]*(?:[:/][A-Za-z0-9][A-Za-z0-9._+@-]*){0,3}")

        fun hosted(provider: String, model: String): CloudModelSource? {
            val catalogId = when (provider) {
                "deepseek" -> "deepseek"
                "ollama" -> "ollama-cloud"
                // Skaz Cloud сверяет модели с каталогом Models.dev, где Gemini API числится как «google».
                "gemini" -> "google"
                else -> return null
            }
            return if (model.length <= 128 && modelId.matches(model)) CloudModelSource(catalogId, model) else null
        }
    }
}

/** One preparation stage. A layer needs a single known cloud source for its model answers. */
internal class CloudModelTrace {
    private var source: CloudModelSource? = null
    private var uncertain = false

    fun record(answer: CloudModelSource?) {
        if (answer == null || (source != null && answer != source)) uncertain = true
        else source = answer
    }

    fun result(pipeline: String): CloudLayerSource? =
        if (uncertain) null else source?.let { CloudLayerSource(it, pipeline) }
}

internal data class CloudLayerSource(val model: CloudModelSource, val pipeline: String) {
    companion object {
        const val HEADER = "X-Skaz-Model-Sources"

        fun header(sources: Map<String, CloudLayerSource>, changed: Set<String>): String? {
            val json = JSONObject()
            for ((layer, source) in sources.toSortedMap()) if (layer in changed) {
                json.put(layer, JSONObject().put("provider", source.model.provider)
                    .put("model", source.model.model).put("pipeline", source.pipeline))
            }
            return if (json.length() == 0) null else json.toString().takeIf { it.length <= 2048 }
        }
    }
}
