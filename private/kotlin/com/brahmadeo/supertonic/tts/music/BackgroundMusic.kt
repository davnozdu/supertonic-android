package com.brahmadeo.supertonic.tts.music

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes
import com.brahmadeo.supertonic.tts.spatial.SoundPlayer
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/** Separate decoder; no audio-focus request or media session to steal reader controls. In a scene of a prepared book
 * with location sounds («Фоновые звуки локаций») the location sound plays instead of the music; outside scenes the
 * music. The two never sound together: the switch is a crossfade (AmbiencePlayer) and the music pauses meanwhile. */
object BackgroundMusic {
    const val DEFAULT_VOLUME = 10
    private val reading = MusicReadingState()
    private val handler = Handler(Looper.getMainLooper())
    private var context: Context? = null
    private var prefs: SharedPreferences? = null
    private var player: SoundPlayer? = null
    private var loadedSource = ""
    private var prepared = false
    private var seeking = false
    private var savedPosition = 0
    private var failedTrack = ""
    private var previewVolume: Int? = null
    private val message = MutableStateFlow("")
    val status = message.asStateFlow()
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key.startsWith("background_music_") || key.startsWith("ambience_") || key == "voice_stereo_scene" || key == com.brahmadeo.supertonic.tts.spatial.HeadphoneScene.KEY) handler.post {
            if ((key == null || key == com.brahmadeo.supertonic.tts.ambience.AmbienceSettings.HUMAN_REACTIONS) &&
                prefs?.let { !com.brahmadeo.supertonic.tts.ambience.AmbienceSettings.humanReactions(it) } == true)
                com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.stopHumanReactions()
            previewVolume = null
            failedTrack = ""
            if (key == "voice_stereo_scene" || key == com.brahmadeo.supertonic.tts.spatial.HeadphoneScene.KEY || key == com.brahmadeo.supertonic.tts.spatial.HeadphoneScene.BACKGROUND) {
                release(rememberPosition = true)
                com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.release()
            }
            update()
        }
    }
    private val idleRelease = Runnable {
        if (!reading.playing() || !enabled()) release(rememberPosition = true)
        if (!reading.playing()) com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.release()
    }
    /** Scene of each queued utterance (by owner and id), applied when it starts to sound; the current one. */
    private val scenes = java.util.concurrent.ConcurrentHashMap<Pair<Any, String?>, com.brahmadeo.supertonic.tts.ambience.AmbienceScenes.Tag>()
    /** Pace of each reader's voice (ms per word) and the utterance sounding now (its start and its words). */
    private val rates = java.util.concurrent.ConcurrentHashMap<Any, Float>()
    private val startedNotes = java.util.concurrent.ConcurrentHashMap<Pair<Any, String?>, Pair<Long, Int>>()
    @Volatile private var scene: com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.Scene? = null
    /** «Музыка по настроению» of the sounding utterance: played instead of the track where there is no scene. */
    @Volatile private var mood: com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.Scene? = null
    /** «Нагнетание напряжения»: уровень 0–3 звучащего места (null — выключено или книга без уровней). */
    @Volatile private var tension: Int? = null
    /** Текущий уровень напряжения (0–3) для динамического ритма пауз в диалогах. */
    @Volatile var currentTension: Int = 0; private set
    /** Сила фрагмента настроения по уровню: 0 — спокойный (_0), 1 — как описан (_1), 2–3 — напряжённый (_2). Ключ
     * сцены свой у каждой силы — смена уровня даёт плавный переход на другой фрагмент. */
    private fun intense(m: com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.Scene, level: Int): com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.Scene {
        val k = when { level <= 0 -> 0; level == 1 -> 1; else -> 2 }
        val files = m.files.filter { it.name.endsWith("_$k.m4a") }
        if (files.isEmpty()) return m
        return com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.Scene(m.key + "#" + k, m.name, files, m.prompt)
    }
    /** Громкость музыки по уровню: −2 дБ в покое, +2 и +3,5 дБ на напряжении и пике. */
    private val MUSIC_GAIN = floatArrayOf(0.8f, 1f, 1.25f, 1.5f)
    /** Музыка под звуком сцены: слышимая подложка на тревоге, заметное нагнетание на борьбе, мощный пик на кульминации. */
    private val LAYER_GAIN = floatArrayOf(0f, 0.65f, 1.15f, 1.65f)
    /** Scene and sounds of a file-mode sentence that has not started playing yet. */
    private class Pending(val tag: com.brahmadeo.supertonic.tts.ambience.AmbienceScenes.Tag, val text: String?, val release: Runnable)
    private val pendingTag = HashMap<Any, Pending>()
    private val stepExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "AmbienceStepClip").apply { isDaemon = true } }
    /** Fallback for a reader that never reports its playback start: release the held cues after this long. */
    private const val FILE_RELEASE_MS = 6_000L
    /** File-mode speech end: the reader never says «finished», so the duck is released by an estimate. */
    private val speechEnd = Runnable {
        speaking = false
        com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.speaking(false)
    }
    /** A reader that hands over one utterance at a time (Readest: QUEUE_FLUSH per sentence) leaves the queue empty
     * between sentences: the music plays through such a gap. An explicit stop, pause, timer or call stops it at once. */
    private const val GAP_MS = 4000L
    /** Two event sounds of one utterance start at least this far apart. */
    private const val MIN_EVENT_GAP_MS = 1200L
    @Volatile private var gapUntil = 0L
    private val gapEnd = Runnable { update() }
    /** A reader that synthesizes to files and plays them itself (KOReader's audiobook plugin) never says when its
     * audio plays or stops: each request holds the music for about as long as its speech, plus the gap. */
    @Volatile private var holdUntil = 0L
    private const val HOLD_AFTER_STOP_MS = 800L
    private val holdEnd = Runnable { update() }

    /** Last moment a reader's speech was sounding (elapsed since it — [quietMs]). */
    @Volatile private var lastSoundingAt = 0L
    /** Readers' playback callbacks are observed (TtsQueueObserver knows this SDK's protocol). */
    fun tracksReaders() = context != null && android.os.Build.VERSION.SDK_INT <= com.brahmadeo.supertonic.tts.llm.TtsQueueObserver.MAX_VERIFIED_SDK
    fun quietMs(): Long = if (reading.playing()) 0L else if (lastSoundingAt == 0L) Long.MAX_VALUE
        else android.os.SystemClock.uptimeMillis() - lastSoundingAt

    @Synchronized fun initialize(ctx: Context) {
        if (context != null) return
        context = ctx.applicationContext
        prefs = context!!.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE)
            .also { it.registerOnSharedPreferenceChangeListener(listener) }
    }
    fun enqueue(ctx: Context, owner: Any, id: String?, flush: Boolean, text: String? = null): Long {
        initialize(ctx)
        cancelCocoon()
        if (flush) scenes.keys.removeAll { it.first === owner }
        scenes[owner to id] = com.brahmadeo.supertonic.tts.ambience.AmbienceScenes.tag(ctx, owner, text, flush)
        return reading.enqueue(owner, id, flush).also { refresh() }
    }
    fun started(owner: Any, id: String?) {
        com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.speaking(true)
        speaking = true; handler.post(shape)
        scenes.remove(owner to id)?.let { found ->
            val next = found.scene
            // Темп чтения учится без тишины «удара» перед речью (ScenePacing), иначе перебивка в 3,5 с исказит его.
            val beatMs = prefs?.let { com.brahmadeo.supertonic.tts.ambience.ScenePacing.leadMs(it, found.beat) } ?: 0
            startedNotes[owner to id] = (android.os.SystemClock.uptimeMillis() + beatMs) to found.words
            handler.post { playMoments(found, owner) }
            if (next?.key != scene?.key) context?.let { com.brahmadeo.supertonic.tts.ambience.AmbienceScenes.trace(it, "sounding scene=${next?.key ?: "music"}") }
            scene = next; mood = found.mood; tension = found.tension; currentTension = (found.tension ?: 0).coerceIn(0, 3)
        } ?: context?.let { com.brahmadeo.supertonic.tts.ambience.AmbienceScenes.trace(it, "started without a tagged utterance") }
        reading.start(owner,id); refresh()
    }
    fun finished(owner: Any, id: String?, wasStarted: Boolean? = null) {
        if (wasStarted != false) pace(owner, id) else startedNotes.remove(owner to id)
        com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.speaking(false)
        speaking = false; handler.post(shape)
        val was = reading.playing()
        reading.finish(owner,id,wasStarted)
        if (was) lastSoundingAt = android.os.SystemClock.uptimeMillis()
        if (was && !reading.playing()) handler.post {
            gapUntil = android.os.SystemClock.uptimeMillis() + GAP_MS
            handler.removeCallbacks(gapEnd); handler.postDelayed(gapEnd, GAP_MS)
        }
        refresh()
    }
    fun rejected(owner: Any, token: Long) { reading.reject(owner,token); refresh() }
    /** [fileMode]: the reader writes sentences ahead and plays them itself (KOReader) — its scene and its sounds
     * wait for their own «playing» call (or, with an older plugin, a few seconds), so they come with the words. */
    fun hold(ctx: Context, ms: Long, owner: Any? = null, text: String? = null, fileMode: Boolean = false) {
        initialize(ctx)
        // A sentence asked for ahead just before the sleep timer paused the reader: the background goes on dissolving.
        if (cocoonActive() && com.brahmadeo.supertonic.tts.service.SleepTimer.blocked) return
        cancelCocoon()
        val tag = if (owner != null) com.brahmadeo.supertonic.tts.ambience.AmbienceScenes.tag(ctx, owner, text) else null
        handler.post {
            if (owner != null && tag != null) {
                if (fileMode) {
                    val release = Runnable { applyTag(owner, tag, true) }
                    pendingTag.remove(owner)?.let { handler.removeCallbacks(it.release) }
                    pendingTag[owner] = Pending(tag, text, release)
                    handler.postDelayed(release, FILE_RELEASE_MS)
                } else {
                    applyTag(owner, tag, false)
                }
            }
            holdUntil = maxOf(holdUntil, android.os.SystemClock.uptimeMillis() + ms)
            handler.removeCallbacks(holdEnd); handler.postAtTime(holdEnd, holdUntil)
            update()
        }
    }
    /** KOReader's plugin also calls stop() before every sentence it synthesizes: a held track keeps 1.5 s for the
     * next request (0.8 s), so a real pause still silences it. */
    /** Applies the scene and the sound cues of [tag] now: the sentence is sounding (queue) or the reader said so. */
    private fun applyTag(owner: Any, tag: com.brahmadeo.supertonic.tts.ambience.AmbienceScenes.Tag, fileMode: Boolean) {
        pendingTag.remove(owner)?.let { handler.removeCallbacks(it.release) }
        scene = tag.scene; mood = tag.mood; tension = tag.tension; currentTension = (tag.tension ?: 0).coerceIn(0, 3)
        // Плагин сообщает точный момент старта фразы, поэтому упреждение «раньше текста» работает и в файловом режиме.
        handler.post { playMoments(tag, owner) }
    }
    /** The reader reports the sentence that has just started sounding: release its held scene and cues. */
    fun playingNow(text: String) {
        handler.post {
            val want = text.trim().take(40)
            var hit: Any? = null
            for ((o, pending) in pendingTag) {
                val have = pending.text?.trim()?.take(40)
                if (want.isNotEmpty() && have != null && have == want) { hit = o; break }
            }
            val owner = hit ?: pendingTag.keys.firstOrNull() ?: return@post
            val pending = pendingTag[owner] ?: return@post
            applyTag(owner, pending.tag, true)
            // Голос под файл-режимом: приглушаем фон под речью, как в очереди (иначе «дыхание звука» не работает).
            com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.speaking(true)
            speaking = true
            handler.removeCallbacks(speechEnd)
            val ms = ((pending.text?.length ?: 0) * 30L + 400L).coerceIn(600L, 30_000L)
            handler.postDelayed(speechEnd, ms)
            context?.let { com.brahmadeo.supertonic.tts.ambience.AmbienceScenes.trace(it, "playing: held cues released") }
        }
    }
    /** The reader's connection is gone for good. */
    fun forget(owner: Any) { stop(owner); rates.remove(owner) }
    fun stop(owner: Any) {
        if (reading.playing()) lastSoundingAt = android.os.SystemClock.uptimeMillis()
        reading.stop(owner)
        scenes.keys.removeAll { it.first === owner } // utterances that will never sound
        startedNotes.keys.removeAll { it.first === owner }
        handler.post {
            gapUntil = 0L; handler.removeCallbacks(gapEnd); handler.removeCallbacks(speechEnd)
            speaking = false
            com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.speaking(false)
            val now = android.os.SystemClock.uptimeMillis()
            if (holdUntil > now + HOLD_AFTER_STOP_MS) { holdUntil = now + HOLD_AFTER_STOP_MS; handler.removeCallbacks(holdEnd); handler.postAtTime(holdEnd, holdUntil) }
        }
        refresh()
    }
    /** Читалка сообщила паузу: не ждём эвристику «между фразами», гасим фон сразу. */
    fun readerPaused() {
        handler.post {
            holdUntil = 0L; gapUntil = 0L
            handler.removeCallbacks(holdEnd); handler.removeCallbacks(gapEnd); handler.removeCallbacks(speechEnd)
            speaking = false
            com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.speaking(false)
            update()
        }
    }
    @Volatile private var cocoonUntil = 0L
    private var cocoonTotalMs = 0L
    private var cocoonFrom = 0f
    private val cocoonTick = object : Runnable {
        override fun run() {
            if (!cocoonActive()) { reading.stopTts(); update(); return }
            updateVolume()
            com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.refreshVolumes()
            handler.postDelayed(this, 1000L)
        }
    }

    /** «Кокон после паузы»: звучащий сейчас фон не обрывается вместе с голосом, а растворяется за [durationMs] от
     * уровня [from]. Возвращает false, если фон и так молчит. Только главный поток. */
    fun sleepCocoonTail(durationMs: Long, from: Float): Boolean {
        val music = prepared && target > 0f && runCatching { player?.isPlaying == true }.getOrDefault(false)
        if (!music && !com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.sounding) return false
        cocoonTotalMs = durationMs.coerceIn(10_000L, 300_000L)
        cocoonFrom = from.coerceIn(0f, 1f)
        cocoonUntil = android.os.SystemClock.uptimeMillis() + cocoonTotalMs
        handler.removeCallbacks(cocoonTick)
        handler.post(cocoonTick)
        return true
    }

    fun cocoonActive() = cocoonUntil > android.os.SystemClock.uptimeMillis()

    /** Кокон кончился или прерван: фон молчит, пока чтение не начнётся снова ([cancelCocoon]). Обычную громкость сразу
     * возвращать нельзя — затухающий плеер успел бы громко прозвучать. */
    private fun endCocoon() { if (cocoonUntil != 0L) cocoonUntil = 1L; handler.removeCallbacks(cocoonTick) }

    /** Чтение началось снова: оно звучит с обычной громкостью и не обрывается по окончании кокона. */
    private fun cancelCocoon() {
        if (cocoonUntil == 0L) return
        cocoonUntil = 0L
        handler.removeCallbacks(cocoonTick)
        refreshVolume()
    }

    internal fun cocoonGain(): Float {
        val until = cocoonUntil
        return if (until == 0L) 1f else cocoonLevel(until - android.os.SystemClock.uptimeMillis(), cocoonTotalMs, cocoonFrom)
    }

    fun stopTts() {
        handler.post {
            endCocoon()
            pendingTag.values.forEach { handler.removeCallbacks(it.release) }; pendingTag.clear()
            handler.removeCallbacks(speechEnd)
            speaking = false
            com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.speaking(false)
        }
        reading.stopTts(); currentTension = 0; endGap(); refresh()
    }
    fun app(ctx: Context, playing: Boolean, voiceTest: Boolean = false) { initialize(ctx); if (playing) cancelCocoon(); reading.app(playing,voiceTest); if (!playing || voiceTest) endGap(); refresh() }
    private fun endGap() { handler.post { gapUntil = 0L; holdUntil = 0L; handler.removeCallbacks(gapEnd); handler.removeCallbacks(holdEnd) } }
    fun volumePreview(percent: Int) { handler.post { previewVolume = percent.coerceIn(0,100); updateVolume() } }
    /** Refreshes music and ambience volumes (used during SleepTimer fade-out). */
    fun refreshVolume() { handler.post { updateVolume(); com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.refreshVolumes() } }
    internal data class Snapshot(val reading: Boolean,val prepared: Boolean,val playing: Boolean,val looping: Boolean,val position: Int)
    internal suspend fun snapshot(): Snapshot = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
        Snapshot(reading.playing(),prepared,runCatching { prepared && player?.isPlaying==true }.getOrDefault(false),
            runCatching { player?.isLooping==true }.getOrDefault(false),runCatching { if(prepared) player?.currentPosition ?: 0 else 0 }.getOrDefault(0))
    }
    private fun refresh() { handler.post {
        update()
    } }
    private fun enabled() = prefs?.getBoolean("background_music_enabled",false) == true
    /** Один ползунок «Громкость фона» на музыку и звуки мест: звук места в [AMBIENCE_RATIO] раза громче музыки
     * (так было по умолчанию: музыка 10 %, звуки 30 %) — клипы мест тише треков (−26 против −12,5 LUFS). */
    private fun ambienceVolume() = (volume() * AMBIENCE_RATIO).coerceAtMost(1f)
    private const val AMBIENCE_RATIO = 3f
    /** «Спектакль»: accompanying sounds at half the events slider (−6 dB), so they stay in the background. */
    private const val SOFT_EVENT = 0.5f
    /** «Расстояние до звука»: вдалеке и за стеной — заметно тише (−7 дБ). */
    private const val DISTANT = 0.45f
    private fun volume() = (previewVolume ?: prefs?.getInt("background_music_volume",DEFAULT_VOLUME) ?: DEFAULT_VOLUME).coerceIn(0,100) / 100f
    private fun updateVolume() { if (prepared) runCatching {
        val breathe = prefs?.let { com.brahmadeo.supertonic.tts.ambience.AmbienceSettings.breathe(it) } == true
        val g = (kotlin.math.sqrt(level) * volume() * (if (breathe) duck else 1f) * com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.chapterGain() *
            com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.beatGain(music = true) *
            com.brahmadeo.supertonic.tts.service.SleepTimer.backgroundGain() * cocoonGain()).coerceAtMost(1f)
        player?.setVolume(g, g)
    } }

    /** The moments an utterance brings when it starts to sound: the chapter dip with its transition sound (at the quiet
     * point) and every event sound when the voice reaches its words. The delay follows the pace learnt from the
     * reader's own utterances ([msPerWord]) — the same text at 2.5× sounds 2.5× faster than 180 words a minute. */
    private fun playMoments(tag: com.brahmadeo.supertonic.tts.ambience.AmbienceScenes.Tag, owner: Any? = null,
                            leadOverride: Float = -1f) {
        val ctx = context ?: return
        val p = prefs ?: return
        val S = com.brahmadeo.supertonic.tts.ambience.AmbienceSettings
        val player = com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer
        if (tag.chapter && S.chapters(p)) {
            player.chapter(); handler.post(shape)
            tag.chapterSound?.let { player.oneShot(ctx, it, 1200, ambienceVolume()) }
        }
        // «Удар» абзаца (ScenePacing): синтез поставил перед речью тишину [beatMs]. Перед кульминацией фон на это время
        // стихает, в перебивке музыка и фон поднимаются и уходят обратно под голос. События абзаца сдвигаются на ту же тишину.
        val P = com.brahmadeo.supertonic.tts.ambience.ScenePacing
        val beatMs = P.leadMs(p, tag.beat)
        if (beatMs > 0) when (tag.beat) {
            com.brahmadeo.supertonic.tts.books.TensionIndex.BEAT_PEAK -> player.hush(beatMs.toLong())
            com.brahmadeo.supertonic.tts.books.TensionIndex.BEAT_INTERLUDE -> if (P.interlude(p)) { player.swell(beatMs.toLong()); handler.post(shape) }
        }
        if (S.events(p) && tag.events.isNotEmpty()) {
            val per = owner?.let { msPerWord(it) } ?: 330f
            // Как у фона — по корню: ползунок в процентах, а слышимость ближе к корню (19 % ≈ −7 дБ, а не −14 дБ).
            val level = kotlin.math.sqrt(S.eventsVolume(p) / 100f)
            val lead = if (leadOverride >= 0f) leadOverride else S.eventLead(p).toFloat()
            // A dense paragraph may describe several actions: they are all marked, but two sounds never start closer
            // than [MIN_EVENT_GAP_MS] (a clip lasts 8 s and a pile-up is mud, not atmosphere). «Микс звуков» снимает
            // и эту паузу: звуки идут друг за другом вплотную и могут накладываться (AmbiencePlayer держит до трёх).
            val gapMs = S.eventGap(p)
            // Тумблер «Накладывать звуки» решает, ждать ли окончания предыдущего; ползунок задаёт паузу между началами.
            val mix = S.mix(p)
            val gap = gapMs.toLong()
            // Времена всех размеченных звуков куска: каждый у своего слова, но два звука никогда не начинаются
            // в один миг — даже при наложении они идут чередой (иначе плотный абзац звучит одним слипшимся ударом).
            // Tags can have been prepared before the switch changed: filter again when they start sounding.
            val moments = tag.events.filter { !it.humanReaction || S.humanReactions(p) }
            val wanted = moments.map { (it.word * per - lead).toLong() + beatMs }
            val starts = com.brahmadeo.supertonic.tts.ambience.EventMix.scheduled(wanted, mix, gap)
            var lastAt = -gap
            for ((i, moment) in moments.withIndex()) {
                val at = starts[i]
                if (!com.brahmadeo.supertonic.tts.ambience.EventMix.allowed(mix, gap, at, lastAt)) continue
                lastAt = at
                com.brahmadeo.supertonic.tts.ambience.AmbienceScenes.trace(ctx,
                    "event ${moment.file.name} at word ${moment.word} → ${at} ms (${"%.0f".format(per)} ms/word)")
                val far = S.distance(p) && moment.distance.isNotEmpty()
                val stage = if (com.brahmadeo.supertonic.tts.llm.VoiceEffects.stereo(ctx)) com.brahmadeo.supertonic.tts.llm.VoiceEffects.eventPan(ctx) else 0f
                // «ASMR-близость»: the quiet accompanying sounds of «Спектакль» (cloth, a cup, paper) are right around the
                // head — a side between 50° and 135°, 30–50 cm — instead of the stage at 2 m. Loud events stay where they were.
                val close = moment.soft && !far && com.brahmadeo.supertonic.tts.spatial.HeadphoneScene.background(ctx) &&
                    com.brahmadeo.supertonic.tts.spatial.HeadphoneScene.asmr(ctx)
                val rnd = kotlin.random.Random
                val pan = if (close) (if (rnd.nextBoolean()) 1f else -1f) * rnd.nextDouble(50.0, 135.0).toFloat() / 180f else stage
                val nearAt = if (close) rnd.nextDouble(0.15, 0.24).toFloat() else 1f
                // Close is louder by itself (no 2 m distance loss, near-field proximity): −6 dB keeps it as soft as before.
                player.oneShot(ctx, moment.file, at, level * (if (moment.soft) SOFT_EVENT else 1f) * (if (far) DISTANT else 1f) *
                    (if (close) 0.5f else 1f), mix,
                    humanReaction = moment.humanReaction, muffled = far && moment.distance == "behind", pan = pan, event = true,
                    fromNear = nearAt)
            }
        }
        // A character walking in the author's text: their footsteps move from where they stood to where they go, so the
        // movement is heard even while they are silent (headphone scene). Soft, under the events slider.
        if (S.events(p) && tag.steps.isNotEmpty() && com.brahmadeo.supertonic.tts.spatial.HeadphoneScene.background(ctx)) {
            val per = owner?.let { msPerWord(it) } ?: 330f
            val level = kotlin.math.sqrt(S.eventsVolume(p) / 100f) * SOFT_EVENT
            val mix = S.mix(p)
            val appCtx = ctx.applicationContext
            val steps = tag.steps
            stepExecutor.execute {
                for (step in steps) {
                    val file = runCatching { com.brahmadeo.supertonic.tts.ambience.SoundBank.clip(appCtx, step.kind) }.getOrNull() ?: continue
                    handler.post {
                        com.brahmadeo.supertonic.tts.ambience.AmbienceScenes.trace(appCtx, "steps ${step.kind} ${step.from * 180}° → ${step.to * 180}° at word ${step.word}")
                        player.oneShot(appCtx, file, (step.word * per).toLong(), level, mix = mix, pan = step.from, toPan = step.to,
                            fromNear = step.fromNear, toNear = step.toNear, event = true)
                    }
                }
            }
        }
    }

    /** How long one word lasts in the reader's voice (ms): learnt from the utterances that have just sounded, because
     * a reader sets its own rate (Moon+ and KOReader keep it fast here) and a fixed 330 ms — 180 words a minute —
     * would place an event seconds after its words. The app's own speed is the first guess. */
    private fun msPerWord(owner: Any): Float =
        rates[owner] ?: (330f / ((prefs?.getFloat("speed", 1f) ?: 1f).coerceIn(0.5f, 2.5f)))

    /** The pace of the utterance that just ended: its words against the time it sounded (0.6 old, 0.4 new). */
    private fun pace(owner: Any, id: String?) {
        val note = startedNotes.remove(owner to id) ?: return
        val ms = android.os.SystemClock.uptimeMillis() - note.first
        if (note.second < 8 || ms < 800) return
        val per = ms.toFloat() / note.second
        if (per !in 60f..900f) return
        rates[owner] = rates[owner]?.let { it * 0.6f + per * 0.4f } ?: per
    }

    /** «Дыхание звука» for the music too (−3 dB under speech, 0.3 s), and the section dip; ticks only while they move. */
    @Volatile private var speaking = false
    private var duck = 1f
    private val shape: Runnable = object : Runnable { override fun run() {
        val target = if (speaking) 0.7f else 1f
        duck = if (duck < target) minOf(target, duck + 0.05f) else maxOf(target, duck - 0.05f)
        updateVolume()
        if (duck != target || com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.chapterGain() < 1f ||
            com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.beatGain(music = true) != 1f) { handler.removeCallbacks(this); handler.postDelayed(this, 50) }
    } }

    /** The music fades instead of cutting: out under a scene's sound and back after it (as long as the scene
     * crossfade), quickly on pause or resume; equal-power gain (sqrt), so a crossfade keeps the loudness. */
    private var level = 0f
    private var target = 0f
    private var fadeMs = QUICK_FADE_MS
    private const val SCENE_FADE_MS = 2500L
    private const val QUICK_FADE_MS = 400L
    private const val FADE_TICK_MS = 50L
    private val fade: Runnable = object : Runnable { override fun run() {
        val step = FADE_TICK_MS.toFloat() / fadeMs
        level = if (level < target) minOf(target, level + step) else maxOf(target, level - step)
        updateVolume()
        if (level == 0f && target == 0f) { if (prepared) runCatching { if (player?.isPlaying == true) player?.pause() }; return }
        if (level != target) handler.postDelayed(this, FADE_TICK_MS)
    } }
    private fun fadeTo(value: Float, ms: Long) {
        target = value; fadeMs = ms
        handler.removeCallbacks(fade)
        if (level != target) handler.post(fade) else if (target == 0f) fade.run()
    }
    private var underScene = false
    private var lastDecision = ""

    private fun update() {
        val ctx = context ?: return
        // A scene with location sounds: they play, the music waits (keeps its place in the track).
        val now = android.os.SystemClock.uptimeMillis()
        com.brahmadeo.supertonic.tts.service.SleepTimer.noteSounding(ctx, reading.playing() || now < holdUntil || now < gapUntil)
        val cocoon = cocoonActive()
        val active = reading.playing() || now < holdUntil || cocoon
        val placed = scene?.takeIf { prefs?.let { com.brahmadeo.supertonic.tts.ambience.AmbienceSettings.enabled(it) } == true }
        val P = com.brahmadeo.supertonic.tts.ambience.ScenePacing
        // «Живой фон места»: при нагнетании (уровень ≥ 2) место звучит своей «тревожной» записью — гроза разрастается,
        // толпа волнуется; в режиме «Домашний уют» / «Умный сон» оставляем спокойную запись.
        val cozy = com.brahmadeo.supertonic.tts.service.SleepTimer.isCozyActive()
        val located = placed?.let { p0 -> p0.tense?.takeIf { !cozy && (tension ?: 0) >= 2 && prefs?.let { P.tenseClips(it) } == true } ?: p0 }
        // Outside scenes, with the music on: the book's music of this mood instead of the track. Its clips are at
        // −14 LUFS with the +10 dB headroom of the player, so it plays 10 dB under the music slider to match the tracks.
        val moodOn = enabled() && prefs?.let { com.brahmadeo.supertonic.tts.ambience.AmbienceSettings.moodMusic(it) } == true
        val tensionLevel = tension?.coerceIn(0, 3)
        val moody = if (located == null && moodOn) mood?.let { m -> if (tensionLevel != null) intense(m, tensionLevel) else m } else null
        val current = located ?: moody
        // What sounds now and why (verbose trace only; logged when it changes): finds a music that stops mid-reading.
        val decision = "decide ${current?.key ?: "track"} tension=${tension ?: "-"} reading=${reading.playing()} hold=${now < holdUntil} gap=${now < gapUntil} enabled=${enabled()}"
        if (decision != lastDecision) { lastDecision = decision; com.brahmadeo.supertonic.tts.ambience.AmbienceScenes.trace(ctx, decision) }
        if (current != null) {
            if (prepared && player?.isPlaying == true) fadeTo(0f, SCENE_FADE_MS)
            underScene = true
            if (active || now < gapUntil) {
                handler.removeCallbacks(idleRelease)
                prefs?.let {
                    com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.tame = com.brahmadeo.supertonic.tts.ambience.AmbienceSettings.tame(it)
                    com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.breathe = com.brahmadeo.supertonic.tts.ambience.AmbienceSettings.breathe(it)
                }
                val musicVolume = volume() / 3.16f
                com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.play(ctx, current,
                    if (current === moody) musicVolume * (tensionLevel?.let { MUSIC_GAIN[it] } ?: 1f)
                    else ambienceVolume() * (tensionLevel?.let { P.bedGain(it, current.active && prefs?.let { pr -> P.liveActive(pr) } == true) } ?: 1f) *
                        (if (placed?.tense != null && current === placed.tense) P.TENSE_GAIN else 1f))
                com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.intensity =
                    if (prefs?.let { P.liveVariants(it) } == true) (tensionLevel ?: 0) else 0
                // «Нагнетание и темперамент сцены»: в сцене с локацией под её фон плавно входит музыка настроения —
                // при tension >= 1 с усилением интенсивности, а при tension == 0 — тихим слоем для яркого темперамента
                // (комедия, романтика, драма, тайна и т.д.).
                val m = mood
                if (located != null && moodOn && m != null) {
                    if (tensionLevel != null && tensionLevel >= 1) {
                        com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.layer(intense(m, tensionLevel), musicVolume * LAYER_GAIN[tensionLevel])
                    } else if (com.brahmadeo.supertonic.tts.ambience.MusicMatch.isExpressiveMood(m.prompt)) {
                        com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.layer(m, musicVolume * LAYER_GAIN[1])
                    } else {
                        com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.layer(null, 0f)
                    }
                } else com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.layer(null, 0f)
            } else {
                com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.pause()
                handler.removeCallbacks(idleRelease); handler.postDelayed(idleRelease, 120_000)
            }
            return
        }
        com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.fadeOut()
        val track = prefs?.getString("background_music_track", "").orEmpty().ifEmpty { MusicCatalog.ensureDefault(ctx) }
        val source = if(track=="custom") "custom:${prefs?.getString("background_music_file","")}" else track
        if (source != loadedSource && loadedSource.isNotEmpty()) {
            release(false)
            savedPosition = 0
            loadedSource = ""
        }
        val held = android.os.SystemClock.uptimeMillis() < holdUntil
        if (!enabled() || !(reading.playing() || held || cocoon) || track.isEmpty()) {
            // Between two utterances of the same reading: keep playing until the gap ends.
            if (enabled() && track.isNotEmpty() && android.os.SystemClock.uptimeMillis() < gapUntil) return
            if (prepared && player?.isPlaying == true) fadeTo(0f, QUICK_FADE_MS)
            handler.removeCallbacks(idleRelease)
            handler.postDelayed(idleRelease,120_000)
            return
        }
        handler.removeCallbacks(idleRelease)
        if (failedTrack == track) return
        if (player != null) {
            // Every utterance refreshes the state (KOReader: several times a sentence); a playing track is left alone.
            if (prepared && !seeking) runCatching {
                if (player?.isPlaying != true) { level = 0f; updateVolume(); player?.start() }
                if (target != 1f || level < 1f) fadeTo(1f, if (underScene) SCENE_FADE_MS else QUICK_FADE_MS)
                underScene = false
            }.onFailure { fail(track) }
            return
        }
        loadedSource = source
        try {
            val current = SoundPlayer(ctx, music = true)
            player = current
            current.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            current.setWakeMode(ctx,PowerManager.PARTIAL_WAKE_LOCK)
            current.isLooping = true
            current.setOnErrorListener { _, _, _ -> if (player === current) fail(track); true }
            current.setOnSeekCompleteListener { if(player===current) { seeking=false;update() } }
            current.setOnPreparedListener {
                if (player === current) {
                    runCatching {
                        prepared = true
                        if (savedPosition > 0 && current.duration > 0) {
                            seeking=true
                            current.seekTo(savedPosition % current.duration)
                        }
                        message.value = ""
                        update()
                        Log.i("BackgroundMusic","Prepared looping track; volume=${(volume()*100).toInt()}%")
                    }.onFailure { fail(track) }
                }
            }
            val file = if(track.startsWith("ready:")) MusicCatalog.selected(ctx,track.removePrefix("ready:"))
                else if(track=="custom") MusicFiles.custom(ctx)
                else if(track.startsWith("gen:")) GeneratedMusic.file(ctx,track.removePrefix("gen:")) else null
            current.setDataSource(requireNotNull(file).absolutePath)
            current.prepareAsync()
        } catch (_: Exception) { fail(track) }
    }
    private fun fail(track: String) {
        failedTrack = track
        release(false)
        message.value = "Не удалось воспроизвести музыку. Выберите другой MP3. Чтение продолжается."
        Log.w("BackgroundMusic","Music unavailable; speech is unaffected")
    }
    private fun release(rememberPosition: Boolean) {
        if (rememberPosition && prepared) savedPosition = runCatching { player?.currentPosition ?: 0 }.getOrDefault(0)
        handler.removeCallbacks(fade); level = 0f; target = 0f
        player?.let { runCatching { it.release() } }
        player = null
        prepared = false
        seeking = false
    }
}

/** Level of the dissolving background [leftMs] before its end: from [from] smoothly to nothing. */
internal fun cocoonLevel(leftMs: Long, totalMs: Long, from: Float): Float {
    val frac = if (totalMs <= 0L) 0f else (leftMs.toFloat() / totalMs).coerceIn(0f, 1f)
    return from * frac * frac
}
