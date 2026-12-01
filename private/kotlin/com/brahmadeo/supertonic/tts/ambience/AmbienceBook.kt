package com.brahmadeo.supertonic.tts.ambience

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.brahmadeo.supertonic.tts.books.BookFiles
import com.brahmadeo.supertonic.tts.books.SceneIndex
import org.json.JSONObject
import java.io.File

/** The sounds of one book's locations: [variants] clips of [SECONDS] s per location (the player plays them in a random
 * order with crossfades; variants with the place's events make it lively), loudness-normalised to [Loudness.TARGET_LUFS], AAC 64 kbit/s in BookFiles.ambience. sounds.json records
 * the prompt each location was made from, so a re-prepared book regenerates only the places that changed. */
object AmbienceBook {
    const val SECONDS = 30f
    private const val BITRATE = 64_000
    private const val LUFS_KEY = "_lufs"
    /** Версия обработки музыки: 2 — пик не выше −1 dBFS вместо ограничителя. */
    private const val MUSIC_KEY = "_music"
    private const val MUSIC_VERSION = 2

    /** Версия обработки клипов: 3 — один и тот же материал на всю локацию (запись базы целиком), общая громкость
     * у фона, музыки и событий. Книги со старой обработкой пересобирают клипы. */
    private const val MIX_KEY = "_mix"
    private const val MIX_VERSION = 3
    private const val MAX_CLIPS = 240

    private const val PORTABLE_KEY = "portable"
    /** Different recordings per kind of event: every repeat of an action in the book sounds different. */
    const val EVENT_VARIANTS = 3
    private const val MORE_KEY = "more:"

    /** Event kinds that have their clip but fewer than [EVENT_VARIANTS] recordings and were not yet topped up from the
     * banks and the internet («Добрать звуки»). One attempt per kind: a kind nothing more exists for is not asked again. */
    fun thin(context: Context, sha: String, scenes: SceneIndex): List<Job> {
        val dir = BookFiles.ambience(context, sha)
        val known = readManifest(context, sha)
        return jobs(context, scenes).filter { job ->
            job.id.startsWith("k_") && !known.has(MORE_KEY + job.id) && File(dir, job.file).let { f ->
                f.isFile && f.length() > 0L && EventVariants.files(f).size < EVENT_VARIANTS }
        }
    }

    /** What the clips of a book were made FOR (its places, event kinds and moods), independent of the listener's settings:
     * imported sounds stay while this is unchanged. */
    internal fun portableSignature(scenes: SceneIndex): String {
        val parts = ArrayList<String>()
        scenes.locations.forEach { parts += "l:${it.id}|${recipe(it)}" }
        scenes.events.events.map { com.brahmadeo.supertonic.tts.books.EventIndex.fileKey(it) }.distinct().sorted()
            .forEach { k -> parts += "e:$k|" + (scenes.events.kinds[k.removePrefix("k_")] ?: "") }
        scenes.moods.moods.forEach { parts += "m:${it.id}|${it.music}" }
        return java.security.MessageDigest.getInstance("SHA-256").digest(parts.joinToString("\n").toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    /** A new event sound (not in the banks, not found online) is generated only from this many moments in the book. */
    const val GENERATE_MIN_MENTIONS = 3

    /** The chosen number of variants, fewer when the book has so many locations that the clips would pass [MAX_CLIPS]. */
    fun variants(context: Context, locations: Int): Int {
        val wanted = AmbienceSettings.variants(context.getSharedPreferences("SupertonicPrefs", 0))
        return if (locations == 0) wanted else minOf(wanted, maxOf(2, MAX_CLIPS / locations))
    }

    /** Variant [k] of a location: 0 — the steady background; then one with each of the place's accents (up to four),
     * again with new seeds. The player takes them at random, so an accent never comes at a fixed interval. */
    fun prompt(location: SceneIndex.Location, k: Int): String {
        if (k <= 0 || location.accents.isEmpty()) return location.sound
        return "${location.sound}, ${location.accents[(k - 1) % location.accents.size]}"
    }

    /** What a location's clips were made from: changes (new prompt or events) make them again. */
    private fun recipe(location: SceneIndex.Location) = (listOf(location.sound) + location.accents).joinToString(" | ")

    private fun manifest(context: Context, sha: String) = File(BookFiles.ambience(context, sha), "sounds.json")
    private fun readManifest(context: Context, sha: String): JSONObject =
        runCatching { JSONObject(manifest(context, sha).readText()) }.getOrDefault(JSONObject())

    /** One clip to make: [file] in the book's ambience folder, from [prompt]; [id]/[recipe] go into sounds.json. */
    class Job(val file: String, val prompt: String, val seconds: Float, val seed: Long, val id: String, val recipe: String, val label: String,
              /** Made by the music model («Музыка по настроению»). */
              val music: Boolean = false,
              /** The steady location only; generated variants may additionally contain an accent. */
              val bankPrompt: String = prompt,
              /** Recordings of the open bank the cloud check approved for this kind (empty: none fits); null — the
               * book was not checked, the recording is picked by its labels as before. */
              val allowed: List<String>? = null,
              /** A human voice (cry, laugh, sigh…): only real recordings — never the old generated bank or the
               * generator (they do not sound human). Nothing found — silence. */
              val human: Boolean = false,
              /** How many moments of the book use this event clip: a kind no bank and no online source has is
               * generated only when the book repeats it more than twice ([GENERATE_MIN_MENTIONS]). */
              val mentions: Int = Int.MAX_VALUE,
              /** «Тревожная» запись места: только генератор (база по описанию вернула бы ту же спокойную запись). */
              val tense: Boolean = false) {
        /** Звук события или перехода главы (не фон локации и не музыка). */
        val event: Boolean get() = !music && (id.startsWith("k_") || id.startsWith("e"))
    }

    /** Music fragments per mood, played in a random order like the scene variants. */
    /** Три фрагмента на настроение (было два): книга читается около часа, а фрагмент — 30 с; с двумя вариантами
     * одно и то же возвращается слишком часто. */
    private const val MUSIC_VARIANTS = 3

    /** Сила фрагмента настроения [k] при «Нагнетании»: 0 — тише и реже, 1 — как описано, 2 — напряжённее. Добавки
     * общие для любого жанра и настроения: меняют плотность, регистр и пульс, а не стиль книги. */
    private const val TENSION_RECIPE = " | tension-v1"
    fun intensity(music: String, k: Int): String = when (k) {
        0 -> "$music, soft and sparse, gentle and restrained, low intensity"
        2 -> "$music, intensified: darker and fuller arrangement, stronger low register, steady pulsing rhythm, rising tension"
        else -> music
    }

    /** Event sounds are short one-shots; the chapter transition a little shorter. */
    const val EVENT_SECONDS = 8f
    private const val CHAPTER_SECONDS = 3f

    /** Bank retrieval must never mistake an accent (e.g. a balcony door) for the location. */
    internal fun locationJobs(location: SceneIndex.Location, variants: Int, policy: String, noCars: Boolean = false): List<Job> =
        (0 until variants).map { k ->
            // Книга без машин: метка для поиска (записи с автомобилями отпадают) и позитивное уточнение эпохи для генератора.
            // Для CFG=1 генератора (Sa3Generator) отрицания «without cars/engines» вредны — они подталкивают модель
            // генерировать упомянутые слова. Поэтому передаём только позитивное описание атмосферы.
            val gen = if (noCars) prompt(location, k) + NO_CARS_PROMPT else prompt(location, k)
            val tags = buildList {
                if (noCars) add(OpenBankMatch.NO_CARS)
                if (location.acoustics.isNotBlank()) add(OpenBankMatch.ACOUSTICS_PREFIX + location.acoustics)
            }
            val bankPrompt = if (tags.isEmpty()) location.sound else location.sound + " | " + tags.joinToString(" | ")
            Job("${location.id}_$k.m4a", gen, SECONDS, location.sound.hashCode().toLong() * 31 + k,
                location.id, recipe(location) + (if (noCars) " | " + OpenBankMatch.NO_CARS else "") + " | " + policy, location.name,
                bankPrompt = bankPrompt)
        }
    private const val NO_CARS_PROMPT = ", historical period atmosphere, natural acoustic environment"

    /** «Тревожные» записи места (l<N>t_<k>.m4a): то же место, но обстановка накаляется. Свой id — свой рецепт. */
    internal fun tenseJobs(location: SceneIndex.Location, noCars: Boolean): List<Job> =
        (0 until ScenePacing.TENSE_VARIANTS).map { k ->
            val base = ScenePacing.tensePrompt(prompt(location, if (k == 0) 0 else 1))
            val gen = if (noCars) base + NO_CARS_PROMPT else base
            Job("${location.id}t_$k.m4a", gen, SECONDS, location.sound.hashCode().toLong() * 37 + 1000 + k,
                "${location.id}t", recipe(location) + " | tense-v2" + (if (noCars) " | " + OpenBankMatch.NO_CARS else ""),
                location.name + " · напряжение", tense = true)
        }

    /** Every clip the book needs: its locations' variants, its events and the chapter transition. */
    private fun jobs(context: Context, scenes: SceneIndex): List<Job> {
        val prefs = context.getSharedPreferences("SupertonicPrefs", 0)
        val eventPolicy = AmbienceSettings.bankRecipe(prefs, true)
        val scenePolicy = AmbienceSettings.bankRecipe(prefs, false)
        val n = variants(context, scenes.locations.size)
        val places = scenes.locations.flatMap { locationJobs(it, n, scenePolicy, noCars = scenes.motorVehicles == false) } +
            (if (ScenePacing.tenseClips(prefs)) scenes.locations.filter { it.peak >= 2 }.flatMap { tenseJobs(it, scenes.motorVehicles == false) } else emptyList())
        // One clip per kind of action: a door slammed in chapter 1 is the same sound in chapter 30.
        val events = scenes.events.events.groupBy { com.brahmadeo.supertonic.tts.books.EventIndex.fileKey(it) }.map { (key, same) ->
            val kind = key.removePrefix("k_")
            val prompt = scenes.events.kinds[kind] ?: same.first().sound
            val allowed = scenes.events.verified?.let { it[kind] ?: emptyList() }
            val human = key.startsWith("k_") && HumanReactions.contains(kind, prompt)
            // Всегда 8 с, как клипы базы: ползунок «Длина звука события» обрезает при воспроизведении, и его можно
            // поднять позже без новой генерации. Решение проверки — в рецепте: другая проверка — заново подобранный звук.
            Job("$key.m4a", prompt, EVENT_SECONDS, key.hashCode().toLong(), key,
                prompt + " | " + eventPolicy + (allowed?.let { " | judged:" + it.joinToString(",") } ?: "") + (if (human) " | real-only" else ""),
                "событие: " + same.first().kind.ifEmpty { prompt.take(40) }, allowed = allowed, human = human,
                mentions = if (key.startsWith("k_")) same.size else Int.MAX_VALUE)
        }
        val chapter = com.brahmadeo.supertonic.tts.books.EventIndex.CHAPTER_ID.let { id ->
            Job("$id.m4a", com.brahmadeo.supertonic.tts.books.EventIndex.CHAPTER_SOUND, CHAPTER_SECONDS, 1L, id,
                com.brahmadeo.supertonic.tts.books.EventIndex.CHAPTER_SOUND, "переход главы")
        }
        // «Нагнетание напряжения»: три фрагмента настроения — три силы (спокойнее, как есть, напряжённее), плеер
        // выбирает по уровню текста. Рецепт другой — при включении/выключении фрагменты делаются заново.
        val tension = AmbienceSettings.tension(prefs)
        val music = if (!AmbienceSettings.moodMusic(prefs)) emptyList()
            else scenes.moods.moods.flatMap { m -> (0 until MUSIC_VARIANTS).map { k ->
                val prompt = if (tension) intensity(m.music, k) else m.music
                Job("${m.id}_$k.m4a", MusicEnhance.prompt(prompt), SECONDS, m.music.hashCode().toLong() * 31 + k, m.id,
                    if (tension) m.music + TENSION_RECIPE else m.music, "музыка: ${m.name}", music = true)
            } }
        return places + events + chapter + music
    }

    /** Copies the clips of [job] from the shared bank into the book — all variants of the kind, so the same action
     * sounds different each time (k_door_slam.m4a, k_door_slam_2.m4a, k_door_slam_3.m4a). */
    /** Сколько готовых записей выравнивается и сжимается одновременно. Самое медленное здесь — программный AAC
     * (одно ядро на клип); память ~100 МБ на 120-секундную запись при куче 512 МБ. */
    private const val BANK_THREADS = 4
    private fun lowRamDevice(context: Context): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager ?: return false
        val info = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        return info.totalMem in 1L until 6_500_000_000L
    }
    private fun bankThreads(context: Context) = if (lowRamDevice(context)) 2 else BANK_THREADS
    private fun thermalCooldown(context: Context, cancelled: () -> Boolean) {
        if (android.os.Build.VERSION.SDK_INT < 29) return
        val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager ?: return
        if (pm.currentThermalStatus >= android.os.PowerManager.THERMAL_STATUS_SEVERE) {
            Log.i("Ambience", "thermal status ${pm.currentThermalStatus}; pausing 4 s before next CPU clip")
            val until = SystemClock.elapsedRealtime() + 4000L
            while (SystemClock.elapsedRealtime() < until) {
                if (cancelled()) throw InterruptedException("cancelled")
                Thread.sleep(250)
            }
        }
    }

    /** Выровненные варианты записей базы, общие для всех книг: «запись + вариант» делается один раз и дальше берётся
     * готовым — при пересборке книги, в другой книге, в другом месте той же книги (в «Идиоте» одна комната на два
     * десятка мест, ~8 с на вариант). Файл кэша — жёсткая ссылка на клип книги: на флеш ничего не пишется лишнего. */
    private const val LEVELED_DIR = "ambience-leveled"
    private const val LEVELED_VERSION = "bed-v1"
    private val leveledLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    private fun leveledLogical(context: Context, source: File, variant: Int): File {
        val key = "$LEVELED_VERSION|${ClipLevel.Kind.BED.lufs}|${source.absolutePath}|${source.length()}|${source.lastModified()}|$variant"
        return File(File(context.filesDir, LEVELED_DIR),
            com.brahmadeo.supertonic.tts.books.prepare.BookPreparationPlan.hash(key.toByteArray()).take(32) + ".m4a")
    }

    /** Persistent shared audio, subject to the common SoundCache budget. */
    private fun share(from: File, to: File) = AudioFileSharing.share(from, to)

    /** Resolve recordings without occupying a book encoder. Location variants share this result. */
    private fun bankSources(context: Context, job: Job, salt: Int, online: Boolean, cancelled: () -> Boolean, inFlightMusic: Set<String> = emptySet()): List<File> {
        if (job.music) {
            val variant = job.file.substringBeforeLast('.').substringAfterLast('_').toIntOrNull() ?: 0
            return listOfNotNull(MusicBank.find(context, job.prompt, salt + variant, online, cancelled, inFlightMusic))
        }
        val prefs = context.getSharedPreferences("SupertonicPrefs", 0)
        if (!SoundBank.on(context) && !FreesoundSettings.enabled(context) &&
            !AmbienceSettings.realScenes(prefs) && !AmbienceSettings.realEvents(prefs)) return emptyList()
        if (job.tense) return emptyList()
        if (!job.event) return listOfNotNull(OpenSoundBank.sceneOne(context, job.bankPrompt, cancelled)
            ?: CloudBank.find(context, "scene", "", job.bankPrompt)
            ?: FreesoundBank.find(context, "", job.bankPrompt, false, online, cancelled))
        if (!job.id.startsWith("k_")) return emptyList()
        val kind = job.id.removePrefix("k_")
        // Разнообразие: у вида до [EVENT_VARIANTS] РАЗНЫХ записей, и они добираются по порядку источников —
        // открытая база (настоящие записи) → наша база готовых клипов → найденное раньше в интернете → Freesound.
        // Раньше брался только первый источник, где что-то нашлось: одна запись в открытой базе — один звук на всю книгу.
        // Голос человека — только настоящие записи (без нашей базы готовых клипов). Генератор сюда не входит.
        val out = LinkedHashMap<String, File>()
        fun add(files: List<File>) { for (f in files) if (out.size < EVENT_VARIANTS) out.putIfAbsent(runCatching { f.canonicalPath }.getOrDefault(f.path), f) }
        add(job.allowed?.let { OpenSoundBank.approved(context, it, cancelled) } ?: OpenSoundBank.events(context, kind, job.prompt, cancelled))
        if (!job.human && out.size < EVENT_VARIANTS) add(SoundBank.all(context, kind, job.prompt, cancelled))
        if (out.size < EVENT_VARIANTS) add(listOfNotNull(CloudBank.find(context, "event", kind, job.prompt)))
        if (out.size < EVENT_VARIANTS) add(listOfNotNull(FreesoundBank.find(context, kind, job.prompt, true, online, cancelled)))
        return out.values.toList()
    }

    /** Срыв кодека на одном клипе (см. [CodecGuard]) — этот клип не взят из базы, остальные звуки книги идут дальше.
     * 12 ноября: исключение сторожа уходило наружу и обрывало все оставшиеся звуки «Идиота». */
    private fun adoptFromBank(context: Context, dir: File, job: Job, salt: Int = 0, online: Boolean = false, cancelled: () -> Boolean = { false }, preparedSources: List<File>? = null): Boolean =
        try { adoptFromBankUnguarded(context, dir, job, salt, online, cancelled, preparedSources) }
        catch (e: InterruptedException) { throw e }
        catch (e: Exception) { Log.w("Ambience", "${job.file}: ${e.javaClass.simpleName}; fallback to generation"); false }

    private fun adoptFromBankUnguarded(context: Context, dir: File, job: Job, salt: Int, online: Boolean, cancelled: () -> Boolean, preparedSources: List<File>?): Boolean {
        if (job.music) {
            val target = File(dir, job.file)
            if (target.isFile && target.length() > 0L) return true
            val source = (preparedSources ?: bankSources(context, job, salt, online, cancelled)).firstOrNull() ?: return false
            val part = File(dir, job.file + ".part")
            return try {
                source.copyTo(part, overwrite = true)
                check(part.renameTo(target))
                // Музыка из чужой книги приходит со своим уровнем: приводим к общему, иначе один фрагмент вдвое громче.
                ClipLevel.ensure(target, ClipLevel.Kind.MUSIC, cancelled = cancelled)
                SoundCredits.note(context, dir, job.file, source)
                Log.i("Ambience", "ready mood music ${source.name} -> ${job.file}")
                true
            } finally { part.delete() }
        }
        // Искать в готовом имеет смысл, если включена хотя бы одна база: своя запись места/событий, готовая база звуков или сеть.
        val bankPrefs = context.getSharedPreferences("SupertonicPrefs", 0)
        if (!SoundBank.on(context) && !FreesoundSettings.enabled(context) &&
            !AmbienceSettings.realScenes(bankPrefs) && !AmbienceSettings.realEvents(bankPrefs)) return false
        if (!job.event) {
            val target = File(dir, job.file)
            if (target.isFile && target.length() > 0L) return true
            val variant = job.file.substringBeforeLast('.').substringAfterLast('_').toIntOrNull() ?: 0
            // ОДНА запись на место: варианты — разные 30-секундные куски одного и того же места, а не три похожие
            // записи (амбар раньше звучал амбаром, ночным полем и птицами по очереди).
            // Своя база записей → найденное раньше в облаке (уже на телефоне) → сеть → генерация.
            val source = (preparedSources ?: bankSources(context, job, salt, online, cancelled)).firstOrNull() ?: return false
            val part = File(dir, job.file + ".part")
            val logical = leveledLogical(context, source, variant)
            return synchronized(leveledLocks.getOrPut(logical.name) { Any() }) { try {
                val cached = AudioCacheStore.resolve(context, logical)
                // Та же запись и тот же вариант уже выровнены (эта книга, прошлая сборка, другая книга): берём готовый.
                if (cached.isFile && cached.length() > 0L) {
                    share(cached, part)
                    check(part.renameTo(target)) { "rename ${target.name}" }
                    SoundCache.touch(context, cached)
                    SoundCredits.note(context, dir, job.file, source)
                    Log.i("Ambience", "real scene ${source.name} variant $variant -> ${job.file} (copy of ${cached.name})")
                    return@synchronized true
                }
                // Запись места целиком (в базе есть и минутные), вариант — свой сдвиг; общая громкость фона.
                if (ClipLevel.write(source, target, ClipLevel.Kind.BED, ClipLevel.offset(variant),
                        seconds = null, cancelled = cancelled)) {
                    runCatching { AudioCacheStore.store(context, logical, target) }
                    SoundCredits.note(context, dir, job.file, source)
                    Log.i("Ambience", "real scene ${source.name} variant $variant -> ${job.file}")
                    true
                } else {
                    source.copyTo(part, overwrite = true)
                    check(part.renameTo(target))
                    SoundCredits.note(context, dir, job.file, source)
                    Log.i("Ambience", "real scene ${source.name} -> ${job.file}, full duration")
                    true
                }
            } finally { part.delete() } }
        }
        if (!job.id.startsWith("k_")) return false
        val target = File(dir, job.file)
        if (target.isFile && target.length() > 0L && EventVariants.files(target).size >= EVENT_VARIANTS) return true
        val kind = job.id.removePrefix("k_")
        // Голос события подбирается по описанию из книги («плач девочки» ≠ «плач младенца») и по самому виду.
        // Порядок один для всех звуков: своя база (записи), затем наша база готовых клипов — она тоже на телефоне
        // и не тратит сеть, — и только потом поиск в облаке и, если нигде ничего нет, генерация.
        val sources = preparedSources ?: bankSources(context, job, salt, online, cancelled)
        var taken = target.isFile && target.length() > 0L
        for ((n, source) in sources.withIndex()) {
            val file = if (n == 0) target else File(dir, "${job.id}_${n + 1}.m4a")
            val ok = runCatching {
                if (!file.isFile || file.length() == 0L) {
                    val part = File(dir, "${file.name}.part")
                    try {
                        source.copyTo(part, overwrite = true)
                        check(part.renameTo(file))
                    } finally { part.delete() }
                }
                // Один уровень для всех событий книги (щелчок и крик должны приходить одинаково громкими).
                ClipLevel.ensure(file, ClipLevel.Kind.EVENT, seconds = (EVENT_SECONDS + 0.5).toDouble(), cancelled = cancelled)
                SoundCredits.note(context, dir, file.name, source)
                true
            }.onFailure { if (it is InterruptedException) throw it
                Log.w("Ambience", "bank copy ${file.name}: ${it.javaClass.simpleName}") }.getOrDefault(false)
            taken = taken || ok
        }
        return taken
    }

    /** l3_0.m4a -> l3; m2_1.m4a -> m2; e5.m4a -> e5; k_door_slam.m4a -> k_door_slam (a clip of a kind of action). */
    private fun idOf(file: File, known: Set<String>) = when {
        // k_door_slam_2.m4a -> k_door_slam: варианты одного вида чистятся вместе с ним.
        file.name.startsWith("k_") -> EventVariants.id(file.nameWithoutExtension, known)
        file.name.startsWith("e") -> file.name.substringBefore('.')
        else -> file.name.substringBefore('_')
    }

    /** Drops sounds of places and events that are gone or whose prompt changed. Sounds without a manifest came inside
     * the book file (made for exactly these locations) and are kept. */
    fun sync(context: Context, sha: String, scenes: SceneIndex) {
        val files = BookFiles.sounds(context, sha)
        if (files.isEmpty()) return
        val known = readManifest(context, sha)
        if (known.length() == 0) return
        // Звуки, пришедшие в файле .mytts-book, — единственная их копия: у получателя может не быть ни той базы, ни
        // сети, ни ключа Freesound. Пока разметка книги та же, их не трогают ни свои настройки получателя (базы,
        // Freesound, число вариантов), ни новые версии обработки приложения. Новая подготовка книги — обычный путь.
        known.optString(PORTABLE_KEY).takeIf { it.isNotEmpty() }?.let { sig ->
            if (sig == portableSignature(scenes)) return
            known.remove(PORTABLE_KEY)
            runCatching { manifest(context, sha).writeText(known.toString()) }
        }
        // Версия базы звуков, с которой книга сверена (для новых клипов при генерации); свои клипы книги она не трогает.
        val bank = SoundBank.version(context)
        if (!known.has("bank")) {
            // Книги до этой версии отметки не хранили (и очистка их звуков не видела): берём их клипы как есть.
            known.put("bank", bank)
            runCatching { manifest(context, sha).writeText(known.toString()) }
        } else if (known.optInt("bank", 1) != bank) {
            // Звуки готовой книги — её собственные и автономные (они же уходят в файл .mytts-book): новая версия базы
            // их не меняет. Свежие клипы книга получит при новой подготовке или по «Создать фоновые звуки».
            known.put("bank", bank)
            runCatching { manifest(context, sha).writeText(known.toString()) }
        }
        // Обработка клипов сменилась: раньше варианты места набирались из РАЗНЫХ записей (амбар звучал попеременно
        // ночным полем и птицами), а уровень у фона, музыки и событий был разный. Старые клипы книги не годятся.
        // Работа тяжёлая (декодирование и запись AAC), поэтому только в фоновом потоке: missing() зовут и из UI.
        if (known.optInt(MIX_KEY, 1) != MIX_VERSION && android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            val dir = BookFiles.ambience(context, sha)
            val old = files.count { f -> (f.name.startsWith("l") || f.name.startsWith("k_") || f.name.startsWith("e")) && f.delete() }
            // Музыка остаётся (дорогая генерация), но приводится к общей громкости.
            files.filter { it.name.startsWith("m") }.forEach { ClipLevel.ensure(it, ClipLevel.Kind.MUSIC) }
            known.put(MIX_KEY, MIX_VERSION)
            runCatching { manifest(context, sha).writeText(known.toString()) }
            // Фон мест и звуки событий сразу пробуем взять из базы заново — без ожидания «Создать фоновые звуки».
            val again = jobs(context, scenes).count { (it.event || (!it.music && it.id.startsWith("l"))) && adoptFromBank(context, dir, it) }
            Log.i("Ambience", "клипы пересобраны: удалено $old, из базы взято $again")
        }
        // Музыка, выровненная прежним способом (пики в ограничителе — хрип на громких нотах), делается заново один раз.
        if (known.optInt(MUSIC_KEY, 1) != MUSIC_VERSION) {
            files.filter { it.name.startsWith("m") }.forEach { it.delete() }
            known.put(MUSIC_KEY, MUSIC_VERSION)
            runCatching { manifest(context, sha).writeText(known.toString()) }
        }
        // Made at another loudness (before −14 LUFS): all of them again.
        if (known.optDouble(LUFS_KEY, -20.0) != Loudness.TARGET_LUFS) { files.forEach { it.delete() }; manifest(context, sha).delete(); return }
        val current = jobs(context, scenes).associate { it.id to it.recipe }
        for (f in files) {
            val id = idOf(f, current.keys)
            // Mood music stays when the switch is only turned off (it would be made again on).
            if (id.startsWith("m") && current[id] == null && scenes.moods.moods.any { it.id == id && known.optString(id).startsWith(it.music) }) continue
            if (current[id] == null || known.optString(id) != current[id]) f.delete()
        }
    }

    /** Sounds that came inside a book file were made for exactly its locations and events: record that, so a later
     * re-preparation (new numbers) drops them instead of playing them in the wrong places. */
    fun adopt(context: Context, sha: String, scenes: SceneIndex) {
        if (BookFiles.sounds(context, sha).isEmpty()) return
        // Звуки событий пришли вместе с книгой: помечаем их текущей версией базы, иначе sync() сочтёт их устаревшими и
        // удалит до следующего «Создать фоновые звуки».
        val manifest = JSONObject().put(LUFS_KEY, Loudness.TARGET_LUFS).put("bank", SoundBank.version(context)).put(MUSIC_KEY, MUSIC_VERSION).put(MIX_KEY, MIX_VERSION)
        for (job in jobs(context, scenes)) manifest.put(job.id, job.recipe)
        manifest.put(PORTABLE_KEY, portableSignature(scenes))
        runCatching { manifest(context, sha).writeText(manifest.toString()) }
    }

    /** Clips still to make. */
    fun missing(context: Context, sha: String, scenes: SceneIndex): List<Job> {
        sync(context, sha, scenes)
        val dir = BookFiles.ambience(context, sha)
        return if (scenes.locations.isEmpty() && scenes.events.events.isEmpty() && scenes.moods.moods.isEmpty()) emptyList()
            else jobs(context, scenes).filter { !File(dir, it.file).isFile }
    }

    /** Generates the missing clips (one at a time; the 30 s ones on the NPU when switched on). [progress]: (done, total, place). */
    fun generate(context: Context, sha: String, scenes: SceneIndex, threads: Int = 4,
                 downloadMusic: Boolean = false, progress: (Int, Int, String) -> Unit = { _, _, _ -> }, cancelled: () -> Boolean = { false }) {
        if (AmbienceModel.busy) progress(0, 0, "ждёт окончания другой работы генератора")
        // Во время звонка генератор ждёт его конца (проверка на каждом шаге DiT), потом продолжает с того же места.
        val stop: () -> Boolean = { cancelled() || com.brahmadeo.supertonic.tts.service.CallWait.hold(context, "Ambience", cancelled) }
        try { SoundCache.using(context) { AmbienceModel.exclusive {
            AudioCacheStore.consolidate(context)
            generateLocked(context, sha, scenes, threads, downloadMusic, progress, stop)
        } } }
        // Закрывали ради NPU фоновые приложения — сказать какие (список только в RAM, затем очищается).
        finally { com.brahmadeo.supertonic.tts.utils.MemoryRelief.finish(context) }
    }

    private fun generateLocked(context: Context, sha: String, scenes: SceneIndex, threads: Int,
                               downloadMusic: Boolean, progress: (Int, Int, String) -> Unit, cancelled: () -> Boolean) {
        // Music without its model (not downloaded yet) waits for it; the sounds are made now.
        val dir = BookFiles.ambience(context, sha).apply { mkdirs() }
        // «База звуков» first: a clip already made for another book is copied and nothing is generated for it.
        // Версия базы, из которой взяты звуки событий: без неё sync() принял бы их за устаревшие и удалил.
        val manifest0 = readManifest(context, sha).put("bank", SoundBank.version(context)).put(MUSIC_KEY, MUSIC_VERSION).put(LUFS_KEY, Loudness.TARGET_LUFS).put(MIX_KEY, MIX_VERSION)
        val requested = missing(context, sha, scenes) + thin(context, sha, scenes)
        val searches = AmbienceSettings.searchThreads(context.getSharedPreferences("SupertonicPrefs", 0))
        // One lookup for all variants of a place; ready files immediately enter the encoder queue while other
        // places are still being searched/downloaded. No whole-book prefetch barrier and no queued PCM arrays.
        val inFlightMusic = requested.filter { it.music }.mapTo(HashSet()) { File(dir, it.file).absolutePath }
        val groups = requested.groupBy { job -> if (!job.event && !job.music) "scene:${job.bankPrompt}" else job.file }.values.toList()
        val taken = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val counter = java.util.concurrent.atomic.AtomicInteger(0)
        val encThreads = bankThreads(context)
        Log.i("Ambience", "sound pipeline: ${groups.size} lookups, ${requested.size} clips, search=$searches encode=$encThreads PCM<=$encThreads")
        ClipRetrievalPipeline(groups, searches, encThreads,
            lookup = { group ->
                if (cancelled()) throw InterruptedException("cancelled")
                val sources = try { bankSources(context, group.first(), sha.hashCode(), true, cancelled, inFlightMusic) }
                catch (e: InterruptedException) { throw e }
                catch (e: Exception) { Log.w("Ambience", "lookup ${group.first().file}: ${e.javaClass.simpleName}; generation"); emptyList() }
                group to sources
            },
            expand = { (group, sources) -> group.map { listOf(it) to sources } },
            encode = { (group, sources) ->
                for (job in group) {
                    if (cancelled()) throw InterruptedException("cancelled")
                    val had = job.id.startsWith("k_") && File(dir, job.file).isFile
                    if (adoptFromBank(context, dir, job, sha.hashCode(), cancelled = cancelled, preparedSources = sources)) {
                        taken.add(job.file)
                        synchronized(manifest0) { manifest0.put(job.id, job.recipe) }
                    }
                    // Добор вариантов: одна попытка на вид (ничего нового нет — больше не спрашиваем сеть).
                    if (had) synchronized(manifest0) { manifest0.put(MORE_KEY + job.id, EventVariants.files(File(dir, job.file)).size) }
                    progress(counter.incrementAndGet(), requested.size, "Готовый звук: ${job.label}")
                }
            }).run()
        // Голос без настоящей записи не генерируется: старый клип (сгенерированный раньше) убираем — лучше тишина.
        for (job in requested) if (job.human && job.file !in taken) {
            val base = job.file.removeSuffix(".m4a")
            dir.listFiles()?.filter { it.name == job.file || Regex(Regex.escape(base) + "_\\d+\\.m4a").matches(it.name) }?.forEach { it.delete() }
            synchronized(manifest0) { manifest0.remove(job.id) }
            Log.i("Ambience", "no real recording for ${job.id}: silent")
        }
        // Генератор — последний вариант: событие, которого нет ни в базах, ни в интернете, делается, только если книга
        // повторяет его больше двух раз. Реже — тишина (фон места там и так звучит), а не минуты счёта генератора.
        val rare = requested.filter { it.file !in taken && !it.human && it.event && it.mentions < GENERATE_MIN_MENTIONS }
        if (rare.isNotEmpty()) Log.i("Ambience", "${rare.size} rare event sounds not found in banks/online: silent, not generated")
        val todo = requested.filter { it.file !in taken && !it.human && it !in rare }
        val reused = taken.size
        if (reused > 0 || requested.any { it.human && it.file !in taken }) {
            manifest(context, sha).writeText(manifest0.toString())
            Log.i("Ambience", "$reused sounds taken from the bank, no generation")
        }
        if (todo.isEmpty()) return
        // A music model is downloaded only after all ready/online music sources have missed.
        if (downloadMusic && todo.any { it.music } && !AmbienceModel.musicReady(context)) {
            kotlinx.coroutines.runBlocking {
                AmbienceModel.download(context) { text, _ ->
                    if (cancelled()) throw InterruptedException("cancelled")
                    progress(reused, requested.size, text)
                }
            }
        }
        if (!AmbienceModel.ready(context)) {
            Log.i("Ambience", "${todo.size} sounds await a generator; ready bank clips kept")
            return
        }
        // Один генератор и одна NPU-сессия на пачку подряд идущих клипов одной модели (малая, средняя для событий,
        // музыка) и одного места счёта DiT.
        val prefs = context.getSharedPreferences("SupertonicPrefs", 0)
        val available = todo.filter { !it.music || AmbienceModel.musicReady(context) }
        val aliases = MusicReuse.duplicates(available.filter { it.music }.map { MusicReuse.Clip(it.file, it.prompt, it.seconds) })
        val duplicateFiles = aliases.values.flatten().toSet()
        val ordered = available.filter { it.file !in duplicateFiles }.sortedBy { genOf(context, it).ordinal }
        if (ordered.isEmpty()) return
        val place = HashMap<Job, Int>().apply { ordered.forEachIndexed { i, job -> put(job, i) } }
        var npu: Sa3Generator.NpuDit? = null
        var generator: Sa3Generator? = null
        var mode: Gen? = null
        // Сбой NPU посреди книги (QNN 1007 «SSR detected» — перезапуск CDSP) не отключает NPU до конца книги:
        // остаток пачки считает CPU, а следующая пачка пробует NPU снова после паузы (как у Kokoro и Tera).
        var npuFailures = 0
        var npuRetryAt = 0L
        try {
            val doc = readManifest(context, sha).put("bank", SoundBank.version(context)).put(MUSIC_KEY, MUSIC_VERSION).put(MIX_KEY, MIX_VERSION)
            for (batch in batches(context, ordered)) {
                if (cancelled()) throw InterruptedException("cancelled")
                if (mode != batch.gen) {
                    generator?.npuDecoder?.close(); generator?.close(); npu?.close(); npu = null
                    val keep = if (prefs.contains(AmbienceSettings.KEEP_MODELS)) AmbienceSettings.keepModels(prefs)
                        else !lowRamDevice(context)
                    generator = when (batch.gen) {
                        Gen.MUSIC -> AmbienceModel.musicGenerator(context, threads, null, keep).also {
                            // Одна тяжёлая NPU-модель за раз: средняя модель и большой декодер вместе на NPU не помещались
                            // в память (ядро выгружало процесс). DiT на NPU — декодер на процессоре конвейером (скорость та
                            // же, ~12 с на фрагмент); DiT на процессоре — декодер на NPU.
                            if (!(batch.npu && AmbienceModel.npuPlanned(context, true)))
                                it.npuDecoder = AmbienceModel.largeDecoderNpu(context, onCompile = {
                                    progress(place[batch.jobs.first()] ?: 0, ordered.size, "подготовка NPU: большой декодер (один раз)") })
                        }
                        Gen.MEDIUM_SFX -> AmbienceModel.mediumSfxGenerator(context, threads, keep)
                        Gen.SMALL -> Sa3Generator(AmbienceModel.root(context), threads, null, keep = keep)
                    }
                    mode = batch.gen
                }
                // HTP-сессия живёт только пока делаются клипы, которые идут на NPU; 1–3 ГБ на прочие не держим.
                if (!batch.npu && npu != null) { npu!!.close(); npu = null }
                if (batch.npu && npu == null && SystemClock.elapsedRealtime() >= npuRetryAt) npu = AmbienceModel.npuDit(context,
                    music = batch.gen != Gen.SMALL, model = if (batch.gen == Gen.MEDIUM_SFX) AmbienceModel.MEDIUM_MUSIC else null,
                    onCompile = { k, n -> progress(place[batch.jobs.first()] ?: 0, ordered.size, "подготовка NPU, часть $k из $n (один раз)") })
                generator!!.attachNpu(npu)
                // Музыка: DiT уже на NPU — большой декодер тоже на NPU, если хватает памяти (иначе — процессор).
                if (batch.gen == Gen.MUSIC && npu != null && generator!!.npuDecoder == null && AmbienceModel.decoderWithDit(context))
                    generator!!.npuDecoder = AmbienceModel.largeDecoderNpu(context, onCompile = {
                        progress(place[batch.jobs.first()] ?: 0, ordered.size, "подготовка NPU: большой декодер (один раз)") })
                generator!!.npuShort = AmbienceSettings.npuShort(prefs)
                if (npu != null) {
                    // Конвейер: NPU считает DiT следующего клипа, пока CPU декодирует предыдущий.
                    val wall = SystemClock.elapsedRealtime(); val cpu = Process.getElapsedCpuTime()
                    val g = generator!!
                    fun produceNpu(job: Job) = job to g.latents(job.prompt, job.seconds, job.seed, Sa3Generator.Track(cancelled))
                    fun save(job: Job, result: Sa3Generator.Result, onNpu: Boolean = true) {
                        progress(place[job] ?: 0, ordered.size, job.label)
                        synchronized(doc) { saveClip(context, sha, dir, doc, job, result, npu = onNpu, aliases = aliases, allJobs = available) }
                    }
                    // Третье звено: громкость + AAC (~1,2 с на клип 30 с) в своём потоке, пока декодер берёт следующий
                    // клип. Раньше декодер ждал сохранения, и клип занимал декод + сохранение (~3 с вместо ~1,8 с).
                    // Очередь сохранения не длиннее двух клипов (PCM 30 с ≈ 10 МБ каждый).
                    val saver = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "sa3-save") }
                    val pending = java.util.ArrayDeque<java.util.concurrent.Future<*>>()
                    fun drain(keep: Int) { while (pending.size > keep) pending.removeFirst().get() }
                    fun hand(job: Job, result: Sa3Generator.Result) { drain(1); pending.addLast(saver.submit(java.util.concurrent.Callable { save(job, result) })) }
                    // NPU снова после сбоя: DiT и (у музыки) большой декодер, если он был на NPU.
                    val decoderOnNpu = g.npuDecoder != null
                    fun reopen(): Boolean {
                        npu = AmbienceModel.npuDit(context, music = batch.gen != Gen.SMALL,
                            model = if (batch.gen == Gen.MEDIUM_SFX) AmbienceModel.MEDIUM_MUSIC else null)
                        g.attachNpu(npu)
                        if (npu != null && decoderOnNpu && g.npuDecoder == null) g.npuDecoder = AmbienceModel.largeDecoderNpu(context)
                        return npu != null
                    }
                    try {
                        var rest = batch.jobs.filter { !File(dir, it.file).isFile }
                        while (rest.isNotEmpty()) {
                            if (cancelled()) throw InterruptedException("cancelled")
                            if (npu == null) {
                                // После сбоя NPU ждёт паузу (30 с, 1, 2… мин): пока — процессор, по клипу, потом NPU снова,
                                // а не весь остаток пачки на процессоре (музыка — 14 с вместо ~8 на клип и нагрев).
                                if (SystemClock.elapsedRealtime() >= npuRetryAt) {
                                    if (!reopen()) npuRetryAt = SystemClock.elapsedRealtime() + com.brahmadeo.supertonic.tts.utils.Npu.retryDelayMs(++npuFailures)
                                    else Log.i("Ambience", "NPU back after a failure, ${rest.size} clips left")
                                    continue
                                }
                                val job = rest.first()
                                drain(0)
                                save(job, g.generate(job.prompt, job.seconds, job.seed, cancelled), onNpu = false)
                                rest = rest.drop(1)
                                continue
                            }
                            try {
                                if (g.npuDecoder != null) {
                                    // Декодер тоже на NPU: модель и декодер строго по очереди в одном потоке (как «Своя
                                    // музыка»). Два потока с двумя NPU-контекстами роняли DSP (PD_ERR, 4 ноября); по времени
                                    // это то же — HTP один, они и так шли по очереди.
                                    for (job in rest) {
                                        if (cancelled()) throw InterruptedException("cancelled")
                                        val (_, latents) = produceNpu(job)
                                        hand(job, g.decode(latents, job.seconds))
                                    }
                                } else ClipPipeline(rest,
                                    produce = { job -> produceNpu(job) },
                                    consume = { (job, latents) -> hand(job, g.decode(latents, job.seconds)) }).run()
                                drain(0)
                                npuFailures = 0
                                rest = emptyList()
                            } catch (e: InterruptedException) {
                                throw e
                            } catch (e: Throwable) {
                                // Клипы, уже отданные на сохранение, дописываем (их PCM готов).
                                runCatching { drain(0) }
                                rest = rest.filter { !File(dir, it.file).isFile }
                                Log.w("Ambience", "NPU failed mid-batch, ${rest.size} clips left " +
                                    "(${e.javaClass.simpleName}: ${e.message}); CPU until the NPU is retried")
                                runCatching { npu!!.close() }
                                npu = null
                                g.attachNpu(null)
                                // Сбой DSP рушит и сессии декодера: его тоже закрываем, до возврата NPU декодирует процессор.
                                g.npuDecoder?.let { runCatching { it.close() } }; g.npuDecoder = null
                                npuRetryAt = SystemClock.elapsedRealtime() + com.brahmadeo.supertonic.tts.utils.Npu.retryDelayMs(++npuFailures)
                            }
                        }
                        Log.i("Ambience", "batch ${batch.gen} clips=${batch.jobs.size} " +
                            "wall=${SystemClock.elapsedRealtime() - wall} cpu=${Process.getElapsedCpuTime() - cpu}")
                    } catch (e: InterruptedException) {
                        saver.shutdownNow()
                        runCatching { saver.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS) }
                        throw e
                    } finally {
                        saver.shutdown()
                    }
                } else {
                    for (job in batch.jobs) {
                        if (cancelled()) throw InterruptedException("cancelled")
                        thermalCooldown(context, cancelled)
                        progress(place[job] ?: 0, ordered.size, job.label)
                        saveClip(context, sha, dir, doc, job, generator!!.generate(job.prompt, job.seconds, job.seed, cancelled), npu = false, aliases = aliases, allJobs = available)
                    }
                }
            }
            progress(ordered.size, ordered.size, "")
        } finally {
            runCatching { generator?.npuDecoder?.close() }
            runCatching { generator?.close() }
            runCatching { npu?.close() }
        }
    }

    /** Чем делается клип: малой моделью, средней (звуки событий по выбору) или моделью музыки. */
    private enum class Gen { SMALL, MEDIUM_SFX, MUSIC }

    private fun genOf(context: Context, job: Job): Gen = when {
        job.music -> Gen.MUSIC
        job.event && AmbienceSettings.eventsMedium(context.getSharedPreferences("SupertonicPrefs", 0)) &&
            AmbienceModel.mediumReady(context) -> Gen.MEDIUM_SFX
        else -> Gen.SMALL
    }

    /** Клипы с общим генератором и общей NPU-сессией: подряд идущие, одной модели и одного места счёта DiT — на NPU
     * он идёт у клипов точной длины графа (30 с), а при «Короткие звуки на NPU» и у более коротких. */
    private class Batch(val gen: Gen, val npu: Boolean) { val jobs = ArrayList<Job>() }

    private fun batches(context: Context, ordered: List<Job>): List<Batch> {
        val short = AmbienceSettings.npuShort(context.getSharedPreferences("SupertonicPrefs", 0))
        val planned = HashMap<Gen, Boolean>()
        val out = ArrayList<Batch>()
        for (job in ordered) {
            val gen = genOf(context, job)
            val npu = planned.getOrPut(gen) {
                when (gen) {
                    Gen.SMALL -> AmbienceModel.npuPlanned(context, false)
                    Gen.MUSIC -> AmbienceModel.npuPlanned(context, true)
                    Gen.MEDIUM_SFX -> AmbienceModel.mediumNpuPlanned(context)
                }
            } && Sa3Generator.fitsGraph(Sa3Generator.latentsFor(job.seconds), AmbienceModel.NPU_LENGTH, short)
            val last = out.lastOrNull()
            if (last == null || last.gen != gen || last.npu != npu) out.add(Batch(gen, npu))
            out.last().jobs.add(job)
        }
        return out
    }

    /** Всё, что делается с готовым звуком: выравнивание громкости, AAC в папку книги, строка манифеста и копия в
     * базу звуков. В конвейере это второй поток, пока первый считает следующий клип. */
    private fun saveClip(context: Context, sha: String, dir: File, doc: JSONObject, job: Job,
                         result: Sa3Generator.Result, npu: Boolean, aliases: Map<String, List<String>> = emptyMap(), allJobs: List<Job> = emptyList()) {
        val saveStart = SystemClock.elapsedRealtime()
        val pcm = result.pcm
        if (job.music && MusicEnhance.enabled(context)) MusicEnhance.apply(pcm, Sa3Generator.SAMPLE_RATE)
        val event = job.id.startsWith("k_") || job.id.startsWith("e")
        // Генератор выдал мелодию вместо действия («поцелуй» шарманкой): клип не сохраняется и не идёт в базу.
        if (event && !job.music && EventTone.brokenPcm(pcm, Sa3Generator.SAMPLE_RATE, job.id.removePrefix("k_"), job.prompt)) {
            Log.i("Ambience", "${job.file}: tonal defect, skipped"); return
        }
        // Защита от тишины и NaN/Inf на сгенерированном фоне локации: битый PCM не сохраняется.
        if (!event && !job.music) {
            var peak = 0f
            var bad = false
            for (s in pcm) {
                if (!s.isFinite()) { bad = true; break }
                val a = kotlin.math.abs(s)
                if (a > peak) peak = a
            }
            if (bad || peak < 1e-4f) {
                Log.w("Ambience", "${job.file}: silent or non-finite bed PCM (peak=$peak), skipped"); return
            }
        }
        // Звук события выравнивают по самой громкой четверти секунды, а не по интегральной: у короткого клипа
        // интегральная почти вся из тишины, а по пику щелчок выходил громче шороха. Так событие из базы, из
        // Freesound, из старой базы и созданное на телефоне звучат одинаково.
        val gain = if (event) Loudness.normalizeMomentary(pcm, Sa3Generator.SAMPLE_RATE, Loudness.EVENT_LUFS, -1.5)
            else if (job.music) Loudness.normalize(pcm, Sa3Generator.SAMPLE_RATE, Loudness.MUSIC_LUFS, maxPeakDb = Loudness.MUSIC_PEAK_DB)
            else Loudness.normalize(pcm, Sa3Generator.SAMPLE_RATE, Loudness.TARGET_LUFS)
        // Сначала во временный файл: оборванная запись (сбой, остановка) не должна выглядеть готовым клипом —
        // по наличию файла решается, что делать заново.
        val part = File(dir, job.file + ".part")
        try { AacFile.write(part, pcm, bitrate = BITRATE) }
        catch (e: CodecGuard.Hung) {
            // Кодировщик сорвался на этом клипе: пропускаем его (досчитается при следующей генерации), пачка идёт дальше.
            part.delete(); Log.w("Ambience", "${job.file}: ${e.message}; skipped"); return
        }
        check(part.renameTo(File(dir, job.file))) { "Не удалось сохранить ${job.file}" }
        SoundCredits.note(context, dir, job.file, null)
        // The bank grows: a sound made for this book is reused by the next one for free.
        if (!job.music && job.id.startsWith("k_") && SoundBank.on(context))
            SoundBank.store(context, job.id.removePrefix("k_"), File(dir, job.file),
                custom = !com.brahmadeo.supertonic.tts.books.EventKinds.known(job.id.removePrefix("k_")), prompt = job.prompt)
        for (name in aliases[job.file].orEmpty()) {
            val mirror = allJobs.first { it.file == name }
            val temp = File(dir, name + ".part")
            File(dir, job.file).copyTo(temp, overwrite = true)
            check(temp.renameTo(File(dir, name)))
            doc.put(mirror.id, mirror.recipe)
            Log.i("Ambience", "identical mood request reused ${job.file} -> $name")
        }
        doc.put(job.id, job.recipe).put(LUFS_KEY, Loudness.TARGET_LUFS)
        manifest(context, sha).writeText(doc.toString())
        Log.i("Ambience", "Sound ${job.file} ready (gain ${"%.1f".format(gain)} dB, npu=$npu, music=${job.music}, " +
            result.stages.joinToString(" ") { "${it.name}=${it.wallMs}" } + " save=${SystemClock.elapsedRealtime() - saveStart})")
    }
}
