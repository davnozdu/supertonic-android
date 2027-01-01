package com.brahmadeo.supertonic.tts.llm

import android.content.Context
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.UUID

/** Requests paid by the user's own ChatGPT plan, the way OpenAI offers it to open-source apps («Sign in with ChatGPT»,
 * https://developers.openai.com/siwc/token-sharing-open-source). Skaz registers under its own name, so its share of the
 * limit is seen and set in ChatGPT's settings. The app sees neither the user's chats nor their password.
 * Blocking calls: never on the main thread. The session lies in the encrypted settings, apart from [LlmConfig], which
 * the settings screen saves whole. */
internal object ChatGptPlan {
    const val API = "https://api.openai.com/v1"
    /** Where the user sees and limits what the app spends. */
    const val USAGE = "https://chatgpt.com/settings/usage"
    private const val AUTH = "https://auth.openai.com/api/accounts"
    private const val DISCOVERY = "https://auth.openai.com/.well-known/openid-configuration"
    private const val CALLBACK = "/auth/callback"
    private const val PORT = 1455
    private const val USE = "chatgpt.tokens.use.direct"
    private val GONE = setOf("invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired", "refresh_token_invalidated", "refresh_token_reused")

    @Volatile private var app: Context? = null
    fun attach(context: Context) { app = context.applicationContext }

    private var saved: JSONObject
        get() = runCatching { JSONObject(LlmSettings.chatGptSession(requireNotNull(app))) }.getOrDefault(JSONObject())
        set(v) = LlmSettings.saveChatGptSession(requireNotNull(app), v.toString(), v.optString("access").isNotEmpty())

    fun account(): String = saved.optString("email")

    /** The whole sign-in. [open] shows OpenAI's page in the browser, which answers to a port of this phone only. */
    fun signIn(stopped: () -> Boolean, open: (String) -> Unit) {
        val before = saved
        val host = before.optString("host").ifEmpty { "urn:uuid:" + UUID.randomUUID() }
        saved = before.put("host", host)
        val known = before.optString("client")
        val state = secret(); val nonce = secret(); val verifier = secret()
        val local = InetAddress.getByName("127.0.0.1")
        (try { ServerSocket(PORT, 1, local) } catch (_: IOException) { ServerSocket(0, 1, local) }).use { server ->
            val back = "http://127.0.0.1:${server.localPort}$CALLBACK"
            val ask = mutableListOf("client_id" to known.ifEmpty { "dynamic_agent_client" }, "ext_agent_host_id" to host, "response_type" to "code",
                "redirect_uri" to back, "scope" to "openid profile email offline_access resource.invoke $USE", "resource" to API,
                "state" to state, "nonce" to nonce, "code_challenge" to url64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())),
                "code_challenge_method" to "S256")
            if (known.isEmpty()) ask += "agent_name_hint" to "Skaz"
            else before.optString("id").ifEmpty { null }?.let { ask += "id_token_hint" to it }
            open("$AUTH/authorize?" + form(ask))
            val answer = wait(server, state, stopped)
            when (answer["error"]) {
                null -> Unit
                "access_denied" -> error("Вы не дали разрешение")
                else -> error("ChatGPT отказал: ${answer["error_description"] ?: answer["error"]}")
            }
            val issued = answer["client_id"].orEmpty()
            check(known.isEmpty() || issued.isEmpty() || issued == known) { "Ответ пришёл для другого приложения" }
            val client = known.ifEmpty { issued }
            check(client.isNotEmpty() && client != "dynamic_agent_client") { "ChatGPT не завершил регистрацию" }
            val tokens = token("grant_type" to "authorization_code", "client_id" to client, "code" to answer["code"].orEmpty(),
                "code_verifier" to verifier, "redirect_uri" to back, "resource" to API)
            val claims = verified(tokens.optString("id_token"))
            val audience = claims.optJSONArray("aud")?.let { a -> (0 until a.length()).map(a::getString) } ?: listOf(claims.optString("aud"))
            check(claims.optString("nonce") == nonce && client in audience && claims.optString("iss").trimEnd('/') == "https://auth.openai.com" &&
                claims.optLong("exp") * 1000 > System.currentTimeMillis()) { "Вход не прошёл проверку" }
            val who = before.optString("sub")
            check(known.isEmpty() || who.isEmpty() || who == claims.optString("sub")) { "Это другой аккаунт ChatGPT" }
            check(USE in tokens.optString("scope").split(' ')) { "ChatGPT не разрешил использовать план" }
            saved = saved.put("client", client).put("sub", claims.optString("sub")).put("email", claims.optString("email"))
            keep(tokens)
        }
    }

    private fun wait(server: ServerSocket, state: String, stopped: () -> Boolean): Map<String, String> {
        server.soTimeout = 1000
        val until = System.currentTimeMillis() + 10 * 60_000
        while (System.currentTimeMillis() < until) {
            if (stopped()) throw java.util.concurrent.CancellationException("Вход отменён")
            val socket = try { server.accept() } catch (_: SocketTimeoutException) { continue }
            val path = socket.use {
                it.soTimeout = 5000
                val line = try { it.getInputStream().bufferedReader().readLine().orEmpty() } catch (_: IOException) { "" }
                val page = "<meta charset=utf-8><meta name=viewport content='width=device-width'><body style='font:20px sans-serif;padding:2em'>Готово. Вернитесь в приложение Skaz."
                try { it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nConnection: close\r\n\r\n$page".toByteArray()) } catch (_: IOException) { }
                line.split(' ').getOrElse(1) { "" }
            }
            // Another app of the phone may knock at the port: only the answer to this very sign-in counts.
            if (path.substringBefore('?') == CALLBACK) query(path.substringAfter('?', "")).let { if (it["state"] == state) return it }
        }
        error("Вход не завершён за 10 минут")
    }

    /** Ends the session at OpenAI too. The registration stays, so the next sign-in is one tap. */
    fun signOut() {
        val now = saved
        val refresh = now.optString("refresh")
        saved = now.apply { listOf("access", "refresh", "id", "until").forEach { remove(it) } }
        if (refresh.isEmpty()) return
        try {
            val end = JSONObject(read(DISCOVERY)).getString("revocation_endpoint")
            post(end, listOf("token" to refresh, "token_type_hint" to "refresh_token", "client_id" to now.optString("client")))
        } catch (e: Exception) {
            if (e is IOException || e is JSONException) error("На телефоне вы вышли, но OpenAI не ответил. Отключите Skaz в настройках ChatGPT")
            throw e
        }
    }

    /** A valid access token. A refresh token may be used once, so renewals go one at a time. */
    @Synchronized fun access(refused: String? = null): String {
        val now = saved
        val access = now.optString("access")
        check(access.isNotEmpty()) { "API HTTP 401: войдите в ChatGPT в настройках моделей" }
        // [refused]: the token the server has just turned down; another request may have renewed it already.
        if (access != refused && System.currentTimeMillis() < now.optLong("until") - 120_000) return access
        keep(token("grant_type" to "refresh_token", "client_id" to now.optString("client"), "refresh_token" to now.optString("refresh"), "resource" to API))
        return saved.getString("access")
    }

    private fun keep(tokens: JSONObject) {
        val now = saved.put("access", tokens.getString("access_token")).put("until", System.currentTimeMillis() + tokens.optLong("expires_in", 3600) * 1000)
        tokens.optString("refresh_token").ifEmpty { null }?.let { now.put("refresh", it) }
        tokens.optString("id_token").ifEmpty { null }?.let { now.put("id", it) }
        saved = now
    }

    private fun token(vararg fields: Pair<String, String>): JSONObject {
        val (code, text) = post("$AUTH/oauth/token", fields.toList())
        val json = runCatching { JSONObject(text) }.getOrDefault(JSONObject())
        if (code in 200..299) return json
        val error = json.optString("error").takeIf { !it.startsWith("{") }.orEmpty().ifEmpty { json.optJSONObject("error")?.optString("code").orEmpty() }
        if (fields.first().second == "refresh_token" && error in GONE) {
            saved = saved.apply { listOf("access", "refresh", "until").forEach { remove(it) } }
            error("API HTTP 401: вход в ChatGPT устарел, войдите снова в настройках моделей")
        }
        error("API HTTP $code: ChatGPT не ответил на вход")
    }

    /** The claims of an ID token signed by OpenAI. */
    private fun verified(jwt: String): JSONObject {
        val parts = jwt.split('.')
        check(parts.size == 3) { "ChatGPT не сообщил, кто вошёл" }
        val decode = Base64.getUrlDecoder()
        val head = JSONObject(String(decode.decode(parts[0])))
        check(head.optString("alg") == "RS256") { "Вход не прошёл проверку" }
        val keys = JSONObject(read(JSONObject(read(DISCOVERY)).getString("jwks_uri"))).getJSONArray("keys")
        val key = (0 until keys.length()).map(keys::getJSONObject).firstOrNull { it.optString("kid") == head.optString("kid") } ?: error("Вход не прошёл проверку")
        val public = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(BigInteger(1, decode.decode(key.getString("n"))), BigInteger(1, decode.decode(key.getString("e")))))
        val good = Signature.getInstance("SHA256withRSA").run { initVerify(public); update("${parts[0]}.${parts[1]}".toByteArray()); verify(decode.decode(parts[2])) }
        check(good) { "Вход не прошёл проверку" }
        return JSONObject(String(decode.decode(parts[1])))
    }

    private fun read(url: String): String = (URL(url).openConnection() as HttpURLConnection).run {
        connectTimeout = 10_000; readTimeout = 20_000
        try { inputStream.bufferedReader().use { it.readText() } } finally { disconnect() }
    }

    private fun post(url: String, fields: List<Pair<String, String>>): Pair<Int, String> = (URL(url).openConnection() as HttpURLConnection).run {
        connectTimeout = 10_000; readTimeout = 20_000
        requestMethod = "POST"; doOutput = true
        setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        try {
            outputStream.use { it.write(form(fields).toByteArray()) }
            val code = responseCode
            code to ((if (code < 400) inputStream else errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty())
        } finally { disconnect() }
    }

    private fun url64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun secret() = url64(ByteArray(48).also(SecureRandom()::nextBytes))
    private fun form(fields: List<Pair<String, String>>) = fields.joinToString("&") { (k, v) -> k + "=" + URLEncoder.encode(v, "UTF-8").replace("+", "%20") }
    private fun query(text: String): Map<String, String> = text.split('&').filter { '=' in it }
        .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
}

/** The form the plan takes: the Responses API, streamed, stored nowhere, without temperature and a limit of the answer. */
internal object ChatGptApi {
    /** What a model has refused («model/effort»): remembered, not asked each time. */
    private val refused: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** The models of the plan, for «выбирает Skaz». */
    @Volatile private var offered: List<String> = emptyList()

    fun models(list: JSONObject): List<String> {
        val a = list.optJSONArray("models") ?: return emptyList()
        return (0 until a.length()).map(a::getJSONObject).filter { it.optString("visibility") == "list" }.map { it.getString("slug") }.also { if (it.isNotEmpty()) offered = it }
    }

    /** The most economical of the quick ones: marks of stress and roles are many short requests out of one common limit. */
    fun light(models: List<String>): String? = listOf("luna", "mini", "terra").firstNotNullOfOrNull { kind -> models.firstOrNull { kind in it } } ?: models.firstOrNull()

    /** Для поздравлений и стихов: их мало, а слог слышен. Sol держит ритм и шутит (замер 1 января 2027: все строки ровные), Terra хромает, экономные хуже. */
    fun writer(models: List<String>): String? = listOf("sol", "terra").firstNotNullOfOrNull { kind -> models.firstOrNull { kind in it } } ?: light(models)

    fun model(chosen: String, ask: () -> List<String>): String = chosen.ifBlank { light(offered.ifEmpty(ask)) ?: error("План ChatGPT не предложил ни одной модели") }

    /** The wanted length of thinking or the next one the model has not refused; null leaves it to the model. */
    fun effort(model: String, wanted: String): String? = listOf(wanted, "low").distinct().firstOrNull {
        "$model/$it" !in refused && !(it == "none" && ("astra" in model || "sol" in model)) }
    /** True when the request is worth repeating with another length of thinking. */
    fun refuse(model: String, effort: String?, message: String) = effort != null && message.startsWith("API HTTP 400") && refused.add("$model/$effort")

    fun request(model: String, system: String, prompt: String, effort: String?): JSONObject = JSONObject().put("model", model)
        .put("instructions", system).put("store", false).put("stream", true)
        .put("input", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
        .apply { if (effort != null) put("reasoning", JSONObject().put("effort", effort)) }

    /** Reads the events of one answer. */
    class Reader(private val onText: (String) -> Unit) {
        var done = false; private set
        fun line(line: String) {
            if (!line.startsWith("data:")) return
            val event = try { JSONObject(line.substring(5).trim()) } catch (_: JSONException) { return }
            when (event.optString("type")) {
                "response.output_text.delta" -> onText(event.optString("delta"))
                "response.completed" -> done = true
                "response.incomplete" -> throw LlmProviders.CloudOutputLimitException()
                "response.failed" -> error(explain(500, event.optJSONObject("response")?.toString().orEmpty()))
                "error" -> error(explain(500, event.toString()))
            }
        }
    }

    /** A fixed text for what the server answered: its own words are never shown or logged. */
    fun explain(code: Int, body: String): String {
        val json = runCatching { JSONObject(body) }.getOrDefault(JSONObject())
        return when ((json.optJSONObject("error") ?: json).optString("code")) {
            "subscription_sharing_usage_limit_exceeded" -> "API HTTP 402: лимит плана ChatGPT для Skaz исчерпан; его видно в настройках ChatGPT, раздел «Использование»"
            "subscription_sharing_user_not_eligible" -> "API HTTP 403: ChatGPT не даёт использовать ваш план в Skaz; проверьте раздел «Использование» в его настройках"
            "subscription_sharing_usage_unavailable", "subscription_sharing_user_unavailable" -> "API HTTP 503: ChatGPT сейчас недоступен"
            "rate_limit_exceeded" -> "API HTTP 429: лимит запросов; повторите позже"
            else -> if (code == 401) "API HTTP 401: войдите в ChatGPT заново в настройках моделей" else "API HTTP $code: ChatGPT не выполнил запрос"
        }
    }
}
