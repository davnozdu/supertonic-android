package com.brahmadeo.supertonic.tts

import android.content.Context
import android.util.Log
import com.brahmadeo.supertonic.tts.tflite.HybridEngine
import com.brahmadeo.supertonic.tts.tera.TeraEngine
import com.brahmadeo.supertonic.tts.utils.AssetManager
import java.io.File
import java.util.concurrent.atomic.AtomicReference

object SupertonicTTS {
    @Volatile
    private var nativePtr: Long = 0
    @Volatile
    private var currentModelPath: String? = null
    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var hybridEngine: HybridEngine? = null
    @Volatile private var teraEngine: TeraEngine? = null
    @Volatile private var lastAudioUse = 0L
    /** Last Tera synthesis: in a book with several models another engine may keep reading; Tera still unloads. */
    @Volatile private var lastTeraUse = 0L
    private val idleScheduler = java.util.concurrent.ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "TeraIdle").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private var teraIdleTask: java.util.concurrent.ScheduledFuture<*>? = null
    private const val TERA_IDLE_MS = 120_000L
    private fun touchAudio() { lastAudioUse = android.os.SystemClock.elapsedRealtime(); com.brahmadeo.supertonic.tts.utils.NpuJanitor.used() }
    /** How long ago the engine last made sound: the NPU cleaner waits for this before closing resident models. */
    fun idleMs(): Long = android.os.SystemClock.elapsedRealtime() - maxOf(lastAudioUse, lastTeraUse)
    @Synchronized private fun scheduleTeraIdle() {
        teraIdleTask?.cancel(false)
        teraIdleTask = if (teraEngine == null) null else idleScheduler.schedule({
            synchronized(this) {
                teraIdleTask = null
                if (teraEngine != null) {
                    val remaining = TERA_IDLE_MS - (android.os.SystemClock.elapsedRealtime() - maxOf(lastTeraUse, if (appContext?.let { AssetManager.isTera(it) } == true) lastAudioUse else 0L))
                    if (remaining > 0) scheduleTeraIdle()
                    else {
                        teraEngine?.close(); teraEngine = null; prewarmed = false
                        Log.i("SupertonicTTS", "Tera unloaded after idle; prepared PCM retained")
                    }
                }
            }
        }, TERA_IDLE_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
    }
    @Synchronized internal fun teraResident() = teraEngine != null
    /** A Tera sampler that failed to open in this process: the default one is used instead until restart. */
    @Volatile private var teraFailedSampler: String? = null
    private val sileroEngines = mutableMapOf<String, com.brahmadeo.supertonic.tts.silero.SileroEngine>()
    private var pocketEngine: com.brahmadeo.supertonic.tts.pocket.PocketEngine? = null
    private var kokoroEngine: com.brahmadeo.supertonic.tts.kokoro.KokoroEngine? = null
    private val audioCache = com.brahmadeo.supertonic.tts.utils.SpeechAudioCache()
    private fun audioKey(context: Context, text: String, lang: String, style: String, speed: Float, steps: Int, gain: Float, skipDictionary: Boolean): String {
        val prefs=context.getSharedPreferences("SupertonicPrefs",0)
        // prefs.all copies the whole map; take one snapshot per key, not one per setting.
        val all=prefs.all
        val settings=listOf("voice_loudness_normalization","tera_teacher","tera_int8","tera_steps","tera_noise_scale","tera_lower_names","tera_comma_quotes","shtorm_temperature","shtorm_brightness_db","shtorm_int8","shtorm_steps","clean_speed_max_"+AssetManager.getModelType(context),"tera_punctuation_pauses","tera_short_word_cap","npu_enabled","tera_npu_sampler_steps","tera_comma_pause_ms","tera_sentence_pause_ms","silero_intonation","silero_fixed_pauses","foreign_tts","foreign_engine","foreign_language").map { all[it] }
        val kokoroFull=AssetManager.isKokoro(context) && com.brahmadeo.supertonic.tts.kokoro.KokoroDownload.fullEnabled(context)
        val pocketSlow=AssetManager.isPocket(context) && com.brahmadeo.supertonic.tts.pocket.PocketDownload.slowEnabled(context)
        return listOf(com.brahmadeo.supertonic.tts.utils.EngineThreads.selected(context),com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache.generation,AssetManager.getModelType(context),kokoroFull,pocketSlow,text,lang,style,speed,steps,gain,skipDictionary,settings).joinToString("\u0000")
    }
    @Synchronized private fun maybeKokoroEngine(context: Context): com.brahmadeo.supertonic.tts.kokoro.KokoroEngine {
        val full=com.brahmadeo.supertonic.tts.kokoro.KokoroDownload.fullEnabled(context)
        val npu=com.brahmadeo.supertonic.tts.utils.Npu.enabled(context, com.brahmadeo.supertonic.tts.utils.Npu.KOKORO)
        kokoroEngine?.let { if(it.fullPrecision==full && it.threads==com.brahmadeo.supertonic.tts.utils.EngineThreads.selected(context) && it.npuRequested==npu) return it;it.close();kokoroEngine=null }
        return com.brahmadeo.supertonic.tts.kokoro.KokoroEngine(context,full).also { kokoroEngine=it }
    }
    @Synchronized private fun maybePocketEngine(context: Context): com.brahmadeo.supertonic.tts.pocket.PocketEngine {
        val threads = com.brahmadeo.supertonic.tts.utils.EngineThreads.selected(context)
        val slow = com.brahmadeo.supertonic.tts.pocket.PocketDownload.slowEnabled(context)
        val temperature = com.brahmadeo.supertonic.tts.pocket.PocketEngine.temperature(context)
        val int8 = com.brahmadeo.supertonic.tts.pocket.PocketDownload.int8Enabled(context, slow)
        val steps = com.brahmadeo.supertonic.tts.pocket.PocketEngine.steps(context)
        pocketEngine?.let { if (it.threads == threads && it.slow == slow && it.temperature == temperature && it.int8 == int8 && it.steps == steps) return it; it.close(); pocketEngine = null }
        return com.brahmadeo.supertonic.tts.pocket.PocketEngine(context, threads, slow, temperature, int8, steps).also { pocketEngine = it }
    }
    @Synchronized private fun maybeSileroEngine(context: Context): com.brahmadeo.supertonic.tts.silero.SileroEngine {
        val model = AssetManager.getModelType(context)
        val threads = com.brahmadeo.supertonic.tts.utils.EngineThreads.selected(context)
        sileroEngines[model]?.let { if (it.threads == threads) return it; it.close(); sileroEngines.remove(model) }
        return com.brahmadeo.supertonic.tts.silero.SileroEngine(context, threads).also { sileroEngines[model] = it }
    }
    private fun routeContext(stylePath: String): Context? {
        val ctx = appContext ?: return null
        val model = com.brahmadeo.supertonic.tts.books.BookVoiceCatalog.modelForFile(ctx, stylePath) ?: return ctx
        return if (model == AssetManager.getModelType(ctx)) ctx else com.brahmadeo.supertonic.tts.utils.ModelContext(ctx, model)
    }
    fun clearAudioCache() { audioCache.clear() }
    private fun cacheLimitBytes(): Long =
        com.brahmadeo.supertonic.tts.utils.SpeechCacheBudget.limit(
            appContext?.getSharedPreferences("SupertonicPrefs",0)?.getInt("reader_pcm_cache_mb",256) ?: 256, Runtime.getRuntime().maxMemory())
    private val aheadRoom = Object()
    fun releaseAheadCache(owner: String) { audioCache.releaseAhead(owner); synchronized(aheadRoom) { aheadRoom.notifyAll() } }
    /** Ahead synthesis keeps at most N minutes of unplayed audio (default 5) besides the RAM limit: work done
     * far ahead is lost when the listener stops or jumps, and long full-load bursts cost more energy per
     * minute of audio than short refills (measured: Kokoro made 15–18 min ahead within 5 min of starting). */
    fun aheadCacheHasRoom(): Boolean {
        val limit = cacheLimitBytes()
        val minutes = appContext?.getSharedPreferences("SupertonicPrefs",0)?.getInt(AHEAD_MINUTES_KEY, 5)?.coerceIn(1, 60) ?: 5
        val horizon = minutes * 60L * getAudioSampleRate() * 2
        val ahead = audioCache.status().aheadBytes
        return ahead < limit - minOf(16*1024L*1024L,limit/4) && ahead < horizon
    }
    /** Sleeps until played audio frees room (or a second passes, for cancellation checks): no 5 Hz polling. */
    fun awaitAheadRoom() { synchronized(aheadRoom) { if (!aheadCacheHasRoom()) aheadRoom.wait(1000) } }
    const val AHEAD_MINUTES_KEY = "reader_ahead_minutes"
    fun audioCacheStatus(): String {
        val status = audioCache.status()
        return "retainedBytes=${status.retainedBytes} aheadBytes=${status.aheadBytes} limitBytes=${cacheLimitBytes()} entries=${status.entries}"
    }
    private fun cacheAudio(key: String, bytes: ByteArray?, preparedAhead: Boolean = false, aheadOwner: String? = null) {
        if(bytes==null || isCancelled()) return
        audioCache.put(key,bytes,cacheLimitBytes(),preparedAhead,aheadOwner)
    }
    private val foreignFallbackNormalizer by lazy { com.brahmadeo.supertonic.tts.utils.TextNormalizer() }

    /**
     * Hand the app context to SupertonicTTS once at startup so generateAudio
     * can route to the hybrid Kotlin engine for INT4 presets without
     * threading a Context through every caller (SupertonicTextToSpeechService,
     * PlaybackService, etc.).
     */
    fun setApplicationContext(context: Context) {
        appContext = context.applicationContext
        com.brahmadeo.supertonic.tts.utils.DiagLog.init(context)
        com.brahmadeo.supertonic.tts.utils.StressOptions.migrate(context)
        com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache.initialize(context)
        com.brahmadeo.supertonic.tts.utils.TextNormalizer.context = context.applicationContext
        com.brahmadeo.supertonic.tts.utils.ReadingMemory.purgeLegacy(context.applicationContext)
    }

    @Synchronized
    private fun maybeHybridEngine(): HybridEngine? {
        val ctx = appContext ?: return null
        if (AssetManager.getModelType(ctx) != "android_optimized_int8") {
            // Other presets (Standard / FP32) run on the Rust path.
            hybridEngine?.let { it.close(); hybridEngine = null }
            return null
        }
        val threads = com.brahmadeo.supertonic.tts.utils.EngineThreads.selected(ctx)
        hybridEngine?.let { if (it.threads == threads) return it; it.close(); hybridEngine = null }
        val modelDir = File(ctx.filesDir, AssetManager.MODEL_VERSION)
        return try {
            HybridEngine(modelDir, threads).also { hybridEngine = it }
        } catch (t: Throwable) {
            Log.e("SupertonicTTS", "Failed to open HybridEngine: ${t.message}", t)
            null
        }
    }

    @Synchronized
    private fun maybeTeraEngine(ctx: Context? = appContext): TeraEngine? {
        ctx ?: return null
        if (!AssetManager.isTera(ctx)) {
            teraEngine?.close()
            teraEngine = null
            return null
        }
        val sampler=com.brahmadeo.supertonic.tts.tera.TeraQuality.selected(ctx).let {
            if (it == teraFailedSampler) com.brahmadeo.supertonic.tts.tera.TeraQuality.FAST else it }
        teraEngine?.let {
            if(it.sampler==sampler && it.threads==com.brahmadeo.supertonic.tts.utils.EngineThreads.selected(ctx) &&
                it.npuRequested==com.brahmadeo.supertonic.tts.utils.Npu.enabled(ctx)) return it
            it.close()
            teraEngine=null
        }
        val root = File(ctx.filesDir, "${AssetManager.MODEL_VERSION}/tera")
        return try {
            TeraEngine(root, ctx,sampler).also { teraEngine = it }
        } catch (t: Throwable) {
            Log.e("SupertonicTTS", "Failed to open TeraEngine sampler=$sampler", t)
            // An optional sampler (int8, teacher) that does not open must not stop reading: the default one does.
            teraFailedSampler = sampler
            if (sampler == com.brahmadeo.supertonic.tts.tera.TeraQuality.FAST) null
            else try { TeraEngine(root, ctx, com.brahmadeo.supertonic.tts.tera.TeraQuality.FAST).also { teraEngine = it } }
            catch (t2: Throwable) { Log.e("SupertonicTTS", "Failed to open TeraEngine", t2); null }
        }
    }

    init {
        try {
            System.loadLibrary("onnxruntime")
            System.loadLibrary("supertonic_tts")
        } catch (e: UnsatisfiedLinkError) {
            Log.e("SupertonicTTS", "Failed to load native library: ${e.message}")
        }
    }

    private var nativeThreads: Pair<Int, Int>? = null
    // Read once at init so callback.start() never waits for the model monitor.
    @Volatile private var nativeSampleRate = 44100
    private external fun init(modelPath: String, libPath: String, ortThreads: Int, xnnThreads: Int): Long
    private external fun synthesize(ptr: Long, text: String, lang: String, stylePath: String, speed: Float, bufferSeconds: Float, steps: Int, gain: Float): ByteArray
    private external fun getSocClass(ptr: Long): Int
    private external fun getSampleRate(ptr: Long): Int
    private external fun close(ptr: Long)
    private external fun reset(ptr: Long)

    @Synchronized
    fun isInitialized(modelPath: String): Boolean {
        if (nativePtr == 0L || currentModelPath != modelPath) return false
        return getSocClass(nativePtr) != -1 && (appContext?.let {
            nativeThreads == (com.brahmadeo.supertonic.tts.utils.EngineThreads.selected(it) to recommendedXnnThreads(it))
        } ?: true)
    }

    // XNNPACK executes the bulk of the ONNX graphs (Conv/MatMul) on the
    // Standard/FP32/FP16 presets, so its pool size — not ORT's — bounds
    // Rust-path synthesis speed. The old default of 1 left the heavy
    // vector_estimator/vocoder single-threaded while the hybrid Kotlin
    // path runs the same kernels with 6-thread XNNPACK (OrtVocoder /
    // OrtVectorEstimator). Match it, capped by the actual core count.
    private fun defaultXnnThreads(): Int =
        Runtime.getRuntime().availableProcessors().coerceIn(2, 6)

    /**
     * XNNPACK pool size for the active preset, or 0 to disable XNNPACK.
     *
     * The fp16 preset must run on plain CPU EP: XNNPACK is fp32-only and ORT
     * fails to build a session for fp16 graphs, which left the engine
     * uninitialised (synthesis silently produced nothing — a reader app just
     * scrolled through the text). The native side treats 0 as "no XNNPACK".
     */
    fun recommendedXnnThreads(context: Context): Int =
        if (AssetManager.getModelType(context) == "android_optimized_fp16") 0
        else com.brahmadeo.supertonic.tts.utils.EngineThreads.selected(context)

    @Synchronized
    fun initialize(modelPath: String, libPath: String, ortThreads: Int = appContext?.let { com.brahmadeo.supertonic.tts.utils.EngineThreads.selected(it) } ?: 4, xnnThreads: Int = appContext?.let { recommendedXnnThreads(it) } ?: defaultXnnThreads()): Boolean {
        if (nativePtr != 0L) {
            // Health check: Can we still talk to the engine?
            if (getSocClass(nativePtr) != -1) {
                if (currentModelPath == modelPath && nativeThreads == (ortThreads to xnnThreads)) {
                    Log.i("SupertonicTTS", "Engine already initialized and healthy for this path: $modelPath")
                    return true
                } else {
                    Log.i("SupertonicTTS", "Model path changed ($currentModelPath -> $modelPath). Re-initializing...")
                    release()
                }
            } else {
                Log.w("SupertonicTTS", "Engine pointer exists but is unhealthy. Re-initializing...")
                release()
            }
        }
        
        nativePtr = init(modelPath, libPath, ortThreads, xnnThreads)
        val success = nativePtr != 0L
        if (success) {
            currentModelPath = modelPath
            nativeThreads = ortThreads to xnnThreads
            nativeSampleRate = getSampleRate(nativePtr).takeIf { it > 0 } ?: 44100
            Log.i("SupertonicTTS", "Engine initialized successfully (ORT: $ortThreads, XNN: $xnnThreads) with model: $modelPath")
        } else {
            currentModelPath = null
            Log.e("SupertonicTTS", "Engine initialization FAILED")
        }
        return success
    }

    private var listeners = java.util.concurrent.CopyOnWriteArrayList<ProgressListener>()
    
    // VULN-003 fix: Use an atomic SessionContext to ensure sid and listener are updated together
    private class SessionContext(val sid: Long, val listener: ProgressListener?)
    private val currentSession = AtomicReference<SessionContext?>(null)

    interface ProgressListener {
        fun onProgress(sessionId: Long, current: Int, total: Int)
        fun onAudioChunk(sessionId: Long, data: ByteArray)
    }

    fun addProgressListener(listener: ProgressListener) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeProgressListener(listener: ProgressListener) {
        listeners.remove(listener)
    }

    // Called from JNI
    fun notifyProgress(current: Int, total: Int) {
        val ctx = currentSession.get()
        val sid = ctx?.sid ?: 0L
        val listener = ctx?.listener
        
        // Priority to task-specific listener
        if (listener != null) {
            listener.onProgress(sid, current, total)
        } else {
            // Only notify global listeners if no specific task listener is set
            for (l in listeners) l.onProgress(sid, current, total)
        }
    }

    // Called from JNI
    fun notifyAudioChunk(data: ByteArray) {
        val ctx = currentSession.get()
        val sid = ctx?.sid ?: 0L
        val listener = ctx?.listener
        
        // STRICT ISOLATION: Audio chunks ONLY go to the requester
        if (listener != null) {
            listener.onAudioChunk(sid, data)
        } else {
            // Only if no specific task listener is active (e.g. legacy app call)
            // we send to global listeners
            for (l in listeners) l.onAudioChunk(sid, data)
        }
    }

    @Volatile
    private var isCancelled = false

    fun setCancelled(cancelled: Boolean) {
        isCancelled = cancelled
    }

    // Called from JNI
    fun isCancelled(): Boolean {
        return isCancelled
    }

    private val sessionIdCounter = java.util.concurrent.atomic.AtomicLong()
    // Requests the listener is waiting for right now; reader look-ahead yields the model to them.
    private val foregroundWaiting = java.util.concurrent.atomic.AtomicInteger()

    /** Minimum audible pause at the end of a Kokoro/Shtorm chunk that ends a sentence, on every
     * reading path (Moon, built-in player, look-ahead, multi-voice parts), controlled by the
     * "audible punctuation pauses" switch; only missing silence is added. Tera and Silero keep
     * their own switches (Silero's fixed pauses are opt-in: the user found them choppy). */
    private fun sentencePauseMs(ctx: Context): Int {
        if (!AssetManager.isKokoro(ctx) && !AssetManager.isPocket(ctx)) return 0
        val prefs = ctx.getSharedPreferences("SupertonicPrefs", 0)
        return com.brahmadeo.supertonic.tts.utils.SentencePauses.milliseconds(prefs)
    }

    /** «Акустика помещения» only on characters' lines: the synthesis paths mark them for the call on this thread. */
    private val dialogue = ThreadLocal<Boolean>()
    fun <T> asDialogue(on: Boolean, block: () -> T): T { val was = dialogue.get(); dialogue.set(on); try { return block() } finally { dialogue.set(was) } }

    fun generateAudio(text: String, lang: String, stylePath: String, speed: Float = 1.0f, bufferDuration: Float = 0.0f, steps: Int = 5, gain: Float = 1.0f, listener: ProgressListener? = null, preparationGeneration: Long? = null, skipDictionary: Boolean = false, aheadOwner: String? = null): ByteArray? {
        // «Скобки → отдельной фразой»: a parenthesis is its own phrase, with a pause around it, a little faster and quieter.
        if (com.brahmadeo.supertonic.tts.utils.BracketReading.mode == com.brahmadeo.supertonic.tts.utils.BracketReading.Mode.ASIDE && text.contains('(')) {
            val segments = com.brahmadeo.supertonic.tts.utils.BracketReading.asides(text)
            if (segments.size > 1 || segments.firstOrNull()?.aside == true) {
                val B = com.brahmadeo.supertonic.tts.utils.BracketReading
                val silence = ByteArray(getAudioSampleRate() * B.ASIDE_PAUSE_MS / 1000 * 2)
                val out = java.io.ByteArrayOutputStream()
                for ((index, segment) in segments.withIndex()) {
                    if (isCancelled()) return null
                    if (segment.aside && out.size() > 0) { listener?.onAudioChunk(0L, silence); out.write(silence) }
                    val pcm = generateAudio(segment.text, lang, stylePath, speed * if (segment.aside) B.ASIDE_SPEED else 1f, bufferDuration, steps,
                        gain * if (segment.aside) B.ASIDE_GAIN else 1f, listener, preparationGeneration, skipDictionary, aheadOwner) ?: return null
                    out.write(pcm)
                    if (segment.aside && index < segments.lastIndex) { listener?.onAudioChunk(0L, silence); out.write(silence) }
                }
                return out.toByteArray()
            }
        }
        // «Темп аудиоспектакля»: уровень напряжения и «удар» этой фразы по разметке книги (ScenePacing).
        val paceCtx = routeContext(stylePath)?.takeIf { AssetManager.isRussianModel(it) }
        val pacePrefs = paceCtx?.getSharedPreferences("SupertonicPrefs", 0)
        val pace = paceCtx?.let { runCatching { com.brahmadeo.supertonic.tts.ambience.ScenePacing.of(it, text) }.getOrNull() }
            ?: com.brahmadeo.supertonic.tts.ambience.ScenePacing.NONE
        val paceSpeed = if (pacePrefs != null && dialogue.get() != true && com.brahmadeo.supertonic.tts.ambience.ScenePacing.tempoOn(pacePrefs))
            com.brahmadeo.supertonic.tts.ambience.ScenePacing.tempo(pace.level, com.brahmadeo.supertonic.tts.llm.VoiceEffects.expressiveness(paceCtx!!)) else 1f
        val leadMs = pacePrefs?.let { com.brahmadeo.supertonic.tts.ambience.ScenePacing.leadMs(it, pace.beat) } ?: 0
        val lead = if (leadMs > 0 && !isCancelled()) ByteArray(getAudioSampleRate() * leadMs / 1000 * 2).also { listener?.onAudioChunk(0L, it) } else null
        val tailMs = pacePrefs?.let { com.brahmadeo.supertonic.tts.ambience.ScenePacing.tailMs(it, pace.level, text) } ?: 0
        val paced = generateAudioPaced(text, lang, stylePath, speed * paceSpeed, bufferDuration, steps, gain, listener, preparationGeneration, skipDictionary, aheadOwner)
            ?: return null
        if (isCancelled()) return paced
        val tail = if (tailMs > 0) ByteArray(getAudioSampleRate() * tailMs / 1000 * 2).also { listener?.onAudioChunk(0L, it) } else null
        return if (lead == null && tail == null) paced else (lead ?: ByteArray(0)) + paced + (tail ?: ByteArray(0))
    }

    private fun generateAudioPaced(text: String, lang: String, stylePath: String, speed: Float, bufferDuration: Float, steps: Int, gain: Float, listener: ProgressListener?, preparationGeneration: Long?, skipDictionary: Boolean, aheadOwner: String?): ByteArray? {
        // Several voices (roles, book characters, mixed models) read at one tempo: each is scaled to the selected voice.
        val voiceSpeed = appContext?.takeIf { routeContext(stylePath)?.let { AssetManager.isRussianModel(it) } == true }?.let { ctx ->
            com.brahmadeo.supertonic.tts.utils.VoiceTempo.speed(ctx, stylePath, speed, getAudioSampleRate()) { voice, phrase ->
                if (isCancelled()) null else com.brahmadeo.supertonic.tts.llm.VoiceEffects.with(com.brahmadeo.supertonic.tts.llm.VoiceEffects.Delivery.NORMAL, 0f) {
                    generateAudioOne(phrase, "ru", voice, 1.0f, 0f, steps, 1.0f, null, preparationGeneration, true, null) }
            }
        } ?: speed
        val pcm = generateAudioOne(text,lang,stylePath,voiceSpeed,bufferDuration,steps,gain,listener,preparationGeneration,skipDictionary,aheadOwner)
        val pauseMs = routeContext(stylePath)?.let { sentencePauseMs(it) } ?: 0
        // One inference per chunk: Kokoro pays ~0.5 s per call, so splitting sentences into
        // separate calls cost far more than it gained. Only the chunk end gets a pause.
        if (pcm == null || pauseMs <= 0 || isCancelled() || text.trimEnd('"', '\'', '»', '”', ')', ']', ' ').lastOrNull() !in listOf('.', '!', '?', '…')) return pcm
        val missing = com.brahmadeo.supertonic.tts.tera.TeraPunctuationPauses.missingSilenceSamples(pcm,
            com.brahmadeo.supertonic.tts.tera.TeraPunctuationPauses.endPauseMs(text, pauseMs), getAudioSampleRate())
        if (missing <= 0) return pcm
        val silence = ByteArray(missing * 2)
        listener?.onAudioChunk(0L, silence)
        return pcm + silence
    }

    private fun generateAudioOne(text: String, lang: String, stylePath: String, plainSpeed: Float, bufferDuration: Float, steps: Int, plainGain: Float, listener: ProgressListener?, preparationGeneration: Long?, skipDictionary: Boolean, aheadOwner: String?): ByteArray? {
        if(preparationGeneration != null && preparationGeneration != com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache.generation) return null
        touchAudio()
        val generation = com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache.generation
        // «Аудиоспектакль»: the delivery of this piece (whisper, shout, thought, letter) — its own tempo and level, so
        // its own cache entry (speed and gain are part of the key).
        val delivery = com.brahmadeo.supertonic.tts.llm.VoiceEffects.delivery()
        val expressive = appContext?.let { com.brahmadeo.supertonic.tts.llm.VoiceEffects.expressiveness(it) } ?: 1f
        val speed = plainSpeed * com.brahmadeo.supertonic.tts.llm.VoiceEffects.speedOf(delivery, expressive)
        val gain = plainGain * com.brahmadeo.supertonic.tts.llm.VoiceEffects.gainOf(delivery, expressive)
        // Resolve the scene once per request, before the model lock. Fast lookup and insertion share this full key.
        val room = if (delivery == com.brahmadeo.supertonic.tts.llm.VoiceEffects.Delivery.THOUGHT) com.brahmadeo.supertonic.tts.llm.VoiceEffects.THOUGHT_ROOM
            else routeContext(stylePath)?.let { com.brahmadeo.supertonic.tts.ambience.VoiceRoom.forText(it, text, dialogue.get() == true) }
        // The headphone scene places the voice in this piece's space (street, room, hall…): the renderer reads it on
        // this thread. Only foreground pieces move the scene continuity.
        routeContext(stylePath)?.let { com.brahmadeo.supertonic.tts.llm.VoiceEffects.setSpace(
            com.brahmadeo.supertonic.tts.ambience.VoiceRoom.spaceOf(it, text, preparationGeneration == null), preparationGeneration == null) }
        val cacheKey=routeContext(stylePath)?.let { audioKey(it,text,lang,stylePath,speed,steps,gain,skipDictionary) + "\u0000output=" + getAudioSampleRate() + "\u0000room=" + (room?.let { r -> r.name + ":" + com.brahmadeo.supertonic.tts.ambience.VoiceRoom.strength(it) } ?: "") }
        if(cacheKey!=null) audioCache.get(cacheKey,consumeAhead=preparationGeneration==null,aheadOwner=aheadOwner)?.let { return deliverCached(text,it,listener) }
        val foreground=preparationGeneration==null
        // The monitor is unfair: a look-ahead loop could re-take it between its own sentences.
        if(foreground) foregroundWaiting.incrementAndGet()
        else while(foregroundWaiting.get()>0 && !isCancelled()) Thread.sleep(5)
        var counted=foreground
        val waiting=android.os.SystemClock.elapsedRealtime()
        try {
            return synchronized(this) {
                if(counted) { foregroundWaiting.decrementAndGet(); counted=false }
                // Settings may have changed while waiting: do not synthesize new settings under an old key/room.
                if (generation != com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache.generation)
                    return@synchronized generateAudioOne(text,lang,stylePath,plainSpeed,bufferDuration,steps,plainGain,listener,preparationGeneration,skipDictionary,aheadOwner)
                val elapsed=android.os.SystemClock.elapsedRealtime()-waiting
                if(elapsed>100) Log.i("ReaderAhead","Uncached model lock wait=${elapsed}ms chars=${text.length} foreground=$foreground")
                generateAudioLocked(text,lang,stylePath,speed,bufferDuration,steps,gain,listener,preparationGeneration,skipDictionary,aheadOwner,room,cacheKey)
            }
        } finally { if(counted) foregroundWaiting.decrementAndGet() }
    }

    private fun deliverCached(text: String, hit: com.brahmadeo.supertonic.tts.utils.SpeechAudioCache.Hit, listener: ProgressListener?): ByteArray? {
        val cached=hit.pcm
        val sid=sessionIdCounter.incrementAndGet()
        com.brahmadeo.supertonic.tts.utils.DiagLog.i("ReaderAhead","PCM cache hit chars=${text.length} bytes=${cached.size} entries=${hit.entries} retainedBytes=${hit.retainedBytes}")
        var offset=0
        while(offset<cached.size && !isCancelled()) {
            val end=minOf(offset+48000,cached.size)
            listener?.onAudioChunk(sid,cached.copyOfRange(offset,end)); offset=end
        }
        return if(isCancelled()) null else cached
    }

    /** Called only under the model monitor; cached delivery never enters it. */
    private fun generateAudioLocked(text: String, lang: String, stylePath: String, speed: Float, bufferDuration: Float, steps: Int, gain: Float, listener: ProgressListener?, preparationGeneration: Long?, skipDictionary: Boolean, aheadOwner: String?, room: com.brahmadeo.supertonic.tts.ambience.VoiceRoom.Room?, cacheKey: String?): ByteArray? {
        if(preparationGeneration != null && preparationGeneration != com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache.generation) return null
        if(cacheKey!=null) audioCache.get(cacheKey,consumeAhead=preparationGeneration==null,aheadOwner=aheadOwner)?.let { return deliverCached(text,it,listener) }
        val sid = sessionIdCounter.incrementAndGet()
        currentSession.set(SessionContext(sid, listener))

        try {
            val context = routeContext(stylePath)
            if (context != null && AssetManager.isRussianModel(context)) {
                val sourceRate = when { AssetManager.isSilero(context) -> 48000; AssetManager.isTera(context) -> 44100; else -> 24000 }
                val targetRate = getAudioSampleRate()
                val converter = if (sourceRate != targetRate) com.brahmadeo.supertonic.tts.utils.StreamingPcmResampler(sourceRate, targetRate) else null
                // «Обработка звука»: after the resampler, at the output rate (also reads the soft-limiter switch).
                val filters = com.brahmadeo.supertonic.tts.utils.SpeechFilters.stream(context, targetRate)
                val reverb = room?.let { com.brahmadeo.supertonic.tts.ambience.VoiceRoom.Stream(targetRate, it, com.brahmadeo.supertonic.tts.ambience.VoiceRoom.strength(context)) }
                val converted = java.io.ByteArrayOutputStream()
                val routedListener = if (converter == null && filters == null && reverb == null) listener else object : ProgressListener {
                    override fun onProgress(sessionId: Long, current: Int, total: Int) { listener?.onProgress(sessionId, current, total) }
                    override fun onAudioChunk(sessionId: Long, data: ByteArray) {
                        if (isCancelled()) return
                        val resampled = converter?.feed(data) ?: data
                        val filtered = filters?.feed(resampled) ?: resampled
                        val bytes = reverb?.feed(filtered) ?: filtered
                        converted.write(bytes)
                        if (bytes.isNotEmpty()) listener?.onAudioChunk(sessionId, bytes)
                    }
                }
                // Beyond a model's clean speed it speaks at its limit and the audio is time-stretched (WSOLA); Tera does
                // this inside its engine. The stretched part cannot stream, so it is handed over once it is ready.
                fun stretched(synth: (Float, ProgressListener?) -> ByteArray): ByteArray {
                    val (modelSpeed, rate) = com.brahmadeo.supertonic.tts.utils.TimeStretch.split(context, AssetManager.getModelType(context), speed)
                    if (!com.brahmadeo.supertonic.tts.utils.TimeStretch.needed(rate)) return synth(speed, routedListener)
                    val raw = synth(modelSpeed, null)
                    if (raw.isEmpty() || isCancelled()) return raw
                    val pcm = com.brahmadeo.supertonic.tts.utils.TimeStretch.stretchPcm16(raw, rate, sourceRate)
                    var position = 0
                    while (position < pcm.size && !isCancelled()) {
                        val end = minOf(position + 48000, pcm.size)
                        routedListener?.onAudioChunk(sid, pcm.copyOfRange(position, end)); position = end
                    }
                    return pcm
                }
                fun russianEngine(textPart: String): ByteArray = when {
                    AssetManager.isKokoro(context) -> stretched { s, l -> maybeKokoroEngine(context).synthesize(textPart, stylePath, s, gain, l, sid) }
                    AssetManager.isPocket(context) -> stretched { s, l -> maybePocketEngine(context).synthesize(textPart, stylePath, s, gain, l, sid) }
                    AssetManager.isSilero(context) -> stretched { s, l -> maybeSileroEngine(context).synthesize(textPart, stylePath, s, gain, l, sid) }
                    else -> { lastTeraUse = android.os.SystemClock.elapsedRealtime()
                        maybeTeraEngine(context)?.synthesize(textPart, lang, stylePath, speed, gain, routedListener, sid, skipDictionary)
                            .also { lastTeraUse = android.os.SystemClock.elapsedRealtime() } ?: ByteArray(0) }
                }
                fun russian(textPart: String): ByteArray = com.brahmadeo.supertonic.tts.utils.SpeedHint.synth(context, sourceRate,
                    live = preparationGeneration == null) { russianEngine(textPart) }
                // A whole non-Russian request (the reader set another language) goes to that language's engine.
                val routingText = com.brahmadeo.supertonic.tts.utils.RussianBookNormalizer.romanNumerals(text)
                val parts = if (!lang.lowercase().startsWith("ru") && !routingText.any { it in 'Ѐ'..'ӿ' })
                    listOf(com.brahmadeo.supertonic.tts.foreign.ForeignText.Part(routingText, true))
                    else com.brahmadeo.supertonic.tts.foreign.ForeignText.split(routingText)
                val output = java.io.ByteArrayOutputStream()
                for (part in parts) {
                    if (isCancelled()) return null
                    if (part.text.isBlank()) continue
                    val foreign = if (part.foreign && com.brahmadeo.supertonic.tts.foreign.ForeignTts.enabled(context)) com.brahmadeo.supertonic.tts.foreign.ForeignTts.synthesize(context,
                        part.text, com.brahmadeo.supertonic.tts.foreign.ForeignTts.language(context, part.text, lang), speed, sourceRate, gain) else null
                    if (isCancelled()) return null
                    if (foreign != null) {
                        var position = 0
                        while (position < foreign.size && !isCancelled()) {
                            val end = minOf(position + 48000, foreign.size)
                            routedListener?.onAudioChunk(sid, foreign.copyOfRange(position, end)); position = end
                        }
                        output.write(foreign)
                    } else {
                        val textPart = if (part.foreign) foreignFallbackNormalizer.normalize(com.brahmadeo.supertonic.tts.foreign.ForeignText.transliterate(part.text), "ru") else part.text
                        val pcm = russian(textPart)
                        if (pcm.isEmpty()) return null
                        output.write(pcm)
                    }
                }
                val result = if (converter == null && filters == null && reverb == null) output.toByteArray() else {
                    val rest = converter?.finish() ?: ByteArray(0)
                    val filteredTail = if (filters == null) rest else filters.feed(rest) + filters.finish()
                    val tail = reverb?.feed(filteredTail) ?: filteredTail
                    converted.write(tail)
                    if (tail.isNotEmpty() && !isCancelled()) listener?.onAudioChunk(sid, tail)
                    converted.toByteArray()
                }
                com.brahmadeo.supertonic.tts.utils.DiagLog.i("BookModels", "Synthesis model=${AssetManager.getModelType(context)} rate=$sourceRate->$targetRate bytes=${result.size}")
                return result.takeIf { it.isNotEmpty() && !isCancelled() }?.also { if(cacheKey != null) cacheAudio(cacheKey,it,preparationGeneration != null,aheadOwner) }
            }
            // Route to the hybrid Kotlin engine if the active preset is the
            // INT4 + INT8 VE bundle; the native Rust pipeline can't read
            // .tflite models.
            maybeHybridEngine()?.let { engine ->
                return try {
                    val data = engine.synthesize(text, lang, stylePath, speed, steps, gain, listener, sid)
                    if (data.isNotEmpty()) data else null
                } catch (e: Exception) {
                    Log.e("SupertonicTTS", "Hybrid synthesis exception: ${e.message}", e)
                    null
                }
            }

            if (nativePtr == 0L) {
                Log.e("SupertonicTTS", "Engine not initialized")
                return null
            }
            appContext?.let { ctx ->
                val threads = com.brahmadeo.supertonic.tts.utils.EngineThreads.selected(ctx)
                if (nativeThreads != (threads to recommendedXnnThreads(ctx))) {
                    val model = currentModelPath ?: return null
                    if (!initialize(model, ctx.applicationInfo.nativeLibraryDir + "/libonnxruntime.so")) return null
                }
            }
            val data = synthesize(nativePtr, text, lang, stylePath, speed, bufferDuration, steps, gain)
            return if (data.isNotEmpty()) data else null
        } catch (e: Exception) {
            Log.e("SupertonicTTS", "Native synthesis exception: ${e.message}")
            return null
        } finally {
            currentSession.set(null)
            touchAudio()
            scheduleTeraIdle()
        }
    }

    @Synchronized
    fun getSoC(): Int {
        if (nativePtr == 0L) return -1
        return getSocClass(nativePtr)
    }

    /** Lock-free: a cached reply must not wait while look-ahead synthesizes later text. */
    fun getAudioSampleRate(): Int {
        if (appContext?.let { AssetManager.isKokoro(it) } == true) return 24000
        if (appContext?.let { AssetManager.isPocket(it) } == true) return 24000
        if (appContext?.let { AssetManager.isSilero(it) } == true) return 48000
        if (appContext?.let { AssetManager.isTera(it) } == true) return 44100
        if (nativePtr == 0L) return 44100
        return nativeSampleRate
    }

    // True once the engine has run one full synthesize() pass since process
    // start. That first pass is where XNNPACK JITs its kernels for the current
    // SoC's instruction set and where ORT lays out activation buffers. Both
    // costs are paid only once per process; subsequent calls inherit the
    // warmed state. We track this so the two services don't double-prewarm.
    @Volatile
    private var prewarmed: Boolean = false

    /**
     * Run a throwaway synthesis to warm ORT graph / XNNPACK kernels.
     *
     * Best-effort and idempotent — silently no-ops if the engine isn't
     * initialised, the voice file is missing, or a prewarm has already
     * happened. Designed to be called once per service onCreate.
     *
     * Heavy: blocks the calling thread for ~500ms-1.5s on weak SoCs. Call
     * from a background thread, not from onCreate's main-thread context.
     */
    fun prewarm(stylePath: String) {
        if (prewarmed) return
        // For the hybrid INT4 preset the Rust nativePtr is intentionally 0 —
        // gate on either path being ready so XNNPACK kernel compilation runs
        // once at startup instead of on the user's first sentence.
        // maybeTeraEngine() would close a book's resident Tera engine when the main model is another one.
        if (appContext?.let { AssetManager.isSilero(it) } != true && nativePtr == 0L && maybeHybridEngine() == null &&
            (appContext?.let { AssetManager.isTera(it) } != true || maybeTeraEngine() == null)) {
            Log.w("SupertonicTTS", "prewarm skipped: engine not ready")
            return
        }
        if (!java.io.File(stylePath).exists()) {
            Log.w("SupertonicTTS", "prewarm skipped: missing voice style $stylePath")
            return
        }
        // Use lang="en" + steps=3 for fastest possible warmup pass — the goal
        // is to compile kernels, not to produce useful audio. Result is
        // discarded by passing through generateAudio's regular path which
        // returns the PCM as a ByteArray we drop on the floor.
        try {
            val t0 = System.currentTimeMillis()
            generateAudio(
                text = ".",
                lang = if (appContext?.let { AssetManager.isRussianModel(it) } == true) "ru" else "en",
                stylePath = stylePath,
                speed = 1.0f,
                bufferDuration = 0.0f,
                steps = 3,
                gain = 1.0f,
                listener = null
            )
            val dt = System.currentTimeMillis() - t0
            prewarmed = true
            Log.i("SupertonicTTS", "Prewarm complete in ${dt}ms")
        } catch (e: Throwable) {
            Log.w("SupertonicTTS", "Prewarm failed (ignored)", e)
        }
    }

    @Synchronized
    fun release() {
        teraIdleTask?.cancel(false); teraIdleTask = null
        com.brahmadeo.supertonic.tts.llm.ReaderAudioAhead.cancel()
        com.brahmadeo.supertonic.tts.foreign.ForeignTts.reset()
        pocketEngine?.close()
        pocketEngine=null
        kokoroEngine?.close()
        kokoroEngine=null
        sileroEngines.values.forEach { it.close() }; sileroEngines.clear()
        prewarmed = false
        teraEngine?.let {
            try { it.close() } catch (t: Throwable) { Log.w("SupertonicTTS", "TeraEngine close failed", t) }
            teraEngine = null
        }
        hybridEngine?.let {
            try { it.close() } catch (t: Throwable) { Log.w("SupertonicTTS", "HybridEngine close failed", t) }
            hybridEngine = null
        }
        if (nativePtr != 0L) {
            Log.i("SupertonicTTS", "Releasing engine: $nativePtr")
            close(nativePtr)
            nativePtr = 0
        }
    }

    /** After a model switch the previous engine would stay resident until its idle timer
     * (up to 2 min), so two large models could share RAM. Keep only the active one. */
    @Synchronized
    fun releaseInactive() {
        val ctx = appContext ?: return
        if (!AssetManager.isKokoro(ctx)) { kokoroEngine?.close(); kokoroEngine = null }
        if (!AssetManager.isPocket(ctx)) { pocketEngine?.close(); pocketEngine = null }
        sileroEngines.entries.removeAll { (model, engine) -> if (model != AssetManager.getModelType(ctx)) { engine.close(); true } else false }
        if (!AssetManager.isTera(ctx)) {
            teraIdleTask?.cancel(false); teraIdleTask = null
            teraEngine?.let { runCatching { it.close() }; teraEngine = null; prewarmed = false }
        }
        if (AssetManager.getModelType(ctx) != "android_optimized_int8") hybridEngine?.let { runCatching { it.close() }; hybridEngine = null }
        Log.i("SupertonicTTS", "Inactive engines released for model=${AssetManager.getModelType(ctx)}")
    }

    /** Keep the book's selected engines, evict engines from an earlier book. Idle timers still release weights. */
    @Synchronized fun trimBookEngines(selected: Set<String>) {
        // The main model's engine always stays: it reads everything outside the book.
        val models = selected + listOfNotNull(appContext?.let { AssetManager.getModelType(it) })
        if (AssetManager.KOKORO_MODEL !in models) { kokoroEngine?.close(); kokoroEngine = null }
        if (AssetManager.POCKET_MODEL !in models) { pocketEngine?.close(); pocketEngine = null }
        if (AssetManager.TERA_MODEL !in models) { teraIdleTask?.cancel(false); teraIdleTask = null; teraEngine?.close(); teraEngine = null; prewarmed = false }
        sileroEngines.entries.removeAll { (model, engine) -> if (model !in models) { engine.close(); true } else false }
    }

    @Synchronized
    fun reset() {
        if (nativePtr != 0L) {
            reset(nativePtr)
        }
    }
}
