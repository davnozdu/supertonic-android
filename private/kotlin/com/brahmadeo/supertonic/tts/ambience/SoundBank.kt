package com.brahmadeo.supertonic.tts.ambience

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** «База звуков»: готовые клипы событий, сделанные один раз для всех книг. Один клип на вид действия (8 с, AAC).
 *
 * Архива нет: manifest.json и каждый клип лежат на GitHub отдельными файлами, поэтому приложение берёт ровно те
 * звуки, которые нужны книге, и ничего не распаковывает — скачанный клип копируется в папку книги, генерации ноль.
 * Всё, что пришлось сделать для книги самой, дописывается в базу, поэтому она растёт от книги к книге и в следующий
 * раз этот звук уже бесплатный. */
object SoundBank {
    private const val BASE = "https://github.com/davnozdu/mytts-sound-banks/releases/download/sound-bank-v12"
    private const val FORMAT = "m4a"
    /** Сколько файлов тянем одновременно. 8 — телефон держит без ошибок, 4 заметно медленнее. */
    private const val PARALLEL = 8

    private const val MAX_CLIP = 4L * 1024 * 1024
    /** Версия содержимого базы. Клипы 1-й версии сделаны одно-проходным loudnorm и вышли на 10–25 дБ тише цели
     * (−27 LUFS в среднем вместо −14): такие файлы нельзя опознать по имени, поэтому при смене версии в manifest
     * старая папка вычищается и база скачивается заново. */
    private const val VERSION_KEY = "sound_bank_version"

    /** Один из вариантов клипа вида: разные seed, чтобы частый звук не повторялся одинаково. */
    data class Variant(val file: String, val sha: String, val url: String)

    /** [file]: основной клип; [sha]: его контрольная сумма; [prompt]: английское описание звука (по нему ищется
     * тот же звук, если модель назвала вид по-другому); [variants]: все варианты на выбор. */
    data class Entry(val file: String, val sha: String, val prompt: String, val variants: List<Variant> = emptyList(), val ru: String = "") {
        fun all(): List<Variant> = variants.ifEmpty { listOf(Variant(file, sha, "$BASE/$file")) }
    }

    private var cache: Map<String, Entry>? = null
    /** Архивы базы (по одному на релиз): телефон скачивает три файла вместо 2034 запросов к GitHub. */
    class Archive(val name: String, val url: String, val bytes: Long, val sha: String)
    private var archives: List<Archive> = emptyList()

    fun dir(context: Context): File = File(context.filesDir, "sound-bank")
    /** A clip of the Skaz sound bank (made with Stable Audio): its credit is «generated». */
    fun isBankFile(context: Context, file: File): Boolean =
        runCatching { file.canonicalPath.startsWith(dir(context).canonicalPath + File.separator) }.getOrDefault(false)

    @Volatile private var autoChecking = false

    /** Проверка обновления базы при запуске приложения. Если на GitHub вышла новая версия (manifest с другим
     * номером), старые клипы выкидываются и архивы скачиваются в фоне через службу загрузки — с уведомлением,
     * не мешая чтению. Без сети молчит. */
    fun autoUpdate(context: Context) {
        if (autoChecking) return
        autoChecking = true
        val ctx = context.applicationContext
        // Только для тех, кто базу уже скачивал (иначе 250 МБ без спроса), и только по безлимитной сети: проверка
        // манифеста при новой версии сразу удаляет старые клипы, поэтому и её не делаем по мобильной сети.
        val had = dir(ctx).listFiles()?.any { it.name.endsWith(".$FORMAT") } == true
        val metered = runCatching { ctx.getSystemService(android.net.ConnectivityManager::class.java).isActiveNetworkMetered }.getOrDefault(true)
        // Не чаще раза в сутки: версия базы меняется редко, а каждая проверка — скачивание 0,9 МБ.
        val prefs = ctx.getSharedPreferences("SupertonicPrefs", 0)
        val now = System.currentTimeMillis()
        if (!had || metered || !legacyOn(ctx) || now - prefs.getLong("sound_bank_checked_at", 0L) < 24 * 3600_000L) { autoChecking = false; return }
        prefs.edit().putLong("sound_bank_checked_at", now).apply()
        Thread({
            runCatching {
                val before = version(ctx)
                val fresh = manifest(ctx, refresh = true)
                val after = version(ctx)
                if (fresh.isEmpty() || after <= before) return@runCatching
                Log.i("SoundBank", "новая версия базы $before → $after: качаем архивы")
                kotlinx.coroutines.runBlocking {
                    com.brahmadeo.supertonic.tts.utils.ModelDownloadForeground.run(ctx) { downloadAll(ctx) }
                }
                Log.i("SoundBank", "база $after скачана: видов ${fresh.size}")
            }.onFailure { Log.w("SoundBank", "обновление базы не удалось: ${it.message}") }
        }, "sound-bank-update").apply { isDaemon = true }.start()
    }

    /** Тумблер «Брать готовые звуки из базы» (по умолчанию включён). */
    fun on(context: Context): Boolean =
        legacyOn(context) || OpenSoundBank.enabled(context, "events") || OpenSoundBank.enabled(context, "scenes")

    fun legacyOn(context: Context): Boolean = AmbienceSettings.soundBank(context.getSharedPreferences("SupertonicPrefs", 0))

    fun removeLegacy(context: Context) {
        context.getSharedPreferences("SupertonicPrefs", 0).edit().putBoolean(AmbienceSettings.SOUND_BANK, false).apply()
        cache = null
        archives.forEach { File(context.cacheDir, it.name).delete() }
        archives = emptyList()
        File(context.filesDir, "sound-bank").deleteRecursively()
    }

    /** Список базы: вид действия -> клип. Кэшируется в files/sound-bank/manifest.json и в памяти. */
    @Synchronized
    fun manifest(context: Context, refresh: Boolean = false): Map<String, Entry> {
        if (!legacyOn(context)) return emptyMap()
        if (!refresh) cache?.let { return it }
        val file = File(dir(context), "manifest.json")
        if (!file.isFile || refresh) {
            val text = fetch("$BASE/manifest.json", 8L * 1024 * 1024)
            if (!legacyOn(context)) return emptyMap()
            // Бережём флеш: 0,9 МБ манифеста переписываются, только если на GitHub он действительно изменился.
            if (text != null) runCatching {
                if (!file.isFile || !file.readBytes().contentEquals(text)) { dir(context).mkdirs(); file.writeBytes(text) }
            }
        }
        val parsed = if (!file.isFile) emptyMap() else runCatching {
            val root = JSONObject(file.readText())
            val version = root.optInt("bank", 1)
            val prefs = context.getSharedPreferences("SupertonicPrefs", 0)
            archives = root.optJSONObject("zip")?.let { z ->
                listOf("base", "second", "more").mapNotNull { k ->
                    val url = z.optString(k).takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    val bytes = z.optJSONObject("bytes")?.optLong(k, 0L) ?: 0L
                    val sha = z.optJSONObject("sha256")?.optString(k).orEmpty()
                    Archive(url.substringAfterLast('/'), url, bytes, sha)
                }
            }.orEmpty()
            val sounds = root.optJSONArray("sounds") ?: return emptyMap()
            val entries = (0 until sounds.length()).mapNotNull { i ->
                val s = sounds.optJSONObject(i) ?: return@mapNotNull null
                val key = s.optString("key").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val file = s.optString("file").ifEmpty { "$key.$FORMAT" }
                val variants = s.optJSONArray("variants")?.let { a ->
                    (0 until a.length()).mapNotNull { i ->
                        val v = a.optJSONObject(i) ?: return@mapNotNull null
                        val name = v.optString("file")
                        if (name.isEmpty()) null else Variant(name, v.optString("sha256"), v.optString("url").ifEmpty { "$BASE/$name" })
                    }
                }.orEmpty()
                key to Entry(file, s.optString("sha256"), s.optString("prompt"), variants, s.optString("ru"))
            }.toMap()
            if (entries.isNotEmpty() && prefs.getInt(VERSION_KEY, 1) != version) {
                val expected = entries.values.flatMap { it.all() }.associate { it.file to it.sha }
                val removed = BankRetention.prune(dir(context), expected, local(context).values.toSet())
                prefs.edit().putInt(VERSION_KEY, version).apply()
                Log.i("SoundBank", "база $version: изменённых/удалённых клипов удалено $removed; неизменённые и свои сохранены")
            }
            entries
        }.getOrElse { emptyMap() }
        cache = parsed
        return parsed
    }

    /** Версия содержимого базы без сети: книги, собранные на прежней версии, перекопируют клипы из новой. */
    fun version(context: Context): Int = runCatching {
        val f = File(dir(context), "manifest.json")
        if (f.isFile) JSONObject(f.readText()).optInt("bank", 1) else 1
    }.getOrDefault(1)

    /** Есть ли такой вид в базе (скачанный или свой): такой звук берётся даже при одном упоминании. */
    fun known(context: Context, kind: String): Boolean =
        kind.isNotEmpty() && (OpenSoundBank.known(context, kind) ||
            (legacyOn(context) && (local(context).containsKey(kind) || manifest(context).containsKey(kind))))

    fun size(context: Context): Int {
        val keys = cache?.keys ?: runCatching {
            val file = File(context.filesDir, "sound-bank/manifest.json")
            val sounds = JSONObject(file.readText()).getJSONArray("sounds")
            (0 until sounds.length()).map { sounds.getJSONObject(it).getString("key") }.toSet()
        }.getOrDefault(emptySet())
        return (keys + local(context).keys).size
    }

    /** Свои и импортированные клипы: вид -> файл (files/sound-bank/index-local.json). */
    fun local(context: Context): Map<String, String> {
        val file = File(dir(context), "index-local.json")
        if (!file.isFile) return emptyMap()
        return runCatching {
            val o = JSONObject(file.readText())
            o.keys().asSequence().mapNotNull { k ->
                val v = o.opt(k)
                val name = when (v) {
                    is JSONObject -> v.optString("file")
                    is String -> v
                    else -> ""
                }
                if (name.isEmpty()) null else k to name
            }.toMap()
        }.getOrElse { emptyMap() }
    }

    /** An automatic clip is reusable only with its original description. Older rows had just a coarse kind. */
    private fun localClip(context: Context, kind: String, prompt: String): File? {
        val file = File(dir(context), "index-local.json")
        val row = runCatching { JSONObject(file.readText()).optJSONObject(kind) }.getOrNull() ?: return null
        val description = row.optString("prompt")
        if (description.isBlank()) {
            if (!row.optBoolean("custom") || row.optBoolean("generated") ||
                !EventRequirements.compatible(kind, prompt, kind.replace('_', ' '))) return null
        } else if (!EventRequirements.compatible(kind, prompt, description) ||
            BankText.score(BankText.tokens(prompt), BankText.tokens(description)) < BankText.MIN_SCORE) return null
        val name = row.optString("file")
        return File(dir(context), name).takeIf { it.name == name && it.isFile && it.length() > 0 }
    }

    /** Verify official clips too: an older store() could overwrite kind.m4a with a book-specific sound. */
    private fun verified(context: Context, variant: Variant): File? = File(dir(context), variant.file).takeIf {
        it.isFile && it.length() > 0L && (variant.sha.isBlank() || sha256(it.readBytes()) == variant.sha)
    }

    /** Клип вида [kind] из базы: уже скачанный или скачанный сейчас (null — нет в базе или нет сети). */
    fun clip(context: Context, kind: String, salt: Int = 0): File? {
        OpenSoundBank.events(context, kind).let { primary ->
            if (primary.isNotEmpty()) return primary[Math.floorMod(salt, primary.size)]
        }
        if (!legacyOn(context)) return null
        // Своя (и импортированная) часть базы: файл уже на телефоне.
        localClip(context, kind, manifest(context)[kind]?.prompt ?: kind.replace('_', ' '))?.let { return it }
        val entry = manifest(context)[kind] ?: return null
        val variants = entry.all()
        // Вариант выбирается по виду и книге: одно и то же действие в разных книгах звучит по-разному,
        // а внутри книги — одинаково (один клип на вид).
        val pick = variants[Math.floorMod(kind.hashCode() * 31 + salt, variants.size)]
        verified(context, pick)?.let { return it }
        return download(context, pick)
    }

    /** Все клипы вида (до трёх вариантов), скачивая недостающие: в книге они звучат по кругу, чтобы одно и то же
     * действие не повторялось одним и тем же звуком. Консервативно: вида нет в базе — пусто (клип будет свой). */
    /** Клип ровно этого вида из нашей базы. */
    fun own(context: Context, kind: String): List<File> {
        val entry = manifest(context)[kind] ?: return emptyList()
        dir(context).mkdirs()
        return entry.all().mapNotNull { v -> verified(context, v) ?: download(context, v) }.filter { !EventTone.broken(it, kind, entry.prompt) }
    }

    fun all(context: Context, kind: String, prompt: String, cancelled: () -> Boolean = { false }): List<File> {
        OpenSoundBank.events(context, kind, prompt, cancelled).takeIf { it.isNotEmpty() }?.let { return it }
        if (!legacyOn(context)) return emptyList()
        // Сгенерированные клипы: «поцелуй» с мелодией вместо чмока не берётся (EventTone), лучше тишина.
        localClip(context, kind, prompt)?.takeIf { !EventTone.broken(it, kind, prompt) }?.let { return listOf(it) }
        val key = manifest(context)[kind]?.let { kind } ?: run {
            val words = BankText.tokens("$kind $prompt")
            if (words.isEmpty()) null else BankText.pick(words, manifest(context).mapValues { (k, e) -> "$k ${e.prompt}" })?.first
        } ?: return emptyList()
        val entry = manifest(context)[key] ?: return emptyList()
        if (!EventRequirements.compatible(kind, prompt, entry.prompt)) return emptyList()
        dir(context).mkdirs()
        return entry.all().mapNotNull { v -> verified(context, v) ?: download(context, v) }
            .filter { !EventTone.broken(it, kind, "$prompt ${entry.prompt}") }
    }

    /** Клип по виду, а если такого вида в базе нет — по смыслу описания, но осторожно: слова описания книги и
     * описания базы должны совпасть почти целиком (иначе — ничего, звук будет сделан заново). */
    fun find(context: Context, kind: String, prompt: String, salt: Int = 0): File? {
        clip(context, kind, salt)?.let { return it }
        if (!legacyOn(context)) return null
        val bank = manifest(context)
        val words = BankText.tokens("$kind $prompt")
        BankText.pick(words, bank.mapValues { (key, entry) -> "$key ${entry.prompt}" })?.let { return clip(context, it.first, salt) }
        // Описание по-русски: те же строгие пороги, но против русского описания базы.
        val ru = BankText.tokensRu("$kind $prompt")
        if (ru.isEmpty()) return null
        val best = BankText.pick(ru, bank.filterValues { it.ru.isNotEmpty() }.mapValues { it.value.ru }, russian = true) ?: return null
        Log.i("SoundBank", "$kind: по русскому описанию → ${best.first}")
        return clip(context, best.first, salt)
    }

    /** Кладёт клип книги в базу (база растёт) — его возьмут следующие книги. */
    @Synchronized
    fun store(context: Context, kind: String, file: File, custom: Boolean = false, prompt: String = "") {
        if (!legacyOn(context) || kind.isEmpty() || !file.isFile || file.length() == 0L) return
        runCatching {
            val dir = dir(context).apply { mkdirs() }
            val name = "local-" + sha256(("$kind|$prompt").toByteArray()).take(24) + ".$FORMAT"
            val target = File(dir, name)
            if (!target.isFile || target.length() != file.length()) file.copyTo(target, overwrite = true)
            val json = File(dir, "index-local.json").let {
                if (it.isFile) runCatching { JSONObject(it.readText()) }.getOrDefault(JSONObject()) else JSONObject()
            }
            val previous = json.optJSONObject(kind)?.optString("file").orEmpty()
            json.put(kind, JSONObject().put("file", name).put("custom", custom).put("generated", true).put("prompt", prompt))
            val part = File(dir, "index-local.json.part").apply { writeText(json.toString()) }
            check(part.renameTo(File(dir, "index-local.json")))
            if (previous != name && previous.matches(Regex("local-[a-f0-9]{24}\\.m4a"))) File(dir, previous).delete()
            Log.i("SoundBank", "kept $kind for the next books")
        }.onFailure { Log.w("SoundBank", "store $kind: ${it.javaClass.simpleName}") }
    }

    /** Скачать всю базу сразу (по желанию): каждый файл отдельно, sha256 проверяется. Возвращает число видов,
     * у которых на телефоне есть клип.
     *
     * Файлов 2034 (678 видов × 3), и по одному запросу подряд это ~15 минут — слишком долго для человека, который
     * смотрит на полосу. Поэтому качаем [PARALLEL] потоками: телефон тянет 6–8 соединений без проблем, а GitHub
     * отдаёт файл за 100–300 мс. Порядок не важен, sha256 каждого файла проверяется как раньше.
     * [progress] получает счётчик ФАЙЛОВ (готово, всего) и вид — по видам полоса замирала бы на трёх шагах подряд. */
    fun downloadAll(context: Context, progress: (Int, Int, String) -> Unit = { _, _, _ -> }): Int {
        if (!legacyOn(context)) return 0
        val list = manifest(context, refresh = true)
        if (archives.isNotEmpty() && unzipAll(context, progress)) return list.size
        val variants = list.flatMap { (kind, entry) -> entry.all().map { kind to it } }
        val total = variants.size
        val taken = java.util.concurrent.atomic.AtomicInteger(0)
        val kinds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(PARALLEL)
        try {
            val queue = java.util.concurrent.LinkedBlockingQueue(variants)
            val workers = (1..PARALLEL).map {
                pool.submit {
                    while (true) {
                        if (!legacyOn(context)) break
                        val (kind, variant) = queue.poll() ?: break
                        val target = File(dir(context), variant.file)
                        val ok = if (target.isFile && target.length() > 0L) true else download(context, variant) != null
                        if (ok) kinds.add(kind)
                        progress(taken.incrementAndGet(), total, kind)
                    }
                }
            }
            workers.forEach { it.get() }
        } finally {
            pool.shutdown()
        }
        progress(total, total, "")
        Log.i("SoundBank", "download: ${taken.get()} из $total файлов, видов с клипом ${kinds.size}, потоков $PARALLEL")
        return kinds.size
    }

    /** Скачивает архивы базы и раскладывает клипы в папку базы. Прогресс — в байтах. */
    private fun unzipAll(context: Context, progress: (Int, Int, String) -> Unit): Boolean {
        val dir = dir(context).apply { mkdirs() }
        val total = archives.sumOf { it.bytes }.takeIf { it > 0 } ?: archives.size.toLong()
        var done = 0L
        for ((n, a) in archives.withIndex()) {
            if (!legacyOn(context)) return false
            val zip = File(context.cacheDir, a.name)
            val ok = runCatching {
                if (!zip.isFile || (a.bytes > 0 && zip.length() != a.bytes)) {
                    zip.delete()
                    download(a.url, zip, { read -> done += read; progress((done / 1024).toInt(), (total / 1024).toInt(),
                        "архив ${n + 1} из ${archives.size}") }) ?: return false
                } else done += zip.length()
                if (a.sha.isNotEmpty()) {
                    val md = java.security.MessageDigest.getInstance("SHA-256")
                    val buf = ByteArray(65536)
                    zip.inputStream().use { input ->
                        while (true) {
                            val r = input.read(buf)
                            if (r <= 0) break
                            md.update(buf, 0, r)
                        }
                    }
                    val sha = md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
                    if (!sha.equals(a.sha, ignoreCase = true)) {
                        Log.w("SoundBank", "архив ${zip.name}: sha не совпал, качаю заново")
                        zip.delete()
                        return false
                    }
                }
                java.util.zip.ZipInputStream(zip.inputStream().buffered()).use { zin ->
                    while (true) {
                        if (!legacyOn(context)) return false
                        val e = zin.nextEntry ?: break
                        if (e.isDirectory) continue
                        val name = File(e.name).name
                        if (name == "manifest.json" || !name.endsWith(".$FORMAT")) continue
                        val out = File(dir, name)
                        if (out.isFile && out.length() > 0L) continue
                        val part = File(dir, "$name.part")
                        try {
                            part.outputStream().buffered().use { o -> zin.copyTo(o) }
                            check(part.renameTo(out))
                        } finally { part.delete() }
                    }
                }
                zip.delete()
                Log.i("SoundBank", "архив ${a.name} разложен")
                true
            }.getOrElse { Log.w("SoundBank", "архив ${a.name}: ${it.javaClass.simpleName}: ${it.message}"); false }
            if (!ok) return false
        }
        val got = dir.listFiles()?.count { it.name.endsWith(".$FORMAT") } ?: 0
        Log.i("SoundBank", "база из архивов: $got клипов")
        return got > 0
    }

    /** «Выгрузить базу»: все клипы базы одним zip (manifest.json + <вид>.m4a) в выбранный пользователем файл. */
    fun export(context: Context, out: java.io.OutputStream): Int {
        val dir = dir(context)
        val own = local(context)
        val logicalNames = own.entries.associate { it.value to it.key }
        val clips = dir.listFiles { f -> f.isFile && f.name.endsWith(".$FORMAT") &&
            (f.nameWithoutExtension !in own || own[f.nameWithoutExtension] == f.name) &&
            (!f.name.startsWith("local-") || f.name in logicalNames) }?.sortedBy { it.name }.orEmpty()
        val sounds = org.json.JSONArray()
        val zip = java.util.zip.ZipOutputStream(out.buffered())
        zip.use { z ->
            for (clip in clips) {
                val key = logicalNames[clip.name] ?: clip.name.removeSuffix(".$FORMAT")
                val exportName = "$key.$FORMAT"
                val bytes = clip.readBytes()
                val prompt = manifest(context)[key]?.prompt.orEmpty()
                sounds.put(JSONObject().put("key", key).put("file", exportName).put("bytes", clip.length())
                    .put("sha256", sha256(bytes)).put("prompt", prompt).put("seconds", 8))
                z.putNextEntry(java.util.zip.ZipEntry(exportName))
                z.write(bytes)
                z.closeEntry()
            }
            z.putNextEntry(java.util.zip.ZipEntry("manifest.json"))
            z.write(JSONObject().put("version", 1).put("sounds", sounds).toString().toByteArray())
            z.closeEntry()
        }
        return clips.size
    }

    /** «Импортировать базу»: zip с manifest.json и клипами. [replace] — стереть текущую базу, иначе слить;
     * дубли (тот же вид и тот же sha256) пропускаются, отличающийся файл того же вида при слиянии не затирается. */
    fun importZip(context: Context, input: java.io.InputStream, replace: Boolean): Pair<Int, Int> {
        val dir = dir(context).apply { mkdirs() }
        var added = 0; var skipped = 0
        val local = File(dir, "index-local.json").let {
            if (it.isFile) runCatching { JSONObject(it.readText()) }.getOrDefault(JSONObject()) else JSONObject()
        }
        if (replace) {
            dir.listFiles { f -> f.isFile && f.name.endsWith(".$FORMAT") }?.forEach { it.delete() }
            local.keys().asSequence().toList().forEach { local.remove(it) }
        }
        java.util.zip.ZipInputStream(input.buffered()).use { z ->
            var entry = z.nextEntry
            while (entry != null) {
                val name = File(entry.name).name
                if (name.endsWith(".$FORMAT")) {
                    val bytes = z.readBytes()
                    val key = name.removeSuffix(".$FORMAT")
                    val target = File(dir, name)
                    val same = target.isFile && target.length() == bytes.size.toLong() && sha256(target.readBytes()) == sha256(bytes)
                    if (same) skipped++
                    else if (!replace && target.isFile) skipped++      // другой звук того же вида — не затираем
                    else {
                        target.writeBytes(bytes)
                        val known = com.brahmadeo.supertonic.tts.books.EventKinds.ALL.any { it.key == key }
                        local.put(key, JSONObject().put("file", name).put("custom", !known))
                        added++
                    }
                }
                z.closeEntry()
                entry = z.nextEntry
            }
        }
        File(dir, "index-local.json").writeText(local.toString())
        cache = null
        Log.i("SoundBank", "import: +$added, skipped $skipped, replace=$replace")
        return added to skipped
    }

    private fun download(context: Context, variant: Variant): File? {
        if (!legacyOn(context)) return null
        val bytes = fetch(variant.url, MAX_CLIP) ?: return null
        if (!legacyOn(context)) return null
        if (variant.sha.isNotEmpty() && sha256(bytes) != variant.sha) {
            Log.w("SoundBank", "${variant.file}: sha256 не совпал, клип не взят")
            return null
        }
        val target = File(dir(context), variant.file)
        return runCatching { target.writeBytes(bytes); target }
            .onFailure { Log.w("SoundBank", "save ${variant.file}: ${it.javaClass.simpleName}") }
            .getOrNull()
    }

    /** Качает файл в [target] потоком, отдавая прочитанные байты: архивы базы по 85 МБ в память не берём. */
    private fun download(url: String, target: File, onBytes: (Int) -> Unit): File? = runCatching {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 120_000
        }
        try {
            if (connection.responseCode !in 200..299) return null
            val tmp = File(target.path + ".part").apply { delete() }
            connection.inputStream.use { input -> tmp.outputStream().buffered().use { out ->
                val buf = ByteArray(128 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n); onBytes(n)
                }
            } }
            if (!tmp.renameTo(target)) return null
            target
        } finally { connection.disconnect() }
    }.onFailure { Log.w("SoundBank", "download $url: ${it.javaClass.simpleName}: ${it.message}") }.getOrNull()

    private fun fetch(url: String, limit: Long): ByteArray? = runCatching {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 40_000
        }
        try {
            if (connection.responseCode !in 200..299) return null
            require(connection.contentLengthLong.coerceAtLeast(0L) <= limit) { "слишком большой файл" }
            connection.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16384)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    require(total <= limit) { "слишком большой файл" }
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } finally { connection.disconnect() }
    }.getOrNull()


    private fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
