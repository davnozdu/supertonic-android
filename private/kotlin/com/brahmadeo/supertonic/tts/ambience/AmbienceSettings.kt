package com.brahmadeo.supertonic.tts.ambience

import android.content.SharedPreferences

/** Location sounds and background music can both be on: in a scene with a location sound it plays, everywhere else
 * (narration without a scene, places not recognised, books without locations) the music; never both at once
 * (BackgroundMusic switches between them). */
object AmbienceSettings {
    const val ENABLED = "ambience_enabled"
    const val VOLUME = "ambience_volume"
    const val DEFAULT_VOLUME = 30
    private const val MUSIC = "background_music_enabled"

    /** Sound variants per scene (2–8, default 3): steady background, then one with each of the place's events, again
     * with new seeds; played in a random order. */
    const val VARIANTS = "ambience_variants"
    const val DEFAULT_VARIANTS = 3
    /** «Сглаживать резкие звуки»: a compressor keeps the events (a whistle) close to the background level. */
    const val TAME = "ambience_tame"
    /** «Накладывать звуки»: следующий звук события не ждёт, пока отзвучит предыдущий (до трёх сразу). Выключено —
     * звуки идут строго по одному, тесные абзацы часть звуков пропускают. Включено по умолчанию: так задумано,
     * чтобы плотная сцена не превращалась в очередь из восьми секунд. */
    const val MIX = "ambience_mix_events"
    fun mix(prefs: SharedPreferences) = prefs.getBoolean(MIX, true)
    /** Порог срабатывания: пауза между началами звуков событий, мс (ползунок 0…3000). По умолчанию 800 мс —
     * клип в 2–3 с ещё звучит, когда начинается следующий, и сцена звучит слитно, а не очередью. */
    const val GAP = "ambience_event_gap_ms"
    const val DEFAULT_GAP = 800
    const val MIX_FROM_MS = 800
    fun eventGap(prefs: SharedPreferences) = prefs.getInt(GAP, DEFAULT_GAP).coerceIn(0, 3000)
    fun mixFor(gap: Int) = gap < MIX_FROM_MS

    /** «Дыхание звука»: a new scene is a little louder for a moment, the background dips under speech. Off by default. */
    const val BREATHE = "ambience_breathe"
    /** «Переходы между главами»: the background fades out and back at a new section. Off by default. */
    const val CHAPTERS = "ambience_chapters"

    /** «Звуки событий»: short sounds of what the text describes (a door slams). Off by default. */
    /** «База готовых звуков»: брать клипы из общей базы и дописывать в неё то, что сделано для книги. Включено
     * по умолчанию — это и есть «стоимость ноль»: готовый звук не генерируется заново. */
    const val FREESOUND = "freesound_online_enabled"
    /** Сколько запросов к онлайн-базе идёт одновременно при подготовке книги (1–12). */
    const val SEARCH_THREADS = "freesound_threads"
    fun searchThreads(prefs: android.content.SharedPreferences) = prefs.getInt(SEARCH_THREADS, 4).coerceIn(1, 12)
    const val REAL_EVENTS = "sound_bank_real_events"
    const val REAL_SCENES = "sound_bank_real_scenes"
    fun realEvents(prefs: SharedPreferences) = prefs.getBoolean(REAL_EVENTS, false)
    fun realScenes(prefs: SharedPreferences) = prefs.getBoolean(REAL_SCENES, false)
    fun bankRecipe(prefs: SharedPreferences, event: Boolean): String = if (event)
        "banks-v3:real=${realEvents(prefs)}:legacy=${soundBank(prefs)}:online=${prefs.getBoolean(FREESOUND, false)}"
        else "scene-bank-v10:real=${realScenes(prefs)}:online=${prefs.getBoolean(FREESOUND, false)}"
    const val SOUND_BANK = "sound_bank"
    fun soundBank(prefs: SharedPreferences) = prefs.getBoolean(SOUND_BANK, true)

    const val EVENTS = "ambience_events"
    fun events(prefs: SharedPreferences) = prefs.getBoolean(EVENTS, false)
    const val HUMAN_REACTIONS = "ambience_human_reactions"
    fun humanReactions(prefs: SharedPreferences) = prefs.getBoolean(HUMAN_REACTIONS, true)
    /** «Живые повторы» (режим «Спектакль»): повтор звука — другой вариант, чуть другие темп/высота и громкость. */
    const val VARIATION = "ambience_event_variation"
    fun variation(prefs: SharedPreferences) = prefs.getBoolean(VARIATION, true) &&
        prefs.getInt("ambience_events_density", 2) >= 4
    /** «Громкость звуков событий» (0–100 %, its own slider): by default a little above the location sounds. */
    const val EVENTS_VOLUME = "ambience_events_volume"
    const val DEFAULT_EVENTS_VOLUME = 40
    fun eventsVolume(prefs: SharedPreferences) = prefs.getInt(EVENTS_VOLUME, DEFAULT_EVENTS_VOLUME).coerceIn(0, 100)

    /** «Длина звука события», секунды. Клип в базе 8 с — это запас и затухание; приложение играет только первые
     * [eventSeconds] секунд с плавным затуханием, а новые звуки сразу делаются такой длины. */
    const val EVENT_SECONDS = "ambience_event_seconds"
    const val DEFAULT_EVENT_SECONDS = 3f
    fun eventSeconds(prefs: SharedPreferences) =
        prefs.getFloat(EVENT_SECONDS, DEFAULT_EVENT_SECONDS).coerceIn(1f, 8f)

    /** «Звук раньше текста», мс: событие начинает звучать раньше своих слов, чтобы слышаться вместе с действием
     * (0 — ровно со словом). Клип у базы короткий только по воспроизведению, начало важнее. */
    const val EVENT_LEAD = "ambience_event_lead"
    const val DEFAULT_EVENT_LEAD = 500
    fun eventLead(prefs: SharedPreferences) = prefs.getInt(EVENT_LEAD, DEFAULT_EVENT_LEAD).coerceIn(0, 2000)

    /** «Музыка по настроению»: outside scenes the music of the passage's mood, generated for the book. Off by default. */
    const val MOOD_MUSIC = "ambience_mood_music"
    /** "scene" (default) — the mood of each passage; "chapter" — one mood per chapter. */
    const val MOOD_SCOPE = "ambience_mood_scope"
    fun moodMusic(prefs: SharedPreferences) = prefs.getBoolean(MOOD_MUSIC, false)
    /** «Расстояние до звука»: вдалеке — тише, за стеной или дверью — тише и глухо. По умолчанию включено. */
    const val DISTANCE = "ambience_events_distance"
    /** «Гул голосов в сценах»: люди вокруг героев (гости, публика, толпа) звучат в фоне места. По умолчанию включено. */
    const val CROWD = "ambience_crowd"
    fun crowd(prefs: SharedPreferences) = prefs.getBoolean(CROWD, true)
    fun distance(prefs: SharedPreferences) = prefs.getBoolean(DISTANCE, true)
    fun moodByChapter(prefs: SharedPreferences) = prefs.getString(MOOD_SCOPE, "scene") == "chapter"
    /** «По сценам»: an outside-scene mood plays at least this long (s) before the next mood replaces it — the text
     * changes mood every paragraph (weather, then sadness, then calm), the music should not. A new chapter or a
     * location still changes it at once. 0 — follow every passage. */
    const val MOOD_HOLD = "ambience_mood_hold"
    const val DEFAULT_MOOD_HOLD = 90
    fun moodHold(prefs: SharedPreferences) = prefs.getInt(MOOD_HOLD, DEFAULT_MOOD_HOLD).coerceIn(0, 300)

    /** «Нагнетание напряжения»: музыка следует уровню напряжения текста (0–3, ставит LLM при подготовке книги) —
     * сильнее фрагмент и громче по мере нарастания, в сцене с локацией музыка тихо входит под её фон на тревожных
     * местах. Нужна переподготовка книги (уровни) и новые фрагменты музыки. Выключено по умолчанию. */
    const val TENSION = "ambience_tension"
    fun tension(prefs: SharedPreferences) = prefs.getBoolean(TENSION, false)

    fun breathe(prefs: SharedPreferences) = prefs.getBoolean(BREATHE, false)
    fun chapters(prefs: SharedPreferences) = prefs.getBoolean(CHAPTERS, false)

    fun variants(prefs: SharedPreferences) = prefs.getInt(VARIANTS, DEFAULT_VARIANTS).coerceIn(2, 8)
    fun tame(prefs: SharedPreferences) = prefs.getBoolean(TAME, true)

    /** «Готовить NPU ночью»: an NPU graph not compiled yet is not compiled while making sounds (the CPU makes them);
     * a job compiles it when the phone charges and is idle. Off by default. */
    const val NPU_NIGHT = "ambience_npu_night"
    fun npuNight(prefs: SharedPreferences) = prefs.getBoolean(NPU_NIGHT, false)

    /** Генератор держит три графа открытыми всю подготовку книги: +650 МБ памяти, зато ~4 с с каждого клипа.
     * Включено по умолчанию — памяти на телефоне с избытком, а клипов на книгу десятки. */
    /** «Модель звуков событий»: small — Stable Audio 3 Small SFX, medium — Stable Audio 3 Medium (ей же сделана база
     * звуков: чище тембр, ~4× дольше на CPU). Средняя скачивается вместе со «Средней» моделью музыки. */
    const val EVENTS_MODEL = "ambience_events_model"
    fun eventsMedium(prefs: SharedPreferences) = prefs.getString(EVENTS_MODEL, "small") == "medium"

    /** «Короткие звуки на NPU · эксперимент»: клип короче 30 с считается готовым 30-секундным графом NPU с условием
     * длительности и обрезается. Без новых графов и компиляции; звук отличается от CPU-пути (там маска внимания). */
    const val NPU_SHORT = "ambience_npu_short"
    fun npuShort(prefs: SharedPreferences) = prefs.getBoolean(NPU_SHORT, false)

    const val KEEP_MODELS = "ambience_keep_models"
    fun keepModels(prefs: SharedPreferences) = prefs.getBoolean(KEEP_MODELS, true)

    fun enabled(prefs: SharedPreferences) = prefs.getBoolean(ENABLED, false)
    /** Since 5.0.6-beta42 the sounds have +10 dB of headroom: a volume set before (100 % was just audible) is moved
     * once to the new default, so the update does not make them 10 dB louder. */
    fun volume(prefs: SharedPreferences): Int {
        if (!prefs.getBoolean("ambience_volume_v2", false)) prefs.edit().remove(VOLUME).putBoolean("ambience_volume_v2", true).apply()
        return prefs.getInt(VOLUME, DEFAULT_VOLUME).coerceIn(0, 100)
    }

    fun setAmbience(prefs: SharedPreferences, on: Boolean) = prefs.edit().putBoolean(ENABLED, on).commit()

    /** For every place that switches the music on (switch, track choice, own MP3). */
    fun SharedPreferences.Editor.musicOn(): SharedPreferences.Editor = putBoolean(MUSIC, true)
}
