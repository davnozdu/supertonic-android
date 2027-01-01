package com.brahmadeo.supertonic.tts.cards

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.brahmadeo.supertonic.tts.llm.LlmProviders
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Облачный голос открыток (fish.audio). Выключен, пока человек сам не включит и не впишет свой ключ. Ключ зашифрован в Android
 * Keystore и уходит только в заголовке на api.fish.audio. Книги этим голосом не читаются.
 */
internal object FishAudio {
    /** Неизвестное имя модели сервис молча читает платной S3 Pro, поэтому имена только отсюда. */
    enum class Model(val id: String, val title: String) {
        FAST("s2.1-pro-free", "S2.1 Pro, бесплатно, быстро"),
        BEST("s3-pro-free", "S3 Pro, бесплатно, ждать минуты"),
        PAID("s3-pro", "S3 Pro, платно, быстро")
    }
    /** [own]: голос, сделанный хозяином ключа по записи человека. */
    data class Voice(val id: String, val title: String, val own: Boolean, val sex: String = "", val tags: Set<String> = emptySet()) {
        /** Низкие и спокойные голоса сервиса почти не меняют интонацию, даже когда просят радоваться: на празднике звучат мрачно. */
        val flat get() = "calm" in tags || "deep" in tags
        val about get() = listOfNotNull(title, if ("middle-aged" in tags) "взрослый" else if ("young" in tags) "молодой" else null,
            if (own) null else if ("energetic" in tags) "живой" else if (flat) "спокойный, без эмоций" else null).joinToString(", ")
        val key get() = "$PREFIX$id" }
    class Problem(message: String, val retry: Boolean = false) : Exception(message)

    private const val API = "https://api.fish.audio"
    private const val ENABLED = "fish_audio"; private const val KEY = "fish_audio_key"; private const val MODEL = "fish_audio_model"
    private const val KNOWN = "fish_audio_known"
    const val PREFIX = "fish:"
    private const val ALIAS = "skaz-fish-audio"
    /** Автор «Fish Official». */
    private const val OFFICIAL = "d8b0991f96b44e489422ca2ddf0bd31d"
    /** Голос языка для «Автоматически». */
    private val auto = mapOf("ru" to ("7adab54c80d34cba8c11463ab1502c9a" to "Мария"), "de" to ("b5b77e8422b948efbf13be1e567a406c" to "Amelie"),
        "nl" to ("fa6dc2d97c7c43a1be30879e7fe8b650" to "Sanne"), "en" to ("933563129e564b19a115bedd57b7406a" to "Sarah"),
        "uk" to ("a34ffe8852f34de59f198630ffe641e1" to "Соломія"), "fr" to ("bdfbdcb27253419ba7e0746af7a154f8" to "Clémence"),
        "es" to ("3f065d660212478a9c697fa965b4d098" to "Carmen"), "it" to ("ef02f46e6a7540759f9d767d7e22c2e5" to "Chiara"),
        "pl" to ("ebd78f5f61154a2b9586d78e1ce03650" to "Zuzanna"), "cs" to ("51dadb4f7cb4415e9ed3e6a5dfc11a98" to "Eliška"),
        "tr" to ("c006808fee7148e5b7f8586f0a341ddf" to "Aylin"))
    /** Живой голос для поздравления и тоста; сказку читает [auto]. */
    private val lively = "6d23d3209d6849e0b24ddae6f734afe9" to "Екатерина"
    fun auto(language: String, festive: Boolean = false): Voice = if (festive && language == "ru") Voice(lively.first, lively.second, false) else (auto[language] ?: auto.getValue("en")).let { Voice(it.first, it.second, false) }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("SupertonicPrefs", 0)
    fun enabled(ctx: Context) = prefs(ctx).getBoolean(ENABLED, false)
    fun setEnabled(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean(ENABLED, on).apply()
    fun hasKey(ctx: Context) = prefs(ctx).getString(KEY, "").orEmpty().isNotEmpty()
    fun ready(ctx: Context) = enabled(ctx) && hasKey(ctx)
    fun model(ctx: Context) = Model.entries.firstOrNull { it.id == prefs(ctx).getString(MODEL, "") } ?: Model.FAST
    fun setModel(ctx: Context, m: Model) = prefs(ctx).edit().putString(MODEL, m.id).apply()
    /** Голос из просьбы. Незнакомый номер считаем сделанным по человеку: тогда в конце прозвучит фраза о программе. */
    fun voice(ctx: Context, key: String): Voice? {
        val id = key.removePrefix(PREFIX)
        if (!key.startsWith(PREFIX) || !id.matches(Regex("[a-f0-9]{32}"))) return null
        return Voice(id, "", id != lively.first && auto.values.none { it.first == id } && id !in prefs(ctx).getStringSet(KNOWN, emptySet()).orEmpty())
    }

    private fun secret(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return (store.getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    @Synchronized fun key(ctx: Context): String = runCatching {
        val parts = prefs(ctx).getString(KEY, "").orEmpty().split(':')
        if (parts.size != 2) return ""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
        String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
    }.getOrDefault("")
    @Synchronized fun saveKey(ctx: Context, value: String) {
        val edit = prefs(ctx).edit()
        if (value.isBlank()) edit.remove(KEY) else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, secret()) }
            edit.putString(KEY, Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(cipher.doFinal(value.trim().toByteArray()), Base64.NO_WRAP))
        }
        check(edit.commit())
    }

    private fun open(key: String, path: String, timeoutMs: Int): HttpURLConnection {
        if (key.isBlank() || key.any { it.code !in 33..126 }) throw Problem("Проверьте ключ Fish Audio")
        return (URL(API + path).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000; readTimeout = timeoutMs; instanceFollowRedirects = false
            setRequestProperty("Authorization", "Bearer $key"); setRequestProperty("User-Agent", "Skaz-Android")
        }
    }
    private fun check(c: HttpURLConnection) {
        when (val code = c.responseCode) {
            200 -> return
            401, 403 -> throw Problem("Fish Audio не принял ключ")
            402 -> throw Problem("На счёте Fish Audio нет денег для этой модели")
            400, 404 -> throw Problem("Fish Audio не нашёл выбранный голос или не принял текст")
            429 -> throw Problem("Fish Audio просит подождать", true)
            else -> throw Problem("Fish Audio не отвечает ($code)", code >= 500)
        }
    }

    /** Голоса самого сервиса для [language] и свои. В общем каталоге лежат копии артистов, политиков и пробы посторонних людей: их не показываем. */
    fun voices(ctx: Context, key: String, language: String): List<Voice> {
        fun page(query: String, own: Boolean): List<Voice> {
            val c = open(key, "/model?page_size=50&sort_by=task_count&$query", 20_000)
            try {
                check(c)
                val items = JSONObject(c.inputStream.bufferedReader().use { it.readText() }).getJSONArray("items")
                return (0 until items.length()).map { items.getJSONObject(it) }.filter { it.optString("type", "tts") == "tts" }.map {
                    val tags = it.optJSONArray("tags").toString()
                    val sex = if (own) "свой" else if ("\"female\"" in tags) "женский" else if ("\"male\"" in tags) "мужской" else ""
                    val name = it.optString("title").trim().let { t -> if (own) t else t.substringBefore(' ') }.take(60)
                    Voice(it.getString("_id"), if (sex.isEmpty()) name else "$name, $sex", own, when (sex) { "женский" -> "f"; "мужской" -> "m"; else -> "" },
                        it.optJSONArray("tags")?.let { a -> (0 until a.length()).map { n -> a.optString(n) }.toSet() }.orEmpty())
                }
            } finally { c.disconnect() }
        }
        return page("self=true", true) + page("author_id=$OFFICIAL&source=voice_design&language=$language", false).also { found ->
            val known = prefs(ctx).getStringSet(KNOWN, emptySet()).orEmpty()
            if (!known.containsAll(found.map { it.id })) prefs(ctx).edit().putStringSet(KNOWN, known + found.map { it.id }).apply()
        }
    }

    class Speech(val pcm: ByteArray, val words: List<FishText.Word>)

    /** Один запрос: звук 44,1 кГц моно и время каждого слова. Ответ идёт потоком SSE. */
    fun speak(key: String, model: Model, voice: String, language: String, text: String, stop: LlmProviders.CloudCancellation): Speech {
        val c = open(key, "/v1/tts/stream/with-timestamp", 200_000)
        try {
            stop.attach(c)
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty("model", model.id)
            val body = JSONObject().put("text", text).put("reference_id", voice).put("language", language).put("format", "pcm")
                .put("sample_rate", CardMixer.RATE).put("latency", "normal")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            check(c)
            val pcm = ByteArrayOutputStream(); val chunks = sortedMapOf<Int, List<FishText.Word>>()
            c.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) if (line.startsWith("data:")) {
                    stop.check()
                    val e = JSONObject(line.substring(5))
                    pcm.write(Base64.decode(e.optString("audio_base64"), Base64.DEFAULT))
                    if (pcm.size() > CardMixer.RATE * 2 * 600) throw Problem("Fish Audio прислал слишком длинный звук")
                    val segments = e.optJSONObject("alignment")?.optJSONArray("segments") ?: continue
                    val offset = e.optDouble("chunk_audio_offset_sec", 0.0)
                    // Каждый новый снимок куска заменяет прежний.
                    chunks[e.optInt("chunk_seq")] = (0 until segments.length()).map { segments.getJSONObject(it) }
                        .map { FishText.Word(it.optString("text"), offset + it.optDouble("start"), offset + it.optDouble("end")) }
                }
            }
            if (pcm.size() < CardMixer.RATE / 5) throw Problem("Fish Audio прислал пустой звук", true)
            return Speech(pcm.toByteArray(), chunks.values.flatten())
        } finally { stop.detach(c); c.disconnect() }
    }
}
