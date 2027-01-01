package com.brahmadeo.supertonic.tts.books.smart

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The KOReader plugin's view of a retelling, without opening Skaz screens: ContentResolver.call(«state») gives what is
 * made and read now, and «pause» / «resume» / «stop» / «replay» control the speech. The plugin asks only while its
 * retelling window is open. A retelling is started by [SmartBookCommandActivity] (a foreground service needs it). */
class SmartBookProvider : ContentProvider() {
    private val main = Handler(Looper.getMainLooper())
    /** One at a time, in the order KOReader sent them. */
    private val background = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "SmartBookProvider").apply { isDaemon = true } }

    private val koreaderUid = java.util.concurrent.ConcurrentHashMap<Int, Boolean>()

    private fun isAllowedCaller(ctx: android.content.Context, uid: Int): Boolean {
        if (uid == android.os.Process.myUid()) return true
        return koreaderUid.getOrPut(uid) {
            ctx.packageManager.getPackagesForUid(uid).orEmpty().any { it in ALLOWED_PACKAGES || it == ctx.packageName }
        }
    }

    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        val uid = android.os.Binder.getCallingUid()
        if (method == "narrator") return if (raya(ctx, uid)) narrator(ctx, arg.orEmpty()) else null
        if (!isAllowedCaller(ctx, uid)) return null
        return when (method) {
            "state" -> {
                val s = SmartRecap.state.value
                val text = s.result ?: s.partial.takeUnless { it.trimStart().startsWith("{") }.orEmpty()
                Bundle().apply {
                    putString("title", s.kind?.title.orEmpty())
                    putString("book", s.book)
                    putString("stage", if (s.running) s.stage + (if (s.total > 0) " · ${s.done}/${s.total}" else "") else "")
                    putString("text", SmartPrompts.display(text))
                    putString("error", s.error.orEmpty())
                    putInt("running", if (s.running) 1 else 0)
                    putInt("speaking", if (SmartSpeech.speaking.value) 1 else 0)
                    putInt("paused", if (SmartSpeech.paused) 1 else 0)
                    putInt("questions", if (SmartRecap.questions(ctx)) 1 else 0)
                }
            }
            // The pages KOReader is about to read aloud: prepared by the LLM ahead (KoreaderAhead).
            // arg: JSON {"text": the text from the place on, "sentences": [the exact sentences it will send]}.
            // Only KOReader: the text goes to the user's cloud LLM, another app must not spend its quota. Queued in the
            // background, so a page turn in KOReader never waits for it.
            "prepare" -> {
                arg?.takeIf { it.isNotBlank() }?.let { raw ->
                    background.execute {
                        runCatching {
                            val o = org.json.JSONObject(raw)
                            val list = o.optJSONArray("sentences")
                            val sentences = if (list == null) emptyList() else (0 until list.length()).map { list.optString(it) }.filter { it.isNotBlank() }
                            com.brahmadeo.supertonic.tts.llm.KoreaderAhead.readerUid = uid
                            com.brahmadeo.supertonic.tts.llm.KoreaderAhead.prepare(ctx, o.optString("text").take(60_000), sentences.take(600))
                        }
                    }
                }
                Bundle()
            }
            // The sentence whose audio the reader has just started playing (file mode: it writes sentences ahead, and
            // its scene and its sound cues must wait for this moment, not for the request). arg: the sentence text.
            "paused" -> {
                com.brahmadeo.supertonic.tts.music.BackgroundMusic.readerPaused()
                com.brahmadeo.supertonic.tts.service.SleepTimer.noteReadingStopped()
                Bundle()
            }
            "playing" -> {
                com.brahmadeo.supertonic.tts.music.BackgroundMusic.playingNow(arg.orEmpty())
                com.brahmadeo.supertonic.tts.service.SleepTimer.noteReadingActivity(ctx)
                Bundle()
            }
            // Watch sleep / Smart Pause status as JSON for KOReader sleep recovery.
            // arg: "refresh" or JSON {"refresh":true,"from":ms,"to":ms}.
            "sleep_status" -> {
                var force = arg == "refresh"
                var fromMs = 0L
                var toMs = 0L
                if (arg != null && arg.trimStart().startsWith("{")) {
                    runCatching {
                        val o = org.json.JSONObject(arg)
                        force = o.optBoolean("refresh", false)
                        fromMs = o.optLong("from", 0L)
                        toMs = o.optLong("to", 0L)
                    }
                }
                Bundle().apply {
                    putString("json", SleepJournal.statusJson(ctx, forceWatchRefresh = force, trailFromMs = fromMs, trailToMs = toMs))
                }
            }
            // KOReader reports manual user interaction (start/resume/tap/page turn) to keep Smart Pause awake.
            "sleep_activity" -> {
                com.brahmadeo.supertonic.tts.service.SleepTimer.manualResume()
                com.brahmadeo.supertonic.tts.service.SleepTimer.noteUserInteraction(ctx)
                Bundle()
            }
            // Extend an active fade-out / timer from KOReader.
            "sleep_extend" -> {
                com.brahmadeo.supertonic.tts.service.SleepTimer.extendFromFade(ctx)
                Bundle()
            }
            // Mark a sleep session timestamp (ms) as handled so KOReader won't re-prompt for the same night.
            "sleep_ack" -> {
                arg?.toLongOrNull()?.let { SleepJournal.acknowledge(ctx, it) }
                Bundle()
            }
            // Where a tale or a book of «Рая» was left: kept here for every program of the bridge, and asked back at the next start.
            "reading_save", "reading" -> runCatching {
                val o = org.json.JSONObject(arg.orEmpty().ifBlank { "{}" })
                val found = if (method == "reading") com.brahmadeo.supertonic.tts.bridge.ReadingJournal.find(com.brahmadeo.supertonic.tts.bridge.ReadingJournal.all(ctx), o)
                    else com.brahmadeo.supertonic.tts.bridge.ReadingJournal.save(ctx, o, "org.koreader.launcher")?.also { com.brahmadeo.supertonic.tts.bridge.BridgeEvents.reading(ctx, it, "org.koreader.launcher") }
                Bundle().apply { putString("json", found?.toString().orEmpty()); putString("text", found?.optString("place").orEmpty()) }
            }.getOrNull()
            "pause", "resume", "stop", "replay" -> {
                onMain {
                    when (method) {
                        "pause" -> SmartSpeech.pause()
                        "resume" -> SmartSpeech.resume()
                        "stop" -> { SmartRecap.cancel(); SmartSpeech.stop() }
                        else -> SmartRecap.state.value.result?.let { SmartSpeech.speak(ctx, it) }
                    }
                }
                Bundle()
            }
            else -> null
        }
    }

    private fun raya(ctx: android.content.Context, uid: Int) = ctx.packageManager.getPackagesForUid(uid).orEmpty().any { it == RAYA }

    /** «Рая» hands a tale to KOReader: [arg] {"file": SHA-256 of the book's file, "voice": a voice name of this engine}.
     * The answer «voice» is what KOReader is to read with: «Skaz Мультиголос» when the book is prepared (its narrator is
     * then this voice, the characters keep their own), otherwise the voice itself. */
    private fun narrator(ctx: android.content.Context, arg: String): Bundle? = runCatching {
        val o = org.json.JSONObject(arg)
        val name = o.optString("voice")
        val book = com.brahmadeo.supertonic.tts.books.BookLibrary.byFile(ctx, o.optString("file"))
        val prepared = book != null && com.brahmadeo.supertonic.tts.llm.LlmSettings.multiVoiceEnabled(ctx) &&
            com.brahmadeo.supertonic.tts.books.BookVoices.narrate(ctx, book, name.substringAfter("-supertonic-"))
        Bundle().apply {
            putString("voice", if (prepared) com.brahmadeo.supertonic.tts.foreign.MultilingualVoice.NAME else name)
            putInt("prepared", if (prepared) 1 else 0)
        }
    }.getOrElse { android.util.Log.w("SmartBookProvider", "narrator: ${it.javaClass.simpleName}"); null }

    /** SmartSpeech lives on the main thread; the caller waits a moment so the next «state» already sees the change. */
    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
            return
        }
        val done = CountDownLatch(1)
        main.post { try { action() } finally { done.countDown() } }
        done.await(2, TimeUnit.SECONDS)
    }

    companion object {
        private const val RAYA = "com.davnozdu.openvision"
        internal val ALLOWED_PACKAGES = setOf(
            "org.koreader.launcher",
            "org.koreader.launcher.fdroid",
            "org.koreader.launcher.debug",
        )
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?) = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
