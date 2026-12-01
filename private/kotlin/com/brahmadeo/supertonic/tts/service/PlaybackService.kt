@file:Suppress("DEPRECATION")
package com.brahmadeo.supertonic.tts.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.IBinder
import android.os.RemoteCallbackList
import android.os.RemoteException
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.brahmadeo.supertonic.tts.R
import com.brahmadeo.supertonic.tts.SupertonicTTS
import com.brahmadeo.supertonic.tts.utils.PlaybackPrefs
import com.brahmadeo.supertonic.tts.utils.AssetManager
import com.brahmadeo.supertonic.tts.utils.QueueItem
import com.brahmadeo.supertonic.tts.utils.QueueManager
import com.brahmadeo.supertonic.tts.utils.TextNormalizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class PlaybackService : Service(), SupertonicTTS.ProgressListener, AudioManager.OnAudioFocusChangeListener {

    private val binder = object : IPlaybackService.Stub() {
        override fun synthesizeAndPlay(text: String, lang: String, stylePath: String, speed: Float, steps: Int, startIndex: Int, voiceTest: Boolean) {
            this@PlaybackService.synthesizeAndPlay(text, lang, stylePath, speed, steps, startIndex, voiceTest)
        }

        override fun addToQueue(text: String, lang: String, stylePath: String, speed: Float, steps: Int, startIndex: Int) {
            this@PlaybackService.addToQueue(text, lang, stylePath, speed, steps, startIndex)
        }

        override fun play() {
            this@PlaybackService.play()
        }

        override fun pause() {
            this@PlaybackService.pause()
        }

        override fun stop() {
            this@PlaybackService.stopServicePlayback()
        }

        override fun isServiceActive(): Boolean {
            return this@PlaybackService.isServiceActive()
        }

        override fun setListener(listener: IPlaybackListener?) {
            this@PlaybackService.setListener(listener)
        }

        override fun removeListener(listener: IPlaybackListener?) {
            this@PlaybackService.removeListener(listener)
        }

        override fun getCurrentIndex(): Int {
            return currentSentenceIndex
        }
    }

    private val listeners = RemoteCallbackList<IPlaybackListener>()

    fun setListener(listener: IPlaybackListener?) {
        if (listener != null) {
            listeners.register(listener)
            try {
                listener.onStateChanged(isPlaying, audioTrack != null || isSynthesizing, isSynthesizing)
                listener.onProgress(currentSentenceIndex, -1, activeReadingItem?.contentId.orEmpty())
            } catch (_: RemoteException) {}
        }
    }

    fun removeListener(listener: IPlaybackListener?) {
        if (listener != null) {
            listeners.unregister(listener)
        }
    }

    private var mediaSession: MediaSessionCompat? = null
    private var audioTrack: AudioTrack? = null
    private var lastTrackRate: Int = -1
    private var trackChannels: Int = 1
    @Volatile private var isPlaying = false
    @Volatile private var voiceTestPlayback = false
    @Volatile private var isSynthesizing = false
    private val textNormalizer = TextNormalizer()
    private var resumeOnFocusGain = false
    
    private val serviceScope = CoroutineScope(Dispatchers.Main + Job())
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    
    private lateinit var audioManager: AudioManager
    private var focusRequest: AudioFocusRequest? = null

    private val attributionContext: Context by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            createAttributionContext("supertonic_playback")
        } else {
            this
        }
    }

    private var currentSentenceIndex: Int = 0

    /**
     * Buffer between the Rust inference thread (producer) and the AudioTrack
     * write loop (consumer). Capacity ~50 chunks gives the inference thread
     * up to ~5 seconds of look-ahead, which is enough to (a) hide the
     * per-sentence inference startup cost across paragraph boundaries and
     * (b) absorb temporary RTF dips (thermal throttle, garbage collection,
     * a particularly long sentence) without an underrun click.
     */
    private data class ReadingItem(val text: String, val lang: String, val style: String, val speed: Float, val steps: Int,
        val chunks: com.brahmadeo.supertonic.tts.utils.ReadingTextChunks, val voiceTest: Boolean) {
        val contentId = com.brahmadeo.supertonic.tts.utils.PlaybackContentGate.fingerprint(text)
    }
    private data class AudioPacket(val bytes: ByteArray, val index: Int = -1, val item: ReadingItem? = null)
    @Volatile private var currentAudioChannel: Channel<AudioPacket>? = null
    private var activeReadingItem: ReadingItem? = null

    /**
     * Streaming listener for one synthesis job, bound to that job's channel so a
     * late chunk can never reach the next text. Called on the inference thread
     * for each finished audio chunk; the blocking send parks that thread while
     * the channel is full — that's our backpressure signal. A separate coroutine
     * drains the channel into AudioTrack. Stopping cancels the channel, which
     * wakes a parked send (see [cancelSynthesis]).
     */
    private fun streamingListener(channel: Channel<AudioPacket>, preRoll: com.brahmadeo.supertonic.tts.utils.PreRollGate?, headphone: com.brahmadeo.supertonic.tts.spatial.SpeechRenderer?) = object : SupertonicTTS.ProgressListener {
        override fun onProgress(sessionId: Long, current: Int, total: Int) {
            // chunk-level progress inside a single sentence — uninteresting at the UI level
        }

        override fun onAudioChunk(sessionId: Long, data: ByteArray) {
            if (SupertonicTTS.isCancelled()) return
            val output = if (trackChannels == 2) headphone?.feed(data, com.brahmadeo.supertonic.tts.llm.VoiceEffects.pan() * 180f, com.brahmadeo.supertonic.tts.llm.VoiceEffects.distance(com.brahmadeo.supertonic.tts.llm.VoiceEffects.delivery()), com.brahmadeo.supertonic.tts.llm.VoiceEffects.space(), com.brahmadeo.supertonic.tts.llm.VoiceEffects.stage().let { st -> st.elevation }, com.brahmadeo.supertonic.tts.llm.VoiceEffects.stage().near, com.brahmadeo.supertonic.tts.llm.VoiceEffects.stage().who)
                ?: com.brahmadeo.supertonic.tts.llm.VoiceEffects.stereo(data, com.brahmadeo.supertonic.tts.llm.VoiceEffects.pan()) else data
            preRoll?.queued(output.size)
            com.brahmadeo.supertonic.tts.utils.PlaybackBuffer.sendBlocking(channel, AudioPacket(output))
        }
    }

    companion object {
        const val CHANNEL_ID = ReadingNotificationChannels.PLAYBACK
        const val NOTIFICATION_ID = 1
        const val TAG = "PlaybackService"
        const val VOLUME_BOOST_FACTOR = 2.5f
        const val AUDIO_WRITE_CHUNK_SIZE = 8192
        /** True while audio is actually playing: the NPU cleaner must not close models under the speaker. */
        @Volatile var playing = false
            internal set
    }

    override fun onBind(intent: Intent): IBinder {
        return binder
    }

    override fun onCreate() {
        super.onCreate()
        SupertonicTTS.setApplicationContext(this)
        createNotificationChannel()
        CallInterruption.register(this, this) { pause() }
        SleepTimer.initialize(this)
        ReadingControls.register(this, this, { pause() }, { stopServicePlayback() }, { play() }, { skipParagraph(it) })
        com.brahmadeo.supertonic.tts.utils.LexiconManager.load(this)
        com.brahmadeo.supertonic.tts.utils.AccentDictionaryManager.load(this)
        com.brahmadeo.supertonic.tts.utils.PunctuationPrefs.load(this)
        com.brahmadeo.supertonic.tts.utils.PlaybackPrefs.load(this)
        QueueManager.initialize(this)

        audioManager = attributionContext.getSystemService(AUDIO_SERVICE) as AudioManager
        val powerManager = attributionContext.getSystemService(POWER_SERVICE) as android.os.PowerManager
        wakeLock = powerManager.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Supertonic:PlaybackWakeLock").apply {
            // Idempotent acquire/release. Without this, a rapid sequence of
            // synthesizeAndPlay() calls (e.g. queue with auto-advance, or
            // MacroDroid hammering the TTS service) acquires the lock once
            // per call but the stop path releases it only once — the lock
            // stays held until its 10-minute auto-timeout, falsely keeping
            // the CPU awake.
            setReferenceCounted(false)
        }
        
        val modelPath = File(filesDir, "${com.brahmadeo.supertonic.tts.utils.AssetManager.MODEL_VERSION}/onnx").absolutePath
        val libPath = applicationInfo.nativeLibraryDir + "/libonnxruntime.so"
        if (!com.brahmadeo.supertonic.tts.utils.AssetManager.isRussianModel(this) &&
            com.brahmadeo.supertonic.tts.utils.AssetManager.getModelType(this) != "android_optimized_int8") {
            SupertonicTTS.initialize(modelPath, libPath, xnnThreads = SupertonicTTS.recommendedXnnThreads(this))
        }
        // Prewarm: synthesize a throwaway "." in the background so XNNPACK
        // JITs its kernels and ORT lays out activation buffers before the
        // user's first real request. Saves ~300-700 ms off the first audible
        // word on weak SoCs. Best-effort; idempotent (SupertonicTTS guards
        // against double-prewarming).
        serviceScope.launch(Dispatchers.IO) {
            if (!com.brahmadeo.supertonic.tts.utils.AssetManager.isReady(this@PlaybackService)) return@launch
            val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
            val voiceFile = prefs.getString("selected_voice", "F3.json") ?: "F3.json"
            val stylePath = com.brahmadeo.supertonic.tts.utils.AssetManager.voiceFile(this@PlaybackService, voiceFile).absolutePath
            SupertonicTTS.prewarm(stylePath)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP_PLAYBACK") {
            stopServicePlayback()
        } else if (intent?.action == "PLAY_PLAYBACK") {
            play()
        } else if (intent?.action == "PAUSE_PLAYBACK") {
            pause()
        } else if (intent?.action == "RESET_ENGINE") {
            SupertonicTTS.release()
            val modelPath = File(filesDir, "${com.brahmadeo.supertonic.tts.utils.AssetManager.MODEL_VERSION}/onnx").absolutePath
            val libPath = applicationInfo.nativeLibraryDir + "/libonnxruntime.so"
            if (!com.brahmadeo.supertonic.tts.utils.AssetManager.isRussianModel(this) &&
                com.brahmadeo.supertonic.tts.utils.AssetManager.getModelType(this) != "android_optimized_int8") {
                SupertonicTTS.initialize(modelPath, libPath, xnnThreads = SupertonicTTS.recommendedXnnThreads(this))
            }
        }
        return START_NOT_STICKY
    }

    fun isServiceActive(): Boolean {
        return isPlaying || isSynthesizing
    }

    fun addToQueue(text: String, lang: String, stylePath: String, speed: Float, steps: Int, startIndex: Int) {
        QueueManager.add(QueueItem(
            text = text,
            lang = lang,
            stylePath = stylePath,
            speed = speed,
            steps = steps,
            startIndex = startIndex
        ))
    }

    private var synthesisJob: Job? = null
    private val playbackMutex = kotlinx.coroutines.sync.Mutex()

    /** Stop the running synthesis job. Its callback may be parked in a blocking send on a full
     * channel whose consumer has already stopped; only cancelling the channel wakes it, otherwise
     * cancelAndJoin never returns and the engine monitor stays held. */
    private suspend fun cancelSynthesis() {
        SupertonicTTS.setCancelled(true)
        currentAudioChannel?.cancel()
        synthesisJob?.cancelAndJoin()
        com.brahmadeo.supertonic.tts.spatial.HeadphoneScene.invalidate("player")
    }

    fun synthesizeAndPlay(text: String, lang: String, stylePath: String, speed: Float, steps: Int, startIndex: Int = 0, voiceTest: Boolean = false) {
        SleepTimer.manualResume()
        ReadingControls.internalStarted()
        serviceScope.launch {
            playbackMutex.lock()
            try {
            if (CallInterruption.active()) return@launch
            // Cancel any in-flight synthesis, but keep the AudioTrack alive so the
            // next sentence can stream straight in without a re-init delay.
            if (synthesisJob?.isActive == true) cancelSynthesis()
            com.brahmadeo.supertonic.tts.spatial.HeadphoneScene.invalidate("player", stage = true)
            com.brahmadeo.supertonic.tts.llm.LlmPreparation.cancelApp()
            if (startIndex == 0) com.brahmadeo.supertonic.tts.llm.LlmPreparation.newAppText()

            val rate = SupertonicTTS.getAudioSampleRate()
            ensureAudioTrack(rate, if (!voiceTest && com.brahmadeo.supertonic.tts.llm.VoiceEffects.stereo(this@PlaybackService) && AssetManager.isRussianModel(this@PlaybackService)) 2 else 1)
            try { audioTrack?.pause(); audioTrack?.flush(); audioTrack?.setVolume(1.0f) } catch (_: Exception) {}

            voiceTestPlayback = voiceTest
            Log.i(TAG,"Playback mode=${if(voiceTest) "voice-test" else "reading"} background=${!voiceTest}")
            isSynthesizing = true
            isPlaying = true
            SupertonicTTS.setCancelled(false)

            updatePlaybackState(PlaybackStateCompat.STATE_BUFFERING)
            startForegroundService(getString(R.string.notif_synthesizing), false)
            notifyListenerState(false)

            wakeLock?.acquire(10 * 60 * 1000L)

            if (!requestAudioFocus()) {
                Log.w(TAG, "Audio Focus denied")
            }

            // When pre-roll is OFF (default) we kick AudioTrack into PLAYING
            // immediately so the first synthesized chunk plays as soon as it
            // arrives — same as before this feature existed. When pre-roll is
            // ON we keep AudioTrack stopped here; the consumer below starts
            // playback only after enough audio is buffered in the channel.
            // Writing PCM to AudioTrack in PAUSED state is a no-op on Android
            // (it returns immediately without queuing), so we have to hold
            // the chunks in the in-memory channel until play() is called.
            val preRollEnabled = PlaybackPrefs.preRollEnabled
            if (!preRollEnabled) {
                try {
                    if (audioTrack?.state == AudioTrack.STATE_INITIALIZED &&
                        audioTrack?.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        audioTrack?.play()
                    }
                } catch (e: IllegalStateException) {
                    Log.e(TAG, "AudioTrack.play() failed", e)
                }
            }

            // Auto-detect Russian when the in-app language picker disagrees
            // with the actual text content. Mirrors the same heuristic used
            // in SupertonicTextToSpeechService for system-TTS calls, so
            // pasting Russian into an "English"-selected session still routes
            // through the Russian normalisation path (numbers, accent
            // dictionary).
            val effectiveLang = autoDetectRussian(text, lang)

            synthesisJob = launch(Dispatchers.IO) {
                val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
                val isAdvancedEnabled = prefs.getBoolean("is_advanced_normalization", false)

                // Keep up to 500 chunks of synthesized audio in RAM so the
                // producer can prepare later sentences while AudioTrack plays
                // earlier ones. Stopping cancels this channel (cancelSynthesis).
                val channel = Channel<AudioPacket>(capacity = com.brahmadeo.supertonic.tts.utils.PlaybackBuffer.CAPACITY)
                currentAudioChannel = channel

                // When pre-roll is enabled, the consumer waits on this gate
                // before starting AudioTrack. It opens once preRollSentences
                // sentences have finished synthesis, earlier when the queued
                // audio would otherwise fill the channel, or when the producer
                // ends (input shorter than the target, cancellation).
                val preRoll = if (preRollEnabled) com.brahmadeo.supertonic.tts.utils.PreRollGate.forChannel(
                    PlaybackPrefs.preRollSentences, rate * trackChannels) else null
                val headphone = if (trackChannels == 2 && com.brahmadeo.supertonic.tts.spatial.HeadphoneScene.enabled(this@PlaybackService))
                    com.brahmadeo.supertonic.tts.spatial.HeadphoneScene.shared(this@PlaybackService, rate, "player") else null
                val listener = streamingListener(channel, preRoll, headphone)
                suspend fun queue(packet: AudioPacket) { preRoll?.queued(packet.bytes.size); channel.send(packet) }

                var statePromotedToPlaying = false
                var sawAnyAudio = false

                // Consumer: drains the channel into AudioTrack. Runs in
                // parallel with the producer below; pause/cancel polling is
                // handled inside writeToTrackBlocking. When pre-roll is on,
                // it parks on preRollSignal until the producer has enough
                // audio queued, then calls audioTrack.play() and begins
                // streaming. This is the gate that lets the buffer fill up
                // without playback racing ahead and underrunning.
                val playerJob = launch(Dispatchers.IO) {
                    // Bump this thread's scheduling priority to AUDIO (-16
                    // nice). Android's audio framework gives such threads
                    // first-class treatment — they preempt regular user
                    // threads and even background GC where possible. Without
                    // this, the consumer competes with whatever else is on
                    // Dispatchers.IO and an unlucky scheduling slot can
                    // cause AudioTrack underrun (= clicking/skipping). Set
                    // once per playerJob; reverts when the coroutine exits.
                    try {
                        android.os.Process.setThreadPriority(
                            android.os.Process.THREAD_PRIORITY_AUDIO
                        )
                    } catch (_: Throwable) {
                        // Some OEMs deny the priority change; harmless.
                    }
                    if (preRoll != null) {
                        preRoll.await()
                        if (SupertonicTTS.isCancelled() || !isActive) return@launch
                        try {
                            if (audioTrack?.state == AudioTrack.STATE_INITIALIZED &&
                                audioTrack?.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                audioTrack?.play()
                            }
                        } catch (e: IllegalStateException) {
                            Log.e(TAG, "AudioTrack.play() failed (post pre-roll)", e)
                        }
                    }
                    for (packet in channel) {
                        if (!isActive || SupertonicTTS.isCancelled()) break
                        while (!isPlaying && isActive && !SupertonicTTS.isCancelled()) delay(50)
                        if (!isActive || SupertonicTTS.isCancelled()) break
                        packet.item?.let { item -> withContext(Dispatchers.Main) {
                            if (activeReadingItem !== item) {
                                val memory = com.brahmadeo.supertonic.tts.utils.ReadingMemory
                                memory.text = item.text; memory.voicePath = item.style; memory.lang = item.lang
                                memory.speed = item.speed; memory.steps = item.steps; memory.voiceTest = item.voiceTest
                                if(voiceTestPlayback != item.voiceTest) {
                                    voiceTestPlayback = item.voiceTest
                                    com.brahmadeo.supertonic.tts.music.BackgroundMusic.app(this@PlaybackService,isPlaying && statePromotedToPlaying,item.voiceTest)
                                }
                            }
                            activeReadingItem = item; currentSentenceIndex = packet.index
                            persistIndex()
                            notifyListenerProgress(packet.index, item.chunks.sentences.size)
                        } }
                        if (packet.bytes.isNotEmpty()) writeToTrackBlocking(packet.bytes)
                    }
                }

                // Queue continuation: when the current text is fully
                // synthesized, pull the next queue item and keep producing
                // into the same channel/AudioTrack instead of recursing into
                // synthesizeAndPlay after the audio drained. The next item's
                // first sentence is synthesized while the current item's tail
                // is still playing, so the audible gap between queue items
                // shrinks from "drain + first-sentence synthesis" to a fixed
                // paragraph-sized breath.
                var curText = text
                var curLang = effectiveLang
                var curStyle = stylePath
                var curSpeed = speed
                var curSteps = steps
                var curStart = startIndex
                var curVoiceTest = voiceTest
                var producedSentences = 0
                var lastTotal = 0
                try {
                    itemLoop@ while (true) {
                        val chunks = com.brahmadeo.supertonic.tts.utils.ReadingTextChunks.split(
                            curText, curLang, preservePunctuation = com.brahmadeo.supertonic.tts.utils.AssetManager.isRussianModel(this@PlaybackService)
                        )
                        val sentences = chunks.sentences
                        val readingItem = ReadingItem(curText, curLang, curStyle, curSpeed, curSteps, chunks, curVoiceTest)
                        val totalSentences = sentences.size
                        lastTotal = totalSentences
                        val validStartIndex = if (curStart in 0 until totalSentences) curStart else 0
                        val llmIds = mutableMapOf<Int, Long?>()
                        var prefetchedUntil = validStartIndex

                        // Re-arm the wakelock per item: it's acquired with a
                        // 10-minute timeout, which a long queue can outlive.
                        wakeLock?.acquire(10 * 60 * 1000L)

                        for (index in validStartIndex until totalSentences) {
                            if (SupertonicTTS.isCancelled() || !isActive) break@itemLoop

                            val end = com.brahmadeo.supertonic.tts.llm.LlmLookahead.end(sentences, index,
                                com.brahmadeo.supertonic.tts.llm.LlmSettings.aheadChars(this@PlaybackService))
                            if (end > prefetchedUntil) {
                                val ids = com.brahmadeo.supertonic.tts.llm.LlmPreparation.prefetch(this@PlaybackService,
                                    sentences.subList(prefetchedUntil, end))
                                ids.forEachIndexed { offset, id -> llmIds[prefetchedUntil + offset] = id }
                                prefetchedUntil = end
                            }

                            // Honour pause without consuming CPU. Producer can pause
                            // even though consumer is still draining the buffer —
                            // the buffer fills up, sends block, all clean.
                            while (!isPlaying && isSynthesizing && isActive) {
                                delay(100)
                            }
                            if (SupertonicTTS.isCancelled() || !isActive || !isSynthesizing) break@itemLoop

                            queue(AudioPacket(ByteArray(0), index, readingItem))

                            val preparation = com.brahmadeo.supertonic.tts.llm.LlmPreparation.prepareResult(this@PlaybackService, sentences[index], llmIds.remove(index))
                            val preparedSentence = preparation.text
                            val llmProcessed = !preparation.fallback
                            if (SupertonicTTS.isCancelled() || !isActive) break@itemLoop
                            val voiceParts = com.brahmadeo.supertonic.tts.llm.MultiVoiceSettings.routes(this@PlaybackService,
                                preparedSentence, preparation.voicePlan, curStyle, live = true, owner = "player")
                            var result: ByteArray? = null
                            var afterHeading = false
                            for ((part, partStyle, line, delivery, pan, stage, heading) in voiceParts) {
                                if (SupertonicTTS.isCancelled() || !isActive) break
                                if (afterHeading && !heading) {
                                    val ms = com.brahmadeo.supertonic.tts.llm.MultiVoiceSettings.headingPauseMs(this@PlaybackService)
                                    if (ms > 0) try { queue(AudioPacket(silenceBytes(ms))) } catch (_: Exception) { break }
                                }
                                afterHeading = heading
                                val normalizedText = textNormalizer.normalize(part, curLang, isAdvancedEnabled, skipStress=llmProcessed)

                                // All voices share one track and output renderer; cached PCM remains mono.
                                result = com.brahmadeo.supertonic.tts.llm.VoiceEffects.with(delivery, pan, stage) { SupertonicTTS.asDialogue(line) { SupertonicTTS.generateAudio(
                                    normalizedText, curLang, partStyle, curSpeed, 0.0f, curSteps,
                                    VOLUME_BOOST_FACTOR, listener, skipDictionary=llmProcessed
                                ) } }
                                if (result == null) break
                            }

                            if (result != null && result.isNotEmpty()) {
                                sawAnyAudio = true
                                producedSentences++
                                // Pre-roll: release the consumer once enough
                                // sentences are queued (shorter input is released
                                // in the finally below).
                                preRoll?.sentenceDone(producedSentences)
                                if (!statePromotedToPlaying) {
                                    statePromotedToPlaying = true
                                    withContext(Dispatchers.Main) {
                                        updatePlaybackState(PlaybackStateCompat.STATE_PLAYING)
                                        updateNotification(getString(R.string.notif_playing))
                                        notifyListenerState(true)
                                    }
                                }
                                // Inter-sentence breath. Suspending send — never
                                // blocks the inference thread itself, just makes
                                // the producer wait if the buffer is full.
                                if (index < totalSentences - 1) {
                                    try { queue(AudioPacket(silenceBytes(80))) } catch (_: Exception) { break@itemLoop }
                                }
                            } else if (SupertonicTTS.isCancelled()) {
                                break@itemLoop
                            }
                        }

                        if (SupertonicTTS.isCancelled() || !isActive || !isSynthesizing) break

                        var nextItem = QueueManager.next()
                        val continuationDeadline = android.os.SystemClock.elapsedRealtime() + 35_000
                        while (nextItem == null && com.brahmadeo.supertonic.tts.article.ArticleSession.pending &&
                            isActive && !SupertonicTTS.isCancelled() && android.os.SystemClock.elapsedRealtime() < continuationDeadline) {
                            delay(100)
                            nextItem = QueueManager.next()
                        }
                        if (nextItem == null) break
                        SupertonicTTS.reset()
                        try { queue(AudioPacket(silenceBytes(300))) } catch (_: Exception) { break }
                        curText = nextItem.text
                        curLang = autoDetectRussian(nextItem.text, nextItem.lang)
                        curStyle = nextItem.stylePath
                        curSpeed = nextItem.speed
                        curSteps = nextItem.steps
                        curStart = nextItem.startIndex
                        curVoiceTest = false
                    }
                    if (!SupertonicTTS.isCancelled()) headphone?.finish()?.takeIf { it.isNotEmpty() }?.let { queue(AudioPacket(it)) }
                    com.brahmadeo.supertonic.tts.spatial.HeadphoneScene.finished("player")
                } finally {
                    // Edge cases for the pre-roll gate:
                    //   - text was shorter than preRollSentences → consumer
                    //     would await forever for chunks that never come
                    //   - cancelled mid-pre-roll → consumer should unblock
                    //     and exit cleanly via the channel.close() below
                    preRoll?.open()
                    channel.close()
                    if (currentAudioChannel === channel) currentAudioChannel = null
                }

                // Consumer drains anything left in the buffer; then AudioTrack itself drains.
                playerJob.join()
                if (sawAnyAudio) drainAudioTrack()

                withContext(Dispatchers.Main) {
                    if (isSynthesizing && isActive) {
                        val wasCancelled = SupertonicTTS.isCancelled()
                        isSynthesizing = false
                        persistIndex()
                        if (!wasCancelled) {
                            notifyListenerProgress(lastTotal, lastTotal)
                        }
                        notifyListenerState(true)
                        if (!wasCancelled) {
                            SleepTimer.completedText()
                            stopPlayback()
                        }
                    }
                }
            }
            } finally {
                playbackMutex.unlock()
            }
        }
    }

    /**
     * Create the shared AudioTrack on first use, or recreate it only when the
     * sample-rate changes or the OS has invalidated it (UNINITIALIZED state).
     *
     * Crucially we do NOT release/recreate per sentence — the OEM stack on
     * Oppo/OnePlus needs ~500 ms per init, which is exactly the gap users hear
     * between paragraphs in the old design.
     */
    private fun ensureAudioTrack(rate: Int, channels: Int) {
        synchronized(this) {
            val existing = audioTrack
            val isHealthy = existing != null &&
                existing.state == AudioTrack.STATE_INITIALIZED &&
                lastTrackRate == rate && trackChannels == channels
            if (isHealthy) return

            try { existing?.release() } catch (_: Exception) {}

            val mask = if (channels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val minBuf = AudioTrack.getMinBufferSize(
                rate, mask, AudioFormat.ENCODING_PCM_16BIT
            )
            // Bigger buffer (~1 s at 44.1 kHz mono 16-bit ≈ 88 KB) — gives the
            // synthesiser plenty of slack to absorb RTF dips without underrun.
            val bufferBytes = (minBuf * 8).coerceAtLeast(minBuf)

            val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            if (Build.VERSION.SDK_INT >= 32 && channels == 2 && com.brahmadeo.supertonic.tts.spatial.HeadphoneScene.enabled(this))
                attrs.setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER).setIsContentSpatialized(true)
            val builder = AudioTrack.Builder()
                .setAudioAttributes(attrs.build())
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(mask)
                    .build())
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                builder.setContext(attributionContext)
            }

            try {
                audioTrack = builder.build()
                lastTrackRate = rate
                trackChannels = channels
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create AudioTrack", e)
                audioTrack = null
            }
        }
    }

    /**
     * Push PCM into the shared AudioTrack from any thread.
     *
     * Called from the playback consumer coroutine, which blocks here until the
     * AudioTrack has buffer space; the bounded channel then holds back inference.
     *
     * Cancel + pause are polled at the chunk granularity. Pause uses
     * Thread.sleep to keep this a plain blocking call.
     */
    private fun writeToTrackBlocking(data: ByteArray): Boolean {
        val t = audioTrack ?: return false
        if (t.state != AudioTrack.STATE_INITIALIZED) return false
        if (SupertonicTTS.isCancelled()) return false

        var offset = 0
        while (offset < data.size) {
            if (SupertonicTTS.isCancelled()) return false
            // Pause: hold inference thread (and therefore the JNI callback) until resumed.
            while (!isPlaying && !SupertonicTTS.isCancelled()) {
                try { Thread.sleep(50) } catch (_: InterruptedException) { return false }
            }
            if (SupertonicTTS.isCancelled()) return false

            val toWrite = (data.size - offset).coerceAtMost(AUDIO_WRITE_CHUNK_SIZE)
            val written = try {
                t.write(data, offset, toWrite, AudioTrack.WRITE_BLOCKING)
            } catch (e: Exception) {
                Log.e(TAG, "AudioTrack write exception", e)
                return false
            }
            if (written <= 0) {
                Log.w(TAG, "AudioTrack write returned $written, aborting chunk")
                return false
            }
            offset += written
        }
        return true
    }

    /**
     * Cyrillic-content override for the language code: if the text is
     * predominantly Russian letters, force the "ru" path so we get the
     * accent dictionary and number-to-words spellout even when the UI
     * picker is on something else.
     */
    private fun autoDetectRussian(text: String, declared: String): String {
        var cyrillic = 0
        var latin = 0
        for (ch in text) {
            when {
                ch in 'Ѐ'..'ӿ' -> cyrillic++
                ch in 'a'..'z' || ch in 'A'..'Z' -> latin++
            }
        }
        return if (cyrillic > latin && cyrillic >= 4) "ru" else declared
    }

    // Cache the (rate, durationMs) -> zeroed-buffer mapping. silenceBytes is
    // called between every pair of consecutive sentences with the same
    // (80 ms, sample rate) parameters, so without caching a fresh 7-15 KB
    // ByteArray was allocated per inter-sentence gap — multiple MB of GC
    // pressure on a long book.
    @Volatile private var cachedSilenceRate: Int = -1
    private var cachedSilenceChannels: Int = -1
    @Volatile private var cachedSilenceDurationMs: Int = -1
    @Volatile private var cachedSilenceBuffer: ByteArray? = null

    /**
     * Returns a zeroed PCM-16 mono buffer of the requested duration (in ms).
     *
     * The returned buffer is shared — callers must treat it as read-only.
     * AudioTrack.write() only reads from the input array, so handing the same
     * array to the channel repeatedly is safe.
     */
    private fun silenceBytes(durationMs: Int): ByteArray {
        val rate = lastTrackRate.takeIf { it > 0 } ?: SupertonicTTS.getAudioSampleRate()
        val existing = cachedSilenceBuffer
        if (existing != null && cachedSilenceRate == rate && cachedSilenceChannels == trackChannels && cachedSilenceDurationMs == durationMs) {
            return existing
        }
        val samples = (rate.toLong() * durationMs / 1000L).toInt().coerceAtLeast(0)
        val fresh = ByteArray(samples * 2 * trackChannels)
        cachedSilenceRate = rate
        cachedSilenceChannels = trackChannels
        cachedSilenceDurationMs = durationMs
        cachedSilenceBuffer = fresh
        return fresh
    }

    /**
     * Wait until the AudioTrack head has consumed the data we wrote — so we
     * don't transition to "stopped" while the speaker is still playing the
     * last syllable.
     */
    private suspend fun drainAudioTrack() {
        val t = audioTrack ?: return
        if (t.state != AudioTrack.STATE_INITIALIZED) return
        var lastHead = -1
        var stableTicks = 0
        // Stable means "head hasn't moved for ~150ms" — playback caught up.
        while (currentCoroutineContext().isActive && isSynthesizing) {
            if (SupertonicTTS.isCancelled()) return
            if (!isPlaying) {
                stableTicks = 0
                delay(50)
                continue
            }
            val head = try { t.playbackHeadPosition } catch (_: Exception) { return }
            if (head == lastHead) {
                stableTicks++
                if (stableTicks >= 3) return
            } else {
                stableTicks = 0
                lastHead = head
            }
            delay(50)
        }
    }

    // Reading position lives in RAM (ReadingMemory), never in flash-backed preferences.
    private fun persistIndex() {
        if (activeReadingItem != null) com.brahmadeo.supertonic.tts.utils.ReadingMemory.index = currentSentenceIndex
    }

    override fun onProgress(sessionId: Long, current: Int, total: Int) {}
    override fun onAudioChunk(sessionId: Long, data: ByteArray) {}

    fun play() {
        if (CallInterruption.active()) return
        SleepTimer.manualResume()
        resumeOnFocusGain = false
        // The reusable AudioTrack survives stops; its presence does not mean
        // there is still a paused job to resume.
        if (!isSynthesizing) return
        if (!isPlaying) {
            if (requestAudioFocus()) {
                isPlaying = true
                wakeLock?.acquire(10 * 60 * 1000L)
                try {
                    if (audioTrack?.state == AudioTrack.STATE_INITIALIZED) {
                        audioTrack?.setVolume(1.0f)
                        audioTrack?.play()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error playing audio track", e)
                }
                notifyListenerState(true)
                updatePlaybackState(PlaybackStateCompat.STATE_PLAYING)
                startForegroundService(getString(R.string.notif_playing), true)
            }
        }
    }

    private fun skipParagraph(direction: Int) {
        val item = activeReadingItem ?: return
        synthesizeAndPlay(item.text, item.lang, item.style, item.speed, item.steps,
            item.chunks.moveParagraph(currentSentenceIndex, direction), item.voiceTest)
    }

    fun pause() {
        com.brahmadeo.supertonic.tts.llm.LlmPreparation.pauseApp()
        resumeOnFocusGain = false
        if (isPlaying) {
            isPlaying = false
            try {
                if (audioTrack?.state == AudioTrack.STATE_INITIALIZED) {
                    audioTrack?.pause()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error pausing audio track", e)
            }
            notifyListenerState(false)
            updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
            updateNotification(getString(R.string.notif_paused))
            persistIndex()
            // Paused work only polls the play flag; do not keep the CPU awake for up to 10 min.
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
    }

    fun stopPlayback(removeNotification: Boolean = true) {
        com.brahmadeo.supertonic.tts.music.BackgroundMusic.app(this,false)
        synchronized(this) {
            isPlaying = false
            try {
                if (audioTrack?.state == AudioTrack.STATE_INITIALIZED) {
                    audioTrack?.pause()
                    audioTrack?.flush()
                }
            } catch (_: Exception) { }
            // Deliberately keep the AudioTrack instance alive across stops so
            // the next synthesizeAndPlay reuses it without the ~500 ms re-init
            // delay observed on Oppo/OnePlus OEM ROMs. The track is released
            // only in onDestroy().
        }
        resumeOnFocusGain = false
        notifyListenerState(false)
        abandonAudioFocus()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        if (removeNotification) {
            notifyListenerPlaybackStopped()
            updatePlaybackState(PlaybackStateCompat.STATE_STOPPED)
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
    }

    fun stopServicePlayback() {
        if (com.brahmadeo.supertonic.tts.article.ArticleSession.pending) {
            com.brahmadeo.supertonic.tts.article.ArticleSession.cancel(); QueueManager.clear()
        }
        isPlaying = false
        persistIndex()
        com.brahmadeo.supertonic.tts.music.BackgroundMusic.app(this,false)
        com.brahmadeo.supertonic.tts.llm.LlmPreparation.cancelApp()
        try {
            if (audioTrack?.state == AudioTrack.STATE_INITIALIZED) {
                audioTrack?.pause()
            }
        } catch (_: Exception) {}

        serviceScope.launch {
            playbackMutex.lock()
            try {
                SupertonicTTS.setCancelled(true)
                isSynthesizing = false
                cancelSynthesis()
                stopPlayback()
            } finally {
                playbackMutex.unlock()
            }
        }
    }

    private fun notifyListenerState(playing: Boolean) {
        Companion.playing = playing
        val n = listeners.beginBroadcast()
        for (i in 0 until n) {
            try {
                listeners.getBroadcastItem(i).onStateChanged(playing, audioTrack != null || isSynthesizing, isSynthesizing)
            } catch (_: RemoteException) {}
        }
        listeners.finishBroadcast()
    }

    private fun notifyListenerProgress(current: Int, total: Int) {
        val n = listeners.beginBroadcast()
        for (i in 0 until n) {
            try {
                listeners.getBroadcastItem(i).onProgress(current, total, activeReadingItem?.contentId.orEmpty())
            } catch (_: RemoteException) {}
        }
        listeners.finishBroadcast()
    }

    private fun notifyListenerPlaybackStopped() {
        val n = listeners.beginBroadcast()
        for (i in 0 until n) {
            try {
                listeners.getBroadcastItem(i).onPlaybackStopped()
            } catch (_: RemoteException) {}
        }
        listeners.finishBroadcast()
    }

    private fun requestAudioFocus(): Boolean {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(this)
                .build()
            return audioManager.requestAudioFocus(focusRequest!!) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            return audioManager.requestAudioFocus(this, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }
    
    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(this)
        }
    }

    override fun onAudioFocusChange(focusChange: Int) {
        if (CallInterruption.active()) { pause(); return }
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> stopServicePlayback()
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (isPlaying) {
                    resumeOnFocusGain = true
                    isPlaying = false
                    try {
                        if (audioTrack?.state == AudioTrack.STATE_INITIALIZED) {
                            audioTrack?.pause()
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error pausing on focus loss", e)
                    }
                    notifyListenerState(false)
                    updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
                    if (wakeLock?.isHeld == true) wakeLock?.release()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                try {
                    audioTrack?.setVolume(0.2f)
                } catch (_: Exception) {}
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                try {
                    audioTrack?.setVolume(1.0f)
                } catch (_: Exception) {}
                if (resumeOnFocusGain) play()
            }
        }
    }

    private fun updatePlaybackState(state: Int) {
        com.brahmadeo.supertonic.tts.music.BackgroundMusic.app(this,
            state==PlaybackStateCompat.STATE_PLAYING && isPlaying,voiceTestPlayback)
        if (state == PlaybackStateCompat.STATE_STOPPED || state == PlaybackStateCompat.STATE_NONE) {
            // Android can select an INACTIVE session belonging to the last
            // audio UID (the TTS engine). Release it so Moon receives buttons.
            mediaSession?.release()
            mediaSession = null
            return
        }
        val session = mediaSession ?: MediaSessionCompat(attributionContext,"SupertonicMediaSession").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() { this@PlaybackService.play() }
                override fun onPause() { this@PlaybackService.pause() }
                override fun onStop() { this@PlaybackService.stopServicePlayback() }
            })
        }.also { mediaSession=it }
        session.isActive = true
        val playbackState = PlaybackStateCompat.Builder()
            .setActions(PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_STOP)
            .setState(state, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN,
                if (state == PlaybackStateCompat.STATE_PLAYING) 1.0f else 0.0f)
            .build()
        session.setPlaybackState(playbackState)
    }

    private fun startForegroundService(status: String, showControls: Boolean) {
        val notification = buildNotification(status, showControls)
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
    }

    private fun updateNotification(status: String) {
        val notificationManager = attributionContext.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(NOTIFICATION_ID, buildNotification(status, true))
    }

    private fun buildNotification(status: String, showControls: Boolean): android.app.Notification {
        val activityIntent = Intent(this, com.brahmadeo.supertonic.tts.PlaybackActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("is_resume", true)
        }
        val pendingIntent = PendingIntent.getActivity(this, 0, activityIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(status)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pendingIntent)
            .setOngoing(true).setOnlyAlertOnce(true).setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setStyle(androidx.media.app.NotificationCompat.MediaStyle().also { style ->
                mediaSession?.let { style.setMediaSession(it.sessionToken) }
                style.setShowActionsInCompactView(0)
            })

        if (showControls) {
            if (isPlaying) {
                builder.addAction(android.R.drawable.ic_media_pause, getString(R.string.notif_paused),
                    playbackCommand("PAUSE_PLAYBACK", 1))
            } else {
                builder.addAction(android.R.drawable.ic_media_play, getString(R.string.yes), // No play string in resources, reusing yes for now or just generic
                    playbackCommand("PLAY_PLAYBACK", 2))
            }
        } else {
             builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.cancel),
                playbackCommand("STOP_PLAYBACK", 3))
        }
        builder.addAction(android.R.drawable.ic_menu_recent_history, "Таймер сна", SleepTimer.settingsIntent(this))
        builder.addAction(android.R.drawable.ic_menu_edit, "Текст / ссылка", ReadingControls.panel(this))
        return builder.build()
    }

    private fun playbackCommand(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(this, requestCode,
            Intent(this, PlaybackService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = attributionContext.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            ReadingNotificationChannels.create(manager, CHANNEL_ID, "supertonic_playback", "Чтение MyTTS")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        CallInterruption.unregister(this)
        ReadingControls.unregister(this)
        com.brahmadeo.supertonic.tts.music.BackgroundMusic.app(this,false)
        mediaSession?.release()
        try {
            audioTrack?.release()
        } catch (_: Exception) {}
        // Wake a synthesis callback parked on a full channel; the cancelled scope ends the job.
        currentAudioChannel?.cancel()
        serviceScope.cancel()
        if (wakeLock?.isHeld == true) runCatching { wakeLock?.release() }
        abandonAudioFocus()
    }
}
