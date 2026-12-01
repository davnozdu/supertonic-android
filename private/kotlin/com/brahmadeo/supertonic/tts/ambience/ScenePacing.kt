package com.brahmadeo.supertonic.tts.ambience

import android.content.Context
import android.content.SharedPreferences
import com.brahmadeo.supertonic.tts.books.TensionIndex

/**
 * Темп аудиоспектакля по сцене (часть «Нагнетания напряжения»). Всё решается по САМОЙ фразе в момент её синтеза:
 * уровень напряжения и «удар» берутся из разметки узнанной книги по словам фразы, а не по тому, что звучит сейчас
 * (синтез идёт на несколько фраз вперёд). Звук уходит в читалку потоком, поэтому тишину можно только добавить —
 * ни одна пауза модели не укорачивается.
 *
 *  - Темп по сцене: в спокойном месте (уровень 0) после предложения добавляется [CALM_PAUSE_MS] — неспешный рассказ.
 *  - Темп речи рассказчика: спокойно чуть медленнее, напряжённо/кульминация чуть быстрее ([tempo]); реплики персонажей
 *    не трогаются. Скорость входит в ключ кэша звука, поэтому повторное чтение звучит так же.
 *  - Пауза перед кульминацией: тишина [PEAK_PAUSE_MS] перед абзацем, где напряжение поднялось до пика; фон на это время
 *    приглушается.
 *  - Пауза при смене места: [SCENE_PAUSE_MS] перед первым абзацем нового места.
 *  - Музыкальная перебивка: после развязки (напряжение спало) речь ждёт [INTERLUDE_MS], а музыка и фон в это время
 *    поднимаются и снова уходят под голос.
 *
 * Каждая часть — свой переключатель, по умолчанию включён; всё вместе работает при включённом «Нагнетании
 * напряжения» и только у подготовленной книги с разметкой сцен.
 */
object ScenePacing {
    const val PACE = "ambience_scene_pace"
    const val TEMPO = "ambience_scene_tempo"
    const val PEAK = "ambience_peak_pause"
    const val SCENE = "ambience_scene_break"
    const val INTERLUDE = "ambience_interlude"
    /** «Живой фон места» (под «Нагнетанием»): записи с характерными звуками места чаще и быстрее при напряжении. */
    const val LIVE_VARIANTS = "ambience_live_variants"
    /** Активные места (гроза, толпа, бой, улица, огонь, море) при напряжении громче, а не тише. */
    const val LIVE_ACTIVE = "ambience_live_active"
    /** «Тревожные» записи места: при подготовке звуков для мест с напряжением ≥ 2; при нагнетании фон переходит на них. */
    const val TENSE_CLIPS = "ambience_tense_clips"
    fun liveVariants(prefs: SharedPreferences) = on(prefs, LIVE_VARIANTS)
    fun liveActive(prefs: SharedPreferences) = on(prefs, LIVE_ACTIVE)
    fun tenseClips(prefs: SharedPreferences) = on(prefs, TENSE_CLIPS)
    /** Сколько «тревожных» записей у места. */
    const val TENSE_VARIANTS = 2

    /** Описание «тревожной» записи: то же место, ситуация обостряется — общее для любого места и жанра. */
    fun tensePrompt(sound: String) = "$sound, the situation escalates sharply: much louder, dense and chaotic, agitated and alarming, rising intensity, dramatic and tense"

    private val ACTIVE = Regex("(?i)\\b(storm|thunder|lightning|rain|downpour|hail|wind|gale|blizzard|snowstorm|crowd|people|market|street|traffic|city|battle|war|gunfire|fight|riot|fire|flames|burning|sea|ocean|waves|surf|river|waterfall|train|station|factory|machinery|tavern|pub|bar|party|ball|festival)\\b")
    /** Место, которое само может «разыграться»: при нагнетании его фон громче, а не уходит под музыку. */
    fun activePlace(description: String) = ACTIVE.containsMatchIn(description)
    /** Громкость фона по уровню напряжения: активное место растёт, тихое уступает музыке (как было). */
    fun bedGain(level: Int, active: Boolean): Float =
        if (active) floatArrayOf(1f, 1.15f, 1.45f, 1.8f)[level.coerceIn(0, 3)] else floatArrayOf(1f, 0.95f, 0.85f, 0.75f)[level.coerceIn(0, 3)]

    /** «Тревожная» запись места громче обычной на +4 дБ: все записи мест при подготовке выравниваются к одной
     * громкости, и «громче» из описания генератору после выравнивания пропадало. */
    const val TENSE_GAIN = 1.6f

    const val CALM_PAUSE_MS = 120
    const val PEAK_PAUSE_MS = 900
    const val SCENE_PAUSE_MS = 700
    const val INTERLUDE_MS = 3500

    data class Pace(val level: Int?, val beat: Int?)
    val NONE = Pace(null, null)

    private fun on(prefs: SharedPreferences, key: String) = AmbienceSettings.tension(prefs) && prefs.getBoolean(key, true)
    fun pace(prefs: SharedPreferences) = on(prefs, PACE)
    fun tempoOn(prefs: SharedPreferences) = on(prefs, TEMPO)
    fun peak(prefs: SharedPreferences) = on(prefs, PEAK)
    fun scene(prefs: SharedPreferences) = on(prefs, SCENE)
    fun interlude(prefs: SharedPreferences) = on(prefs, INTERLUDE)

    /** Скорость речи рассказчика по уровню: −7 % спокойно, +7 % напряжённо, +10 % на пике (при «Выразительности» 100 %). */
    fun tempo(level: Int?, expressiveness: Float = 1f): Float =
        1f + ((when (level) { 0 -> 0.93f; 2 -> 1.07f; 3 -> 1.1f; else -> 1f }) - 1f) * expressiveness.coerceIn(0f, 2f)

    /** Тишина перед фразой по её «удару» (только включённые части), мс. */
    fun leadMs(prefs: SharedPreferences, beat: Int?): Int = when (beat) {
        TensionIndex.BEAT_PEAK -> if (peak(prefs)) PEAK_PAUSE_MS else 0
        TensionIndex.BEAT_INTERLUDE -> if (interlude(prefs)) INTERLUDE_MS else if (scene(prefs)) SCENE_PAUSE_MS else 0
        TensionIndex.BEAT_SCENE -> if (scene(prefs)) SCENE_PAUSE_MS else 0
        else -> 0
    }

    /** Добавочная тишина после конца предложения, мс. */
    fun tailMs(prefs: SharedPreferences, level: Int?, text: String): Int =
        if (level == 0 && pace(prefs) && text.trimEnd('"', '\'', '»', '”', ')', ']', ' ').lastOrNull() in listOf('.', '!', '?', '…')) CALM_PAUSE_MS else 0

    /** Уровень и «удар» фразы из разметки книги, которую сейчас узнала читалка. */
    fun of(context: Context, text: String): Pace {
        val prefs = context.getSharedPreferences("SupertonicPrefs", 0)
        if (!AmbienceSettings.tension(prefs)) return NONE
        val book = com.brahmadeo.supertonic.tts.books.BookMatcher.recognised.value?.book ?: return NONE
        val index = runCatching { com.brahmadeo.supertonic.tts.books.BookLibrary.scenes(context, book).tension }.getOrNull() ?: return NONE
        if (index.isEmpty) return NONE
        return Pace(index.find(text, emptyList()), index.beat(text))
    }

    /** Огибающая «удара» через [t] мс после начала тишины длиной [ms] (чистая функция, проверяется тестом). */
    fun envelope(kind: Int, t: Long, ms: Long, music: Boolean): Float {
        if (kind == 0 || t < 0 || ms <= 0) return 1f
        return when (kind) {
            1 -> { // стихание: 0,2 с вниз, держится, к концу тишины назад
                val low = HUSH
                val back = (ms - HUSH_BACK_MS).coerceAtLeast(HUSH_DOWN_MS)
                when {
                    t < HUSH_DOWN_MS -> 1f - (1f - low) * t / HUSH_DOWN_MS
                    t < back -> low
                    t < ms -> low + (1f - low) * (t - back) / (ms - back).coerceAtLeast(1)
                    else -> 1f
                }
            }
            else -> { // подъём: 0,8 с вверх, держится, за 1,2 с до речи вниз
                val top = if (music) SWELL_MUSIC else SWELL_BED
                val down = (ms - SWELL_DOWN_MS).coerceAtLeast(SWELL_UP_MS)
                when {
                    t < SWELL_UP_MS -> 1f + (top - 1f) * t / SWELL_UP_MS
                    t < down -> top
                    t < ms -> top - (top - 1f) * (t - down) / (ms - down).coerceAtLeast(1)
                    else -> 1f
                }
            }
        }
    }
    private const val HUSH = 0.35f
    private const val HUSH_DOWN_MS = 200L
    private const val HUSH_BACK_MS = 250L
    private const val SWELL_MUSIC = 2.0f
    private const val SWELL_BED = 1.4f
    private const val SWELL_UP_MS = 800L
    private const val SWELL_DOWN_MS = 1200L
}
