package com.brahmadeo.supertonic.tts.ambience

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

/** Preparation-only lookup. No API calls from playback, sync or UI; reusable AAC and credits in one index. */
object FreesoundBank {
    private const val MAX_AUDIO = 8 * 1024 * 1024
    /** Сколько найденных записей качать одновременно. */
    private const val PARALLEL = 3
    private const val DAY = 86_400_000L
    /** После сбоя загрузки или подготовки (сеть, нехватка памяти, 429 у CDN) то же место снова ищется через час,
     * а не через сутки: это не «подходящей записи нет». */
    private const val RETRY = 3_600_000L
    private var lastSearch = 0L
    @Volatile private var blockedUntil = 0L
    private val lock = Any()

    /** Запросы идут в несколько потоков (пользователь проверил: сервис держит до 12 сразу). Темп — не чаще
     * одного старта в 1,1 с, поэтому потоки не зовут API одновременно, но ждут ответа параллельно. */
    private fun pace() {
        val wait = synchronized(lock) {
            val now = System.nanoTime() / 1_000_000
            val w = (1100 - (now - lastSearch)).coerceAtLeast(0)
            lastSearch = now + w
            w
        }
        if (wait > 0) Thread.sleep(wait)
    }

    private fun remember(context: Context, key: String, value: JSONObject) {
        synchronized(lock) {
            val db = read(context)
            db.put(key, value)
            save(context, db)
        }
    }
    private fun root(context: Context) = File(context.filesDir, "freesound-bank")
    private fun index(context: Context) = File(root(context), "index.json")
    private fun read(context: Context) = runCatching { JSONObject(index(context).readText()) }.getOrDefault(JSONObject())
    private fun save(context: Context, json: JSONObject) {
        root(context).mkdirs()
        val part = File(root(context), "index.json.part"); part.writeText(json.toString()); check(part.renameTo(index(context)))
    }
    private fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    fun remove(context: Context) { synchronized(lock) { root(context).deleteRecursively() } }
    @Synchronized fun credentialsChanged() { blockedUntil = 0L }
    fun bytes(context: Context) = root(context).listFiles()?.sumOf { it.length() } ?: 0L

    /** [allowNetwork] is true only during book preparation. Cached audio still requires the opt-in switch. */
    private val lookups = java.util.concurrent.ConcurrentHashMap<String, Any>()
    fun find(context: Context, kind: String, prompt: String, event: Boolean,
                           allowNetwork: Boolean = false, cancelled: () -> Boolean = { false }, music: Boolean = false): File? {
        return synchronized(lookups.getOrPut("$event|$music|$kind|${prompt.trim().lowercase()}") { Any() }) {
            findLocked(context, kind, prompt, event, allowNetwork, cancelled, music)
        }
    }

    private fun findLocked(context: Context, kind: String, prompt: String, event: Boolean,
                           allowNetwork: Boolean, cancelled: () -> Boolean, music: Boolean): File? {
        if (!FreesoundSettings.enabled(context) || cancelled()) return null
        val key = hash(if (music) "music-v5|${prompt.trim().lowercase()}" else "v7|$event|$kind|${prompt.trim().lowercase()}")
        val db = read(context); val row = db.optJSONObject(key)
        row?.optString("file")?.takeIf { it.matches(Regex("[a-f0-9]+\\.m4a")) }?.let { name ->
            val file = AudioCacheStore.resolve(context, File(root(context), name))
            val eventFits = !event || music || FreesoundMatch.event(kind, row.optString("title"), tags(row), prompt)
            val sceneFits = event || music || OpenBankMatch.scenesOnline(prompt, listOf(OpenBankMatch.Scene(
                name, OpenBankMatch.concepts(row.optString("title") + " " + tags(row).joinToString(" ")),
                BankText.tokens(tags(row).joinToString(" ")), row.optString("title"), row.optDouble("seconds", 30.0)))).isNotEmpty()
            if (file.isFile && file.length() > 0 && eventFits && sceneFits) {
                SoundCache.touch(context, file); return file
            }
        }
        if (!allowNetwork || System.currentTimeMillis() < blockedUntil) return null
        if (row != null && row.optString("status") == "no_confident_match" &&
            System.currentTimeMillis() - row.optLong("checked") < DAY) return null
        if (row != null && row.optString("status") == "retry_later" &&
            System.currentTimeMillis() - row.optLong("checked") < RETRY) return null
        val apiKey = FreesoundSettings.key(context).takeIf { it.isNotBlank() } ?: return null
        val query = if (music) MusicMatch.query(prompt) ?: return null else if (event) FreesoundMatch.queries(kind, prompt).first() else {
            // Место, а не погода: раньше «wind at the window» давал запрос «wind ambience» и комната не находилась.
            OpenBankMatch.sceneQuery(prompt)
        }
        // Верхняя граница та же, что принимает FreesoundAudio.prepare (событие ≤ 30 с, место ≤ 90 с). Раньше место
        // искалось до 120 с, а выбор начинается с самых длинных: телефон качал по 2,5 МБ и выбрасывал их
        // («Failed requirement»), для следующего места — те же снова («Идиот», 11 ноября: 61 из 76 загрузок).
        val filter = "duration:[${if (event) "0.4 TO 30" else "8 TO 90"}]"
        try {
            val queries = if (event && !music) FreesoundMatch.queries(kind, prompt) else listOf(query)
            val found = linkedMapOf<Long, JSONObject>()
            for (q in queries) {
                pace()
                if (!FreesoundSettings.enabled(context) || cancelled() || System.currentTimeMillis() < blockedUntil) return null
                val params = mapOf("query" to q, "filter" to filter, "page_size" to "40", "sort" to "score",
                    "fields" to "id,name,description,tags,username,license,previews,duration")
                    .entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
                val response = fetch("https://freesound.org/apiv2/search/?$params", apiKey, 1024 * 1024)
                val page = JSONObject(String(response, Charsets.UTF_8)).getJSONArray("results")
                for (i in 0 until page.length()) {
                    val item = page.getJSONObject(i)
                    found.putIfAbsent(item.getLong("id"), item)
                }
                // Only expand if the precise query failed. Three usable candidates are enough for downloading.
                if (!event || music || found.values.count { s ->
                    FreesoundMatch.allowedLicense(s.optString("license")) &&
                        FreesoundMatch.event(kind, s.optString("name"), tags(s), prompt)
                } >= PARALLEL) break
            }
            val results = org.json.JSONArray(found.values.toList())
            val min = if (event) 0.4 else OpenBankMatch.MIN_SCENE_SECONDS
            val candidates = (0 until results.length()).map { results.getJSONObject(it) }.filter { s ->
                FreesoundMatch.allowedLicense(s.optString("license")) && s.optDouble("duration") >= min &&
                    s.optDouble("duration") <= (if (event) 30.0 else 90.0)
            }
            // Порядок предпочтения: у места — сначала записи длиной от 30 с (варианты не режутся в хвост),
            // затем короткие, но не меньше рабочего минимума.
            val order: List<JSONObject> = if (music) {
                candidates.filter { s -> MusicMatch.matches(prompt, s.optString("name"), s.optString("description"), tags(s)) }
            } else if (event) {
                candidates.filter { s -> FreesoundMatch.event(kind, s.optString("name"), tags(s), prompt) }
            } else {
                val scenes = candidates.map { s -> OpenBankMatch.Scene(s.getLong("id").toString(),
                    OpenBankMatch.concepts(s.optString("name") + " " + tags(s).joinToString(" ")),
                    BankText.tokens(tags(s).joinToString(" ")), s.optString("name"), s.optDouble("duration")) }
                // Сначала строгие правила своей базы, затем послабление для сети: комнату онлайн искать можно.
                // Сохраняем порядок релевантности из OpenBankMatch, предпочитая записи длиной >= 30 с (чтобы варианты не резались).
                OpenBankMatch.scenesOnline(prompt, scenes)
                    .mapNotNull { id -> candidates.firstOrNull { it.getLong("id").toString() == id } }
                    .sortedByDescending { it.optDouble("duration") >= 30.0 }
            }
            if (order.isEmpty()) {
                remember(context, key, JSONObject().put("checked", System.currentTimeMillis())
                    .put("status", "no_confident_match"))
                return null
            }
            // Если находка не годится (слишком короткая, битая, не скачалась) — поиск продолжается следующей.
            // Первые записи качаются одновременно (сеть ждёт, а не считает): медленная или зависшая не держит
            // остальные, а выбор по-прежнему идёт в порядке предпочтения.
            val picks = order.take(PARALLEL)
            // Запись уже скачана и подготовлена для другого места («Room Tone Stairs» в «Идиоте» выбрана для 15 комнат
            // и каждый раз качалась заново): то же место получает ссылку на готовый файл, без скачивания.
            reuse(context, key, prompt, kind, picks, event, music)?.let { return it }
            val pool = java.util.concurrent.Executors.newFixedThreadPool(picks.size) { r -> Thread(r, "freesound-get").apply { isDaemon = true } }
            val downloads = picks.map { selected -> pool.submit<File> { download(context, selected, cancelled) } }
            // Сбой не по содержанию записи (сеть, память, отмена) не даёт права запомнить «подходящей нет» на сутки.
            var failed = false
            var stopped = false
            try {
            for ((index, selected) in picks.withIndex()) {
                if (cancelled() || !FreesoundSettings.enabled(context)) { stopped = true; break }
                var file: File? = null
                try {
                    val source = try { downloads[index].get() } catch (e: java.util.concurrent.ExecutionException) { throw (e.cause ?: e) }
                    file = try { convert(context, source, selected, event, music, cancelled) } finally { source.delete() }
                    val seconds = AudioDuration.of(file)
                    if (seconds < min) {
                        Log.w("Ambience", "found clip is ${"%.1f".format(seconds)} s, under $min s: " +
                            "${selected.optString("name")}; next")
                        file.delete(); continue
                    }
                    val output = File(root(context), "$key.m4a")
                    check(file.renameTo(output)) { "rename " + output.name }
                    val credit = JSONObject().put("file", output.name).put("kind", kind).put("prompt", prompt).put("event", event)
                        .put("music", music).put("id", selected.getLong("id")).put("title", selected.getString("name"))
                        .put("author", selected.getString("username")).put("license", selected.getString("license"))
                        .put("source_url", "https://freesound.org/s/${selected.getLong("id")}/")
                        .put("description", selected.optString("description")).put("tags", selected.optJSONArray("tags")).put("checked", System.currentTimeMillis())
                        .put("seconds", seconds)
                        .put("changes", "Event window selection where applicable; loudness normalization; AAC encoding")
                    val stored = AudioCacheStore.store(context, output, output, move = true)
                    remember(context, key, credit)
                    // Всё найденное в облаке остаётся у нас с пометками: в следующий раз ищем у себя, а не в сети.
                    CloudBank.record(context, stored,
                        channel = if (music) "music" else if (event) "event" else "scene",
                        kind = kind, request = prompt, title = selected.getString("name"),
                        description = selected.optString("description"), tags = tags(selected),
                        license = selected.getString("license"), author = selected.getString("username"),
                        url = credit.getString("source_url"), seconds = seconds)
                    Log.i("Ambience", "Freesound cached id=${selected.getLong("id")} event=$event music=$music " +
                        "(${"%.1f".format(seconds)} s)")
                    SoundCache.touch(context, stored)
                    return stored
                } catch (e: InterruptedException) {
                    file?.delete(); throw e
                } catch (e: Exception) {
                    file?.delete()
                    failed = true
                    Log.w("Ambience", "found clip rejected: ${e.javaClass.simpleName}: ${e.message}; next")
                    // Сеть пропала — остальные записи тоже не скачаются: выходим, место сгенерируется.
                    if (e is java.net.UnknownHostException || e is java.net.ConnectException) break
                }
            }
            } finally {
                pool.shutdown()
                // Неиспользованные загрузки досчитываются в фоне и удаляют свои временные файлы — выбор их не ждёт.
                Thread { for (d in downloads) runCatching { d.get(90, java.util.concurrent.TimeUnit.SECONDS)?.delete() } }
                    .apply { isDaemon = true; name = "freesound-cleanup" }.start()
            }
            if (stopped || cancelled()) return null
            remember(context, key, JSONObject().put("checked", System.currentTimeMillis())
                .put("status", if (failed) "retry_later" else "no_confident_match"))
            return null
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            // Таймаут не блокирует остальные места: не отвечает одна запись — идём к следующей сразу.
            // Общая пауза остаётся только у настоящего ограничения скорости (429, Retry-After в fetch()).
            Log.w("Ambience", "Freesound unavailable: ${e.javaClass.simpleName}: ${e.message}; next place")
            return null
        }
    }

    /** Готовый файл одной из [picks] (по номеру записи Freesound, с теми же [event]/[music]) — для места [key]. */
    private fun reuse(context: Context, key: String, prompt: String, kind: String, picks: List<JSONObject>,
                      event: Boolean, music: Boolean): File? {
        val db = read(context)
        val rows = db.keys().asSequence().mapNotNull { db.optJSONObject(it) }.toList()
        for (selected in picks) {
            val id = selected.getLong("id")
            val made = rows.firstOrNull { r ->
                r.optLong("id") == id && r.optBoolean("event") == event && r.optBoolean("music") == music &&
                    r.optString("file").matches(Regex("[a-f0-9]+\\.m4a")) && AudioCacheStore.resolve(context, File(root(context), r.optString("file"))).let { it.isFile && it.length() > 0 }
            } ?: continue
            val source = AudioCacheStore.resolve(context, File(root(context), made.getString("file")))
            val output = File(root(context), "$key.m4a")
            val stored = AudioCacheStore.store(context, output, source)
            remember(context, key, JSONObject(made.toString()).put("file", output.name).put("kind", kind).put("prompt", prompt)
                .put("checked", System.currentTimeMillis()))
            Log.i("Ambience", "Freesound id=$id reused for another place (no download)")
            SoundCache.touch(context, stored)
            return stored
        }
        return null
    }

    /** Скачивает одну находку во временный файл (без обработки: обработка только у выбранной). */
    private fun download(context: Context, selected: JSONObject, cancelled: () -> Boolean): File {
        val preview = selected.getJSONObject("previews").getString("preview-hq-mp3")
        val url = URL(preview)
        require(url.protocol == "https" && url.host == "cdn.freesound.org") { "Unexpected audio host" }
        val dir = root(context).apply { mkdirs() }
        // createTempFile требует префикс минимум в три знака: «fs» роняло КАЖДУЮ находку
        // (IllegalArgumentException: Prefix string too short) — сеть отвечала, а клип не сохранялся.
        val tmp = File.createTempFile("fs-src", ".part", dir)
        try {
            if (cancelled()) throw InterruptedException("cancelled")
            val started = System.nanoTime()
            val bytes = fetch(preview, null, MAX_AUDIO)
            tmp.writeBytes(bytes)
            Log.i("Ambience", "Freesound download ${bytes.size / 1024} KB in ${(System.nanoTime() - started) / 1_000_000} ms")
            return tmp
        } catch (e: Throwable) { tmp.delete(); throw e }
    }

    /** Приводит скачанную находку к нашему формату; возвращает временный файл. */
    private fun convert(context: Context, tmp: File, selected: JSONObject, event: Boolean, music: Boolean,
                        cancelled: () -> Boolean): File {
        val dir = root(context).apply { mkdirs() }
        val out = File.createTempFile("fs-out", ".m4a", dir)
        try {
            FreesoundAudio.prepare(tmp, out, event, selected.optDouble("duration"), music = music) {
                cancelled() || !FreesoundSettings.enabled(context)
            }
            check(out.isFile && out.length() > 0) { "empty output" }
            return out
        } catch (e: Throwable) {
            out.delete(); throw e
        } finally {
            tmp.delete()
        }
    }

    /** Ищет несколько мест сразу в [threads] потоков (по умолчанию 4; сервис держит до 12). Найденное ложится
     * в кэш, поэтому обычный find() по тому же запросу потом отвечает с телефона без сети. */
    fun prefetchScenes(context: Context, prompts: Collection<String>, threads: Int = 4,
                       cancelled: () -> Boolean = { false }) {
        if (!FreesoundSettings.enabled(context) || FreesoundSettings.key(context).isBlank()) return
        val list = prompts.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (list.size < 2) return
        val n = threads.coerceIn(1, 12).coerceAtMost(list.size)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(n) { r -> Thread(r, "freesound-search").apply { isDaemon = true } }
        try {
            list.map { prompt -> pool.submit { runCatching { find(context, "", prompt, false, true, cancelled) } } }
                .forEach { future -> runCatching { future.get() } }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun tags(s: JSONObject): List<String> = s.optJSONArray("tags")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
    private fun fetch(url: String, apiKey: String?, limit: Int): ByteArray {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = apiKey == null
            // Сеть телефона отвечает медленнее, чем за 3–4 с: из-за жёстких таймаутов поиск падал и блокировал
            // следующие места на минуту, поэтому комнаты уходили в генерацию.
            connection.connectTimeout = 5000; connection.readTimeout = 12000
            connection.setRequestProperty("User-Agent", "Skaz/Freesound")
            apiKey?.let { connection.setRequestProperty("Authorization", "Token $it") }
            val status = connection.responseCode
            if (status == 429) {
                val retry = connection.getHeaderField("Retry-After")?.toLongOrNull()?.coerceIn(60L, 86_400L) ?: 3600L
                blockedUntil = System.currentTimeMillis() + retry * 1000
            }
            check(status == 200) { "HTTP $status" }
            if (connection.contentLengthLong > limit) error("Oversized response")
            return connection.inputStream.use { stream ->
                val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(16384)
                // Медленная, но идущая загрузка не прерывается (зависшую ловит readTimeout); общий предел — 60 с.
                val deadline = System.nanoTime() + 60_000_000_000L
                while (true) {
                    check(System.nanoTime() < deadline) { "Download deadline" }
                    val n = stream.read(buffer); if (n < 0) break
                    check(out.size() + n <= limit); out.write(buffer, 0, n)
                }
                out.toByteArray()
            }
        } finally { connection.disconnect() }
    }
}
