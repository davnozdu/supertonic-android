package com.brahmadeo.supertonic.tts

/** Нужен только для того, чтобы свои инструкции (PromptOverrides) читались в любом процессе:
 * в основном, в :gemma_npu и в службе озвучивания, без передачи Context через полкода. */
class MyTtsApp : android.app.Application() {
    override fun onCreate() {
        super.onCreate()
        // «Отладка»: each process copies its own log while the switch is on.
        runCatching { com.brahmadeo.supertonic.tts.utils.DebugLog.startIfEnabled(this) }
        com.brahmadeo.supertonic.tts.llm.PromptOverrides.attach(this)
        com.brahmadeo.supertonic.tts.llm.ChatGptPlan.attach(this)
        // The NPU cleaner runs in the main process only: the worker (:soundgen) and Gemma's process are meant to die
        // with their job, and closing models there would fight the job that owns them.
        val process = com.brahmadeo.supertonic.tts.utils.Npu.processName()
        if (process.isEmpty() || process == packageName) {
            isMainProcess = true
            com.brahmadeo.supertonic.tts.utils.NpuJanitor.start(
                this,
                release = { com.brahmadeo.supertonic.tts.SupertonicTTS.release() },
                idle = { com.brahmadeo.supertonic.tts.SupertonicTTS.idleMs() })
            // Progress of the sound generator, which now runs in ":soundgen", reaches the screens through broadcasts.
            com.brahmadeo.supertonic.tts.ambience.AmbienceGeneration.attach(this)
            com.brahmadeo.supertonic.tts.service.SleepTimer.initialize(this)
        }
    }

    private var isMainProcess = false

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!isMainProcess) return
        val pressure = com.brahmadeo.supertonic.tts.utils.MemoryPressure.of(level)
        if (pressure != com.brahmadeo.supertonic.tts.utils.MemoryPressure.NONE) {
            runCatching { com.brahmadeo.supertonic.tts.SupertonicTTS.releaseInactive() }
            runCatching { com.brahmadeo.supertonic.tts.local.LocalRussianStress.clearCache() }
            runCatching { com.brahmadeo.supertonic.tts.ruaccent.RuAccent2.clearCache() }
        }
        if (pressure == com.brahmadeo.supertonic.tts.utils.MemoryPressure.HEAVY) {
            runCatching { com.brahmadeo.supertonic.tts.books.BookLibrary.trimMemory() }
            runCatching { com.brahmadeo.supertonic.tts.SupertonicTTS.clearAudioCache() }
            runCatching { com.brahmadeo.supertonic.tts.local.LocalRussianStress.unload() }
            runCatching { com.brahmadeo.supertonic.tts.ruaccent.RuAccent2.unload() }
            runCatching { com.brahmadeo.supertonic.tts.llm.LlmProviders.unload() }
            if (com.brahmadeo.supertonic.tts.SupertonicTTS.idleMs() > 10_000L) {
                runCatching { com.brahmadeo.supertonic.tts.SupertonicTTS.release() }
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }
}
