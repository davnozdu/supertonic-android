package com.brahmadeo.supertonic.tts.books.cloud

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.Deflater

internal class CloudLibraryClient(private val token: String, private val signer: CloudDeviceSigner = CloudDeviceSigner.standard,
                                  private val allowed: () -> Boolean) {
    companion object {
        const val ORIGIN = "https://skaz-cloud.davnozdu.workers.dev"
        const val LOOKUP_BATCH = 16
        private const val COMPRESSED = 512 * 1024
        private const val EXPANDED = 4 * 1024 * 1024
        @Volatile private var retryAt = 0L
        fun backoffRemainingMs() = (retryAt - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0)
        private val hash = Regex("[a-f0-9]{64}")
        private val name = Regex("[a-z][a-z0-9]*(?:[.-][a-z0-9]+)*")
        fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
        fun sha(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
        private fun InputStream.limited(max: Int): ByteArray = use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                require(n <= max - out.size()) { "Пакет разметки слишком велик" }
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
        fun pack(data: JSONObject): ByteArray {
            val out = ByteArrayOutputStream()
            object : GZIPOutputStream(out) {
                init { def.setLevel(Deflater.BEST_COMPRESSION) }
            }.use { it.write(data.toString().toByteArray(Charsets.UTF_8)) }
            return out.toByteArray()
        }
        fun decode(segments: Map<String, ByteArray>, supported: Set<String>): Map<String, JSONObject> {
            var remaining = EXPANDED
            return segments.filterKeys { it in supported }.mapValues { (_, gzip) ->
                val data = GZIPInputStream(gzip.inputStream()).limited(remaining)
                remaining -= data.size
                JSONObject(data.decodeToString())
            }
        }
    }

    class Failure(val status: Int) : Exception("Skaz Cloud HTTP $status")
    data class Layer(val bytes: Int, val sha: String)
    data class Revision(val key: String, val layers: Map<String, Layer>, val round: String?)
    data class Record(val active: Revision, val candidate: Revision?)

    private fun revision(json: JSONObject): Revision {
        val key = json.getString("revision")
        require(hash.matches(key))
        val manifest = json.getJSONObject("layers")
        require(manifest.length() in 1..16)
        val canonical = JSONObject()
        val layers = manifest.keys().asSequence().sorted().associateWith { layer ->
            require(layer.length <= 48 && name.matches(layer))
            val spec = manifest.getJSONObject(layer)
            val bytes = spec.getInt("bytes")
            val digest = spec.getString("sha256")
            require(bytes in 20..COMPRESSED && hash.matches(digest))
            canonical.put(layer, JSONObject().put("bytes", bytes).put("sha256", digest))
            Layer(bytes, digest)
        }
        require(layers.values.sumOf { it.bytes } <= COMPRESSED &&
            sha(canonical.toString().toByteArray(Charsets.UTF_8)) == key)
        return Revision(key, layers, json.optString("round").takeIf { it.isNotBlank() })
    }

    fun enroll() {
        call("PUT", "/v1/participants/self", mapOf("X-Skaz-Public-Key" to signer.publicKey()))
    }
    fun rotate(next: String) {
        require(hash.matches(next))
        call("PUT", "/v1/participants/rotate", mapOf("X-Skaz-Next-Token" to next))
    }

    private fun record(json: JSONObject) =
        Record(revision(json.getJSONObject("active")), json.optJSONObject("candidate")?.let(::revision))

    fun records(keys: List<String>): Map<String, Record?> {
        require(keys.size in 1..LOOKUP_BATCH && keys.size == keys.toSet().size && keys.all(hash::matches))
        val entries = JSONObject(call("GET", "/v1/books?keys=${keys.joinToString(",")}", limit = 128 * 1024)
            .decodeToString()).getJSONObject("books")
        require(entries.length() == keys.size && keys.all(entries::has))
        return keys.associateWith { key -> if (entries.isNull(key)) null else record(entries.getJSONObject(key)) }
    }

    fun active(key: String): Pair<Record, Map<String, ByteArray>>? {
        require(hash.matches(key))
        var metadata: Record? = null
        val body = try {
            call("GET", "/v1/books/$key/active", limit = COMPRESSED) { response ->
                val value = requireNotNull(response.getHeaderField("X-Skaz-Record"))
                require(value.length <= 8192)
                metadata = record(JSONObject(value))
            }
        } catch (failure: Failure) {
            if (failure.status == 404) return null
            throw failure
        }
        val result = requireNotNull(metadata)
        return result to unpack(body, result.active)
    }

    fun segments(key: String, revision: Revision): Map<String, ByteArray> {
        require(hash.matches(key))
        return unpack(call("GET", "/v1/books/$key/revisions/${revision.key}", limit = COMPRESSED), revision)
    }

    private fun unpack(body: ByteArray, revision: Revision): Map<String, ByteArray> {
        require(revision.layers.values.sumOf { it.bytes } == body.size)
        var offset = 0
        return revision.layers.mapValues { (_, spec) ->
            body.copyOfRange(offset, offset + spec.bytes).also {
                require(sha(it) == spec.sha) { "Не совпала контрольная сумма разметки" }
                offset += spec.bytes
            }
        }
    }


    fun submit(key: String, layers: Map<String, ByteArray>, active: Revision?,
               modelSources: Map<String, CloudLayerSource> = emptyMap()): String {
        require(hash.matches(key) && layers.isNotEmpty())
        val sorted = layers.toSortedMap()
        require(sorted.size <= 16 && sorted.values.sumOf { it.size } <= COMPRESSED)
        val header = sorted.entries.joinToString(",") { (id, value) -> "$id=${value.size}" }
        val etag = if (active == null) "If-None-Match" to "*" else "If-Match" to "\"${active.key}\""
        val body = ByteArrayOutputStream().apply { sorted.values.forEach { write(it) } }.toByteArray()
        val headers = mutableMapOf(etag, "Content-Type" to "application/octet-stream", "X-Skaz-Layers" to header)
        if (modelSources.isNotEmpty()) {
            val changed = modelSources.keys.filterTo(mutableSetOf()) { id ->
                sorted[id]?.let { active?.layers?.get(id)?.sha != sha(it) } == true
            }
            CloudLayerSource.header(modelSources, changed)?.let { headers[CloudLayerSource.HEADER] = it }
        }
        return JSONObject(call("PUT", "/v1/books/$key", headers, body).decodeToString()).getString("status")
    }

    fun vote(key: String, active: Revision, candidate: Revision, verdict: String) {
        require(hash.matches(key))
        val report = JSONObject().put("base", active.key).put("round", requireNotNull(candidate.round))
            .put("verdict", verdict)
        call("PUT", "/v1/books/$key/revisions/${candidate.key}/vote",
            mapOf("Content-Type" to "application/json"), report.toString().encodeToByteArray())
    }

    private fun call(method: String, path: String, headers: Map<String, String> = emptyMap(),
                     body: ByteArray? = null, limit: Int = 16 * 1024,
                     onHeaders: (HttpURLConnection) -> Unit = {}): ByteArray {
        check(allowed()) { "Облачная база отключена" }
        if (backoffRemainingMs() > 0) throw Failure(429)
        val connection = (URL(ORIGIN + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 4000
            readTimeout = 5000
            instanceFollowRedirects = false
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("User-Agent", "Skaz-Android/" + com.brahmadeo.supertonic.tts.BuildConfig.VERSION_NAME)
            headers.forEach { (key, value) -> setRequestProperty(key, value) }
            if (method == "PUT") signer.headers(method, path, token, headers, body)
                .forEach { (key, value) -> setRequestProperty(key, value) }
        }
        try {
            if (body != null) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            if (status == 429) {
                val seconds = connection.getHeaderField("Retry-After")?.toLongOrNull()?.coerceIn(1, 120) ?: 900
                retryAt = android.os.SystemClock.elapsedRealtime() + seconds * 1000
            }
            if (status !in 200..299) throw Failure(status)
            onHeaders(connection)
            return connection.inputStream.limited(limit)
        } finally {
            connection.disconnect()
        }
    }
}
