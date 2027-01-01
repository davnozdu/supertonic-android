package com.brahmadeo.supertonic.tts.ambience

import android.content.Context
import android.media.AudioAttributes
import com.brahmadeo.supertonic.tts.spatial.SoundPlayer
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import java.io.File

/** The location sound of the current scene: its clips (2–3 variants of 30 s, equally loud) one after another with
 * [CROSSFADE_MS] crossfades, so the loop never restarts the same way; a new location (or the music) takes over with
 * a [SCENE_FADE_MS] crossfade. Main thread only (driven by BackgroundMusic, which keeps it in step with reading). */
internal object AmbiencePlayer {
    data class Scene(val key: String, val name: String, val files: List<File>, val prompt: String = name,
                     /** «Тревожные» записи этого места (при нагнетании фон переходит на них), null — нет. */
                     val tense: Scene? = null,
                     /** Активное место (гроза, толпа, бой…): при напряжении его фон громче ([ScenePacing.bedGain]). */
                     val active: Boolean = false) {
        /** Mood music («Музыка по настроению»): never compressed — only the scene sounds' sudden events are tamed. */
        val music get() = key.startsWith("music/")
    }

    // Organic, not abrupt: a place comes in and leaves over 4 s, its variants blend over 5 s.
    private const val CROSSFADE_MS = 5000L
    private const val SCENE_FADE_MS = 4000L
    private const val TICK_MS = 50L
    private val handler = Handler(Looper.getMainLooper())

    /** Headroom above the music-level clips (+10 dB) and «Сглаживать резкие звуки»: on Android 9+ one
     * DynamicsProcessing per player — a compressor that keeps the events (a whistle, a burst of laughter) near the
     * steady background, its make-up gain, then a limiter; older systems get the platform LoudnessEnhancer (+10 dB). */
    private const val BOOST_DB = 10f
    private const val BOOST_MB = 1000
    @Volatile var tame = true
        set(value) { if (field != value) { field = value; handler.post { voices.forEach { it.applyTame() } } } }

    private class Voice(val player: SoundPlayer, val scene: Scene, val clip: Int,
                        /** One-shots keep their impact: the compressor is for the accents inside the steady bed. */
                        private val tameable: Boolean = !scene.music,
                        /** «Нагнетание»: музыка, тихо подложенная под звук сцены (второй слой). */
                        val layer: Boolean = false,
                        val humanReaction: Boolean = false,
                        val muffle: android.media.audiofx.Equalizer? = null) {
        private val dynamics: Any? = if (android.os.Build.VERSION.SDK_INT >= 28) Dynamics.create(player.audioSessionId, tameable) else null
        private val boost: android.media.audiofx.LoudnessEnhancer? = if (dynamics != null) null else runCatching {
            android.media.audiofx.LoudnessEnhancer(player.audioSessionId).apply { setTargetGain(BOOST_MB); enabled = true }
        }.getOrNull()
        private val released = java.util.concurrent.atomic.AtomicBoolean(false)
        fun applyTame() { if (!released.get() && android.os.Build.VERSION.SDK_INT >= 28) Dynamics.configure(dynamics, tameable) }
        fun release() {
            if (!released.compareAndSet(false, true)) return
            runCatching { player.stop() }
            runCatching { muffle?.enabled = false; muffle?.release() }
            runCatching {
                (dynamics as? android.media.audiofx.AudioEffect)?.let { it.enabled = false; it.release() }
            }
            runCatching { boost?.enabled = false; boost?.release() }
            runCatching { player.release() }
        }
        var level = 0f            // 0..1 of the scene volume
        var target = 1f
        var fadeMs = CROSSFADE_MS
        var next = false          // the following clip was already started
    }

    @androidx.annotation.RequiresApi(28)
    private object Dynamics {
        /** The player's DynamicsProcessing, or null when the system has none for it (then: LoudnessEnhancer). */
        fun create(session: Int, tameable: Boolean): Any? = runCatching {
            val config = android.media.audiofx.DynamicsProcessing.Config.Builder(
                android.media.audiofx.DynamicsProcessing.VARIANT_FAVOR_TIME_RESOLUTION, 2, false, 0, true, 1, false, 0, true).build()
            android.media.audiofx.DynamicsProcessing(0, session, config).also { configure(it, tameable); it.enabled = true }
        }.getOrNull()

        /** Clips are at −14 LUFS (steady background ≈ −17 dBFS RMS). Taming: above −14 dBFS 4:1 (attack 5 ms, release
         * 400 ms), so an event 12 dB over the background comes out ~3 dB over it; off: no compression. Then +10 dB
         * and a −1 dBFS limiter (no clipping, no clicks). */
        fun configure(effect: Any?, tameable: Boolean) {
            val d = effect as? android.media.audiofx.DynamicsProcessing ?: return
            runCatching {
                val band = android.media.audiofx.DynamicsProcessing.MbcBand(true, 20000f, 5f, 400f, if (tame && tameable) 4f else 1f, -14f, 6f, -90f, 1f, 0f, BOOST_DB)
                val limiter = android.media.audiofx.DynamicsProcessing.Limiter(true, true, 0, 1f, 60f, 10f, -1f, 0f)
                for (ch in 0..1) { d.setMbcBandByChannelIndex(ch, 0, band); d.setLimiterByChannelIndex(ch, limiter) }
            }
        }
    }

    private val voices = ArrayList<Voice>()
    private var scene: Scene? = null
    /** Громкость сцены: [volumeTarget] задаёт вызов, [volume] идёт к ней плавно ([VOLUME_MS]) — нагнетание и
     * спад звучат как нарастание, а не скачок. Первая сцена начинается сразу с нужной громкости. */
    private var volume = 0.3f
    private var volumeTarget = 0.3f
    private const val VOLUME_MS = 5000L
    /** «Нагнетание»: второй слой — музыка настроения под звуком сцены; своя громкость, тоже плавно. */
    private var layerScene: Scene? = null
    private var layerVolume = 0f
    private var layerVolumeTarget = 0f
    private const val LAYER_FADE_MS = 5000L
    private var playing = false
    private var context: Context? = null
    /** «Дыхание звука»: [duck] lowers the scene under speech (−3 dB) and lifts it in the pauses; [establish] makes a new
     * scene ~4 dB louder for its first seconds. [chapter] is the dip of a new section (also without breathing). */
    @Volatile var breathe = false
    private var duck = 1f
    private var duckTarget = 1f
    private var establishUntil = 0L
    private var chapterAt = 0L
    private const val DUCK = 0.7f            // −3 dB under speech
    private const val DUCK_MS = 300L
    private const val ESTABLISH = 1.6f       // +4 dB
    private const val ESTABLISH_HOLD_MS = 3000L
    private const val ESTABLISH_FADE_MS = 3000L

    fun speaking(on: Boolean) {
        speechNow = on
        handler.post {
            duckTarget = if (on && breathe) DUCK else 1f
            // Речь снова идёт, а фон остался приглушённым (пауза, звонок, потеря аудиофокуса): поднимаем его сразу,
            // не дожидаясь следующей смены сцены. Иначе слушатель слышит голос без атмосферы до конца главы.
            if (on && scene != null && masterTarget == 0f) masterTarget = 1f
            if (playing) schedule()
        }
    }

    /** Идёт ли речь прямо сейчас: звук события живёт сам по себе и не требует фоновой подложки. */
    @Volatile var speechNow = false; private set

    /** A new section: everything dips out (1.2 s), holds (0.8 s) and comes back (2.5 s). */
    fun chapter() { handler.post { chapterAt = android.os.SystemClock.uptimeMillis(); if (playing) schedule() } }

    /** The section dip, shared with the music (BackgroundMusic multiplies its gain by it). */
    fun chapterGain(now: Long = android.os.SystemClock.uptimeMillis()): Float {
        val t = now - chapterAt
        return when {
            chapterAt == 0L || t >= 4500 -> 1f
            t < 1200 -> 1f - t / 1200f
            t < 2000 -> 0f
            else -> (t - 2000) / 2500f
        }
    }

    /** «Удар» абзаца (ScenePacing). [hush]: перед кульминацией всё стихает до −9 дБ на время тишины и быстро
     * возвращается к первому слову. [swell]: музыкальная перебивка — музыка встаёт на +6 дБ, фон на +3 дБ, держится и
     * к концу тишины уходит обратно под голос. */
    @Volatile private var beatKind = 0
    @Volatile private var beatAt = 0L
    @Volatile private var beatMs = 0L
    fun hush(ms: Long) { handler.post { beatKind = 1; beatAt = android.os.SystemClock.uptimeMillis(); beatMs = ms; if (playing) schedule() } }
    fun swell(ms: Long) { handler.post { beatKind = 2; beatAt = android.os.SystemClock.uptimeMillis(); beatMs = ms; if (playing) schedule() } }

    /** Множитель «удара» сейчас; [music] — для музыки (у перебивки она поднимается сильнее фона). */
    fun beatGain(music: Boolean, now: Long = android.os.SystemClock.uptimeMillis()): Float =
        ScenePacing.envelope(beatKind, now - beatAt, beatMs, music)

    private fun establishGain(now: Long): Float {
        if (!breathe || now >= establishUntil + ESTABLISH_FADE_MS) return 1f
        if (now < establishUntil) return ESTABLISH
        return ESTABLISH - (ESTABLISH - 1f) * (now - establishUntil) / ESTABLISH_FADE_MS.toFloat()
    }

    /** Pause and resume fade every voice together over [PAUSE_FADE_MS] (no click either way). */
    private var master = 0f
    private var masterTarget = 0f
    private const val PAUSE_FADE_MS = 400L

    val active get() = scene != null
    /** Звук места или музыка настроения сейчас действительно звучит. Главный поток. */
    val sounding get() = playing && masterTarget > 0f && voices.isNotEmpty()

    fun play(ctx: Context, target: Scene, volume: Float) {
        context = ctx.applicationContext
        if (scene == null && voices.none { !it.layer }) this.volume = volume
        volumeTarget = volume
        if (scene?.key != target.key) {
            Log.i("Ambience", "Scene ${target.key} «${target.name}» (${target.files.size} clips)")
            AmbienceScenes.trace(ctx, "play ${target.key} clips=${target.files.size} volume=${"%.2f".format(volume)}")
            for (v in voices) if (!v.layer) { v.target = 0f; v.fadeMs = SCENE_FADE_MS }
            scene = target
            establishUntil = android.os.SystemClock.uptimeMillis() + SCENE_FADE_MS + ESTABLISH_HOLD_MS
            start(target, initialClip(target), SCENE_FADE_MS)
        }
        masterTarget = 1f
        if (!playing) { playing = true; voices.forEach { runCatching { applyGain(it); it.player.start() } } }
        schedule()
    }

    /** Reading paused or stopped: a quick fade, then everything holds where it is. */
    fun pause() {
        cancelShots()
        if (!playing) return
        masterTarget = 0f
        schedule()
    }

    /** Back to the music (no scene here): fade out, then release. */
    fun fadeOut() {
        if (scene == null && voices.isEmpty()) return
        scene = null; layerScene = null
        for (v in voices) { v.target = 0f; v.fadeMs = SCENE_FADE_MS }
        if (playing) schedule() else release()
    }

    /** «Нагнетание»: музыка [target] вторым слоем под звуком сцены с громкостью [volume] (входит и уходит за
     * [LAYER_FADE_MS]); null — слой плавно уходит. Новая сила музыки (другой ключ) — перекрёстно за то же время. */
    fun layer(target: Scene?, volume: Float) {
        layerVolumeTarget = if (target == null) 0f else volume
        if (target?.key != layerScene?.key) {
            for (v in voices) if (v.layer) { v.target = 0f; v.fadeMs = LAYER_FADE_MS }
            layerScene = target
            if (target != null) {
                if (voices.none { it.layer }) layerVolume = volume
                start(target, initialClip(target), LAYER_FADE_MS, layer = true)
            }
        }
        if (playing) schedule()
    }

    fun release() {
        handler.removeCallbacks(tick)
        cancelShots()
        voices.forEach { it.release() }
        voices.clear(); scene = null; layerScene = null; playing = false; master = 0f; masterTarget = 0f
    }

    /** A one-shot sound (an event, the chapter transition) over the background after [delayMs], with the headroom and
     * the limiter of the scene sounds but without their compressor: an event is what the listener should notice, not an
     * accent to be levelled into the bed. Its loudness is the events' own slider. Released when it ends. */
    /** Разнообразие: у вида несколько вариантов клипа (k_door_slam.m4a, _2, _3) — каждый раз берём следующий по кругу,
     * чтобы один и тот же скрип не звучал одинаково. */
    private val turns = HashMap<String, Int>()

    private fun variant(file: java.io.File, vary: Boolean = false): java.io.File {
        val name = file.name
        if (!name.startsWith("k_") || !name.endsWith(".m4a")) return file
        val base = name.removeSuffix(".m4a")
        val all = EventVariants.files(file)
        if (all.size < 2) return file
        if (vary) {
            // «Живые повторы»: случайный вариант, но не тот, что звучал последним.
            val last = turns[base] ?: -1
            val pick = if (last < 0) kotlin.random.Random.nextInt(all.size)
                else (last + 1 + kotlin.random.Random.nextInt(all.size - 1)) % all.size
            turns[base] = pick
            return all[pick]
        }
        val n = turns[base] ?: 0
        turns[base] = (n + 1) % all.size
        return all[n % all.size]
    }

    /** [mix]: «Накладывать звуки» — не ждать конца предыдущего: до [EventMix.MAX_SHOTS] звуков одновременно. */
    fun oneShot(ctx: Context, file: java.io.File, delayMs: Long, volume: Float, mix: Boolean = false, humanReaction: Boolean = false,
                /** «Расстояние до звука»: за стеной или дверью — без высоких частот (глухо). */
                muffled: Boolean = false,
                /** «Стереосцена»: −1 слева … 1 справа. */
                pan: Float = 0f,
                /** A moving sound (footsteps): from [pan] to this place (headphone scene; ×180 = degrees, may pass behind). */
                toPan: Float? = null, fromNear: Float = 1f, toNear: Float = fromNear, event: Boolean = false) {
        val left = 1f - pan.coerceIn(0f, 1f); val right = 1f + pan.coerceIn(-1f, 0f)
        lateinit var run: Runnable
        run = Runnable {
            pending.remove(run)
            if (event && !AmbienceSettings.events(ctx.getSharedPreferences("SupertonicPrefs", 0))) return@Runnable
            if (event && com.brahmadeo.supertonic.tts.service.SleepTimer.isCozyActive()) {
                AmbienceScenes.trace(ctx, "one-shot muted by cozy/smart-sleep: ${file.name}")
                return@Runnable
            }
            if (humanReaction && !AmbienceSettings.humanReactions(ctx.getSharedPreferences("SupertonicPrefs", 0))) return@Runnable
            // Reading paused or stopped in between: the moment is gone. Причина видна в журнале: без неё «звука не было»
            // невозможно отличить от «не размечено».
            if (!EventShot.allowed(speechNow, playing, masterTarget)) {
                AmbienceScenes.trace(ctx, "one-shot dropped: playing=$playing master=$masterTarget ${file.name}")
                return@Runnable
            }
            // An event is still sounding: the next one is skipped, two sounds never overlap (the voice is what matters).
            // «Накладывать звуки» разрешает наложение — но не больше [EventMix.MAX_SHOTS] сразу: дальше уже каша.
            val busy = shots.isNotEmpty() || android.os.SystemClock.elapsedRealtime() < shotUntil
            if (EventMix.blocked(mix, busy, shots.size)) {
                if (mix) {
                    // Resource ceiling only: preserve the event until a player slot becomes available.
                    pending += run
                    handler.postDelayed(run, 80L)
                } else AmbienceScenes.trace(ctx, "one-shot skipped: ${file.name} previous sound active")
                return@Runnable
            }
            // Наложение: каждый следующий звук тише на −1,4 дБ за каждый уже звучащий, иначе сумма даёт перегруз.
            val vary = event && AmbienceSettings.variation(ctx.getSharedPreferences("SupertonicPrefs", 0))
            // «Живые повторы»: ±2 дБ и ±5 % темпа/высоты (голосовые реакции ±2 %: иначе меняется возраст голоса).
            val level = volume * EventMix.overlapGain(if (mix) shots.size else 0) *
                (if (vary) Math.pow(10.0, kotlin.random.Random.nextDouble(-2.0, 2.0) / 20.0).toFloat() else 1f)
            val clip = variant(file, vary)
            var pendingPlayer: SoundPlayer? = null
            var pendingMuffle: android.media.audiofx.Equalizer? = null
            var pendingVoice: Voice? = null
            try {
                val p = SoundPlayer(ctx, angle = pan * 180f, toAngle = toPan?.let { it * 180f }, fromNear = fromNear, toNear = toNear).also { pendingPlayer = it }
                p.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                p.setDataSource(clip.path); p.prepare()
                if (vary) p.rate = 1f + kotlin.random.Random.nextDouble(-1.0, 1.0).toFloat() * (if (humanReaction) 0.02f else 0.05f)
                val eq = if (muffled) runCatching {
                    // Глухо, как из-за стены: всё выше ~1 кГц сильно ниже, низ остаётся.
                    val e = android.media.audiofx.Equalizer(0, p.audioSessionId)
                    val lowest = e.bandLevelRange[0]
                    for (b in 0 until e.numberOfBands) if (e.getCenterFreq(b.toShort()) > 1_000_000) e.setBandLevel(b.toShort(), lowest)
                    e.enabled = true
                    e
                }.getOrNull() else null
                pendingMuffle = eq
                val v = Voice(p, Scene(clip.name, clip.name, listOf(clip)), 0, tameable = false, humanReaction = humanReaction, muffle = eq)
                pendingVoice = v; pendingPlayer = null; pendingMuffle = null
                // Плавное появление: 4 шага по 20 мс от нуля — нет щелчка в начале клипа.
                p.setVolume(0f, 0f)
                shots += v
                // Сколько звучит клип — столько следующий и ждёт (длительность иногда 0 сразу после prepare).
                // В базе клип 8 с — это запас на затухание; звучит столько, сколько выбрано в настройках.
                val length = if (p.duration > 0) p.duration.toLong() else 8_000L
                val want = (AmbienceSettings.eventSeconds(ctx.getSharedPreferences("SupertonicPrefs", 0)) * 1000).toLong()
                val limit = minOf(length, want.coerceAtLeast(600L))
                shotUntil = android.os.SystemClock.elapsedRealtime() + limit
                p.setOnCompletionListener { handler.post {
                    shots.remove(v); v.release()
                    // Клип кончился раньше срока — снимаем запрет, следующий звук уже может играть.
                    if (shots.isEmpty()) shotUntil = 0L
                } }
                p.setOnErrorListener { _, _, _ ->
                    handler.post {
                        shots.remove(v); v.release()
                        if (shots.isEmpty()) shotUntil = 0L
                    }
                    true
                }
                // The spatial decoder prepares asynchronously. Start fades and cutoff from READY, so decoder
                // startup cannot eat the attack or shorten the sound; pause/stop before READY releases this voice.
                p.setOnPreparedListener {
                    if (v !in shots) return@setOnPreparedListener
                    shotUntil = android.os.SystemClock.elapsedRealtime() + limit
                    p.start()
                    // Organic: a soft rise (≈250 ms) and a long equal-power fade (up to 1.5 s, at most the latter half of
                    // the sound), also at the natural end of the clip — the sound melts into the scene, never cuts.
                    val inSteps = 10
                    val inStep = 25L
                    for (i in 1..inSteps) {
                        val r = Runnable {
                            if (v !in shots) return@Runnable
                            val k = level * kotlin.math.sin(Math.PI / 2 * i / inSteps).toFloat()
                            runCatching { p.setVolume(k * left, k * right) }
                        }
                        pending += r; handler.postDelayed(r, inStep * i)
                    }
                    val fadeMs = minOf(1500L, limit / 2).coerceAtLeast(300L)
                    val steps = (fadeMs / 50L).toInt().coerceAtLeast(6)
                    val step = fadeMs / steps
                    for (i in 1..steps) {
                        val r = Runnable {
                            if (v !in shots) return@Runnable
                            val k = level * kotlin.math.cos(Math.PI / 2 * i / steps).toFloat()
                            runCatching { p.setVolume(k * left, k * right) }
                        }
                        pending += r; handler.postDelayed(r, (limit - fadeMs).coerceAtLeast(inStep * inSteps) + step * i)
                    }
                    if (limit < length) {
                        val cut = Runnable {
                            if (v !in shots) return@Runnable
                            runCatching { p.setOnCompletionListener(null) }   // отписка: ниже освобождаем сами
                            runCatching { if (p.isPlaying) p.stop() }
                            runCatching { v.release() }
                            shots.remove(v)
                            if (shots.isEmpty()) shotUntil = 0L
                        }
                        pending += cut; handler.postDelayed(cut, limit + step)
                    }
                }
                pendingVoice = null // Ownership now belongs to shots/completion handlers.
            } catch (e: Exception) {
                pendingVoice?.let { shots.remove(it); runCatching { it.release() } }
                runCatching { pendingMuffle?.release() }
                runCatching { pendingPlayer?.release() }
                if (shots.isEmpty()) shotUntil = 0L
                AmbienceScenes.trace(ctx, "one-shot failed ${e.javaClass.simpleName}")
            }
        }
        pending += run
        // Абзац у читалки бывает и на минуту: событие в его конце должно ждать свои секунды, а не сваливаться
        // в общую кучу на 20-й секунде (тогда играет одно, остальные отбрасываются как наложение).
        handler.postDelayed(run, delayMs.coerceIn(0, 180_000))
    }
    private val shots = ArrayList<Voice>()
    /** Когда закончится звучащий сейчас звук события: следующий ранее этого не начинается. */
    private var shotUntil = 0L
    private val pending = ArrayList<Runnable>()

    /** A live settings change stops only vocal event clips; pending ones recheck the preference in their callback. */
    fun stopHumanReactions() {
        val vocal = shots.filter { it.humanReaction }
        vocal.forEach { runCatching { it.player.setVolume(0f, 0f) }; it.release() }
        shots.removeAll(vocal.toSet())
        if (shots.isEmpty()) shotUntil = 0L
    }


    /** Pause, stop: the events and chapter sounds still waiting are dropped and the sounding ones stop. Main thread. */
    private fun cancelShots() {
        turns.clear()
        pending.forEach { handler.removeCallbacks(it) }; pending.clear()
        shots.forEach { runCatching { it.player.setVolume(0f, 0f) }; it.release() }; shots.clear()
        shotUntil = 0L
    }

    /** Стартовый клип при входе в сцену/темперамент: случайный, но не тот, что звучал последним для этого ключа. */
    private val lastClip = HashMap<String, Int>()

    private fun initialClip(scene: Scene): Int {
        val n = scene.files.size
        if (n <= 1) return 0
        val prev = lastClip[scene.key]
        val pick = if (prev == null || prev !in 0 until n) kotlin.random.Random.nextInt(n)
            else (prev + 1 + kotlin.random.Random.nextInt(n - 1)) % n
        lastClip[scene.key] = pick
        return pick
    }

    /** «Живой фон места»: уровень напряжения сейчас (0 — выключено/спокойно). В покое чаще ровный фон (вариант 0),
     * при напряжении — записи с характерными звуками места, и они сменяются быстрее ([TENSE_HOLD_MS]). */
    @Volatile var intensity = 0
    private const val TENSE_HOLD_MS = 12_000L
    private fun accentOf(f: File) = (f.nameWithoutExtension.substringAfterLast('_').toIntOrNull() ?: 0) > 0

    /** Any other variant at random: the events come at no fixed interval and the loop never repeats the same way. */
    private fun nextClip(scene: Scene, current: Int): Int {
        val n = scene.files.size
        val others = (0 until n).filter { it != current }
        val level = if (scene.music) 0 else intensity
        val preferred = when {
            level >= 2 -> others.filter { accentOf(scene.files[it]) }.takeIf { kotlin.random.Random.nextFloat() < 0.8f }
            level == 0 && n > 2 -> others.filter { !accentOf(scene.files[it]) }.takeIf { kotlin.random.Random.nextFloat() < 0.6f }
            else -> null
        }?.takeIf { it.isNotEmpty() }
        val pick = if (n <= 1) current else (preferred ?: others).random()
        lastClip[scene.key] = pick
        return pick
    }

    /** При напряжении запись места сменяется раньше конца: [TENSE_HOLD_MS] вместо всех 30 с. */
    private fun holdOver(v: Voice): Boolean = intensity >= 2 && !v.scene.music && v.scene.files.size > 1 &&
        runCatching { v.player.currentPosition >= TENSE_HOLD_MS }.getOrDefault(false)

    /** Equal power (sqrt): a crossfade of two sounds keeps the loudness. */
    private fun applyGain(v: Voice) {
        val now = android.os.SystemClock.uptimeMillis()
        val level = if (v.scene.music) MusicLevel.gain(v.scene.files.getOrNull(v.clip)) else 1f
        val g = (kotlin.math.sqrt(v.level) * master * (if (v.layer) layerVolume else volume * establishGain(now)) * duck * chapterGain(now) * level *
            beatGain(v.layer || v.scene.music, now) * com.brahmadeo.supertonic.tts.service.SleepTimer.backgroundGain() *
            com.brahmadeo.supertonic.tts.music.BackgroundMusic.cocoonGain()).coerceAtMost(1f)
        runCatching { v.player.setVolume(g, g) }
    }

    /** Re-applies current volume (e.g. during SleepTimer fade-out). */
    fun refreshVolumes() {
        handler.post { voices.forEach { applyGain(it) } }
    }

    private fun start(target: Scene, clip: Int, fadeMs: Long, layer: Boolean = false) {
        val ctx = context ?: return
        if (target.files.isEmpty()) return
        val file = target.files.getOrNull(clip % target.files.size) ?: return
        var pendingPlayer: SoundPlayer? = null
        var pendingVoice: Voice? = null
        try {
            val p = SoundPlayer(ctx, music = target.music).also { pendingPlayer = it }
            p.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            p.setWakeMode(ctx, PowerManager.PARTIAL_WAKE_LOCK)
            p.setDataSource(file.path)
            p.prepare()
            p.setVolume(0f, 0f) // fades in from silence: no click
            val v = Voice(p, target, clip % target.files.size, layer = layer).apply { this.fadeMs = fadeMs }
            pendingVoice = v; pendingPlayer = null
            p.setOnCompletionListener { handler.post { voices.remove(v); v.release() } }
            voices += v
            if (playing) p.start()
            pendingVoice = null
        } catch (e: Exception) {
            pendingVoice?.let { voices.remove(it); runCatching { it.release() } }
            runCatching { pendingPlayer?.release() }
            Log.w("Ambience", "Sound unavailable: ${e.javaClass.simpleName}")
            AmbienceScenes.trace(ctx, "player failed ${e.javaClass.simpleName} on ${file.name}")
        }
    }

    private fun schedule() { handler.removeCallbacks(tick); if (playing) handler.postDelayed(tick, TICK_MS) }

    private val tick: Runnable = Runnable {
        val mStep = TICK_MS.toFloat() / PAUSE_FADE_MS
        master = if (master < masterTarget) minOf(masterTarget, master + mStep) else maxOf(masterTarget, master - mStep)
        val dStep = TICK_MS.toFloat() / DUCK_MS * (1f - DUCK)
        duck = if (duck < duckTarget) minOf(duckTarget, duck + dStep) else maxOf(duckTarget, duck - dStep)
        // Нагнетание и спад — плавно: громкость сцены и слоя идёт к цели за VOLUME_MS / LAYER_FADE_MS.
        val vStep = TICK_MS.toFloat() / VOLUME_MS
        volume = if (volume < volumeTarget) minOf(volumeTarget, volume + vStep) else maxOf(volumeTarget, volume - vStep)
        val lStep = TICK_MS.toFloat() / LAYER_FADE_MS
        layerVolume = if (layerVolume < layerVolumeTarget) minOf(layerVolumeTarget, layerVolume + lStep) else maxOf(layerVolumeTarget, layerVolume - lStep)
        for (v in voices.toList()) {
            val step = TICK_MS.toFloat() / v.fadeMs
            // While pausing the crossfades hold: they continue after the resume.
            if (masterTarget > 0f) v.level = if (v.level < v.target) minOf(v.target, v.level + step) else maxOf(v.target, v.level - step)
            applyGain(v)
            if (v.target == 0f && v.level == 0f) { voices.remove(v); v.release(); continue }
            // Before the clip ends the next variant fades in over it.
            val current = if (v.layer) layerScene else scene
            if (masterTarget > 0f && !v.next && v.target > 0f && current != null && v.scene.key == current.key) {
                val left = runCatching { v.player.duration - v.player.currentPosition }.getOrDefault(Int.MAX_VALUE)
                if (left in 1..CROSSFADE_MS || holdOver(v)) { v.next = true; v.target = 0f; v.fadeMs = CROSSFADE_MS; start(current, nextClip(current, v.clip), CROSSFADE_MS, v.layer) }
            }
        }
        if (masterTarget == 0f && master == 0f) {
            // Faded out for a pause: hold the players where they are.
            playing = false
            voices.forEach { runCatching { if (it.player.isPlaying) it.player.pause() } }
        } else if (voices.isNotEmpty()) {
            // Battery: tick (20 times a second) only while some level is still moving; a steady scene sleeps until
            // its next crossfade is due, and every change of a target calls schedule() again.
            val now = android.os.SystemClock.uptimeMillis()
            val moving = master != masterTarget || duck != duckTarget || volume != volumeTarget ||
                layerVolume != layerVolumeTarget || voices.any { it.level != it.target } ||
                (breathe && now < establishUntil + ESTABLISH_FADE_MS) || (chapterAt != 0L && now - chapterAt < 4500) ||
                (beatKind != 0 && now - beatAt < beatMs + 100)
            if (moving) schedule() else scheduleCrossfade()
        }
    }

    /** Sleeps until the earliest clip of the current scenes must start crossfading into its next variant. */
    private fun scheduleCrossfade() {
        handler.removeCallbacks(tick)
        if (!playing) return
        var wait = Long.MAX_VALUE
        for (v in voices) {
            val current = if (v.layer) layerScene else scene
            if (v.next || v.target <= 0f || current == null || v.scene.key != current.key) continue
            val left = runCatching { (v.player.duration - v.player.currentPosition).toLong() }.getOrDefault(-1L)
            // Unknown length (still preparing): look again in a second.
            wait = minOf(wait, if (left <= 0L) 1000L else (left - CROSSFADE_MS).coerceAtLeast(TICK_MS))
            if (intensity >= 2 && !v.scene.music && v.scene.files.size > 1) {
                val at = runCatching { v.player.currentPosition.toLong() }.getOrDefault(0L)
                wait = minOf(wait, (TENSE_HOLD_MS - at).coerceAtLeast(TICK_MS))
            }
        }
        if (wait != Long.MAX_VALUE) handler.postDelayed(tick, wait)
    }
}

/** «Музыка по настроению» звучит так же громко, как трек фоновой музыки, при одном и том же ползунке. Клипы музыки
 * при создании не доходят до громкости треков ([Loudness.MUSIC_LUFS]): пик ограничен −1 дБ, и они выходят от −14 до
 * −26 LUFS. Здесь каждый клип один раз меряется (в фоне, результат в памяти) и поднимается до треков, не больше
 * [MAX_DB]. Пока замер не готов — средняя поправка [DEFAULT_DB]. */
internal object MusicLevel {
    private const val MAX_DB = 12.0
    private const val DEFAULT_DB = 6.5
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Float>()
    private val pending = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val worker by lazy { java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "music-level").apply { isDaemon = true } } }
    private fun gainOf(db: Double) = Math.pow(10.0, db.coerceIn(0.0, MAX_DB) / 20).toFloat()

    fun gain(file: File?): Float {
        file ?: return 1f
        val key = file.path + ":" + file.lastModified()
        cache[key]?.let { return it }
        if (pending.add(key)) worker.execute {
            val lufs = runCatching { ClipLevel.loudness(file) }.getOrNull()
            cache[key] = if (lufs == null) gainOf(DEFAULT_DB) else gainOf(Loudness.MUSIC_LUFS - lufs)
            Log.i("Ambience", "Music level ${file.name}: ${lufs?.let { "%.1f".format(it) } ?: "?"} LUFS")
        }
        return gainOf(DEFAULT_DB)
    }
}

