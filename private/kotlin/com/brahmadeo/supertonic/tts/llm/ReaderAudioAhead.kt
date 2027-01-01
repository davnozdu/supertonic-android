package com.brahmadeo.supertonic.tts.llm

import android.content.Context
import android.os.Bundle
import com.brahmadeo.supertonic.tts.SupertonicTTS
import com.brahmadeo.supertonic.tts.utils.AssetManager
import com.brahmadeo.supertonic.tts.utils.TextNormalizer
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicLong

/** Pre-synthesize only requests really queued by a reader. Never acknowledge playback early. */
object ReaderAudioAhead {
    private val epoch = AtomicLong()
    // All Russian engines use the same rolling window; never silently discard queued work.
    private val worker=ThreadPoolExecutor(1,1,30,TimeUnit.SECONDS,ArrayBlockingQueue(256),
        { Thread(it,"ReaderAudioAhead").apply { isDaemon=true } },ThreadPoolExecutor.AbortPolicy())
    private val queuedChars=java.util.concurrent.atomic.AtomicInteger()
    private class AheadTask(val chars: Int,val work: () -> Unit): Runnable {
        private val released=java.util.concurrent.atomic.AtomicBoolean()
        fun release() { if(released.compareAndSet(false,true)) queuedChars.addAndGet(-chars) }
        override fun run() { try { work() } finally { release() } }
    }
    private val preparedTexts=PreparedSpeechHandoff(256)
    private val delivered=linkedSetOf<String>()
    private data class Snapshot(val text: String, val model: String, val voice: String, val rate: Float,
        val steps: Int, val generation: Long, val cacheGeneration: Long, val requestedVoice: String? = null,
        val singleVoice: Boolean = false)
    private val snapshots = linkedMapOf<String, Snapshot>()
    @Synchronized private fun isDelivered(owner: String) = owner in delivered
    @Synchronized private fun isCurrent(owner: String, snapshot: Snapshot) = snapshots[owner] === snapshot
    @Synchronized fun cancel() {
        epoch.incrementAndGet(); preparedTexts.clear(); delivered.clear(); snapshots.clear()
        val waiting=ArrayList<Runnable>();worker.queue.drainTo(waiting)
        waiting.forEach { (it as? AheadTask)?.release() }
    }
    @Synchronized internal fun takePrepared(text: String): PreparedSpeechText? {
        val queued = preparedTexts.takePrepared(text)
        val latest = LlmPreparation.takeForPlayback(text)
        val prepared = latest?.let { PreparedSpeechText(it.text, !it.fallback, it.voicePlan) } ?: queued
        if (latest == null && queued != null) LlmPreparation.consumed(text)
        val owner = SpeechTextTrace.fingerprint(text)
        snapshots.remove(owner)
        delivered.add(owner)
        while (delivered.size > 1024) delivered.remove(delivered.first())
        SupertonicTTS.releaseAheadCache(owner)
        return prepared
    }
    @Synchronized internal fun refreshPrepared(ctx: Context, source: String, result: LlmPreparation.Result) {
        val owner = SpeechTextTrace.fingerprint(source)
        val snapshot = snapshots[owner] ?: return
        if (isDelivered(owner) || snapshot.generation != epoch.get()) return
        val prepared = PreparedSpeechText(result.text, !result.fallback, result.voicePlan)
        if (!preparedTexts.replace(source, prepared)) return
        val refreshed = snapshot.copy()
        snapshots[owner] = refreshed
        SupertonicTTS.releaseAheadCache(owner)
        android.util.Log.i("ReaderAhead", "Upgraded unplayed roles source=$owner provider=${result.roleProvider}")
        queuedChars.addAndGet(source.length)
        val task = AheadTask(source.length) { synthesizeAhead(ctx.applicationContext, refreshed, prepared) }
        try { worker.execute(task) } catch (_: java.util.concurrent.RejectedExecutionException) { task.release() }
    }
    private fun synthesizeAhead(context: Context, snapshot: Snapshot, prepared: PreparedSpeechText) {
        val owner = SpeechTextTrace.fingerprint(snapshot.text)
        fun obsolete() = isDelivered(owner) || !isCurrent(owner, snapshot) || snapshot.generation != epoch.get() ||
            snapshot.cacheGeneration != com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache.generation ||
            snapshot.model != AssetManager.getModelType(context) || SupertonicTTS.isCancelled()
        try {
            val normalizer = TextNormalizer()
            val style = AssetManager.voiceFile(context, snapshot.voice).path
            val parts = if (snapshot.singleVoice) listOf(MultiVoiceSettings.Route(prepared.text, style, false)) else MultiVoiceSettings.routes(context, prepared.text, prepared.voicePlan, style)
            sentenceLoop@ for ((part, style, line, delivery, pan) in parts) for (sentence in normalizer.splitIntoSentences(part, "ru", preservePunctuation = true)) {
                if (obsolete()) break@sentenceLoop
                val waitFrom = android.os.SystemClock.elapsedRealtime()
                while (!SupertonicTTS.aheadCacheHasRoom()) {
                    // Nothing played for 5 min (the reader closed or paused): stop instead of waking every second.
                    if (obsolete() || android.os.SystemClock.elapsedRealtime() - waitFrom > 300_000) return
                    SupertonicTTS.awaitAheadRoom()
                }
                val normalized = normalizer.normalize(sentence, "ru", skipStress = prepared.llmProcessed)
                if (obsolete()) break@sentenceLoop
                // The same tempo as the live request (SupertonicTextToSpeechService): the rate is part of the cache key.
                val rate = (snapshot.rate * com.brahmadeo.supertonic.tts.service.SleepTimer.speedFactor()).coerceIn(.5f, 2.5f)
                val pcm = VoiceEffects.with(delivery, pan) { SupertonicTTS.asDialogue(line) { SupertonicTTS.generateAudio(normalized, "ru", style, rate, 0f, snapshot.steps, 2.5f,
                    preparationGeneration = snapshot.cacheGeneration, skipDictionary = prepared.llmProcessed, aheadOwner = owner) } }
                if (isDelivered(owner)) SupertonicTTS.releaseAheadCache(owner)
                if (pcm != null) com.brahmadeo.supertonic.tts.utils.DiagLog.i("ReaderAhead", "Prepared ahead PCM chars=${normalized.length} bytes=${pcm.size} ${SupertonicTTS.audioCacheStatus()}")
            }
        } catch (t: Exception) { android.util.Log.w("ReaderAhead", "Role refresh synthesis failed error=${t.javaClass.simpleName}; foreground remains available") }
    }
    @Synchronized fun submit(ctx: Context, text: String, params: Bundle?) {
        val prefs=ctx.getSharedPreferences("SupertonicPrefs",0)
        if (!prefs.getBoolean("reader_early_prepare",true) || !AssetManager.isRussianModel(ctx) || text.length > 6000 || text.none { it.isLetterOrDigit() }) return
        val packageNames=ctx.packageManager.getPackagesForUid(android.os.Binder.getCallingUid()).orEmpty()
        if (packageNames.any { it.contains("talkback") || it.contains("jieshuo") || it.contains("accessibility") }) return
        val owner = SpeechTextTrace.fingerprint(text)
        delivered.remove(owner)
        val voiceName=params?.getString("voiceName")
        val requestedVoice=voiceName?.substringAfter("-supertonic-","")?.takeIf { it.isNotEmpty() }?.plus(".json")
        // Same default as TextToSpeechService: without KEY_PARAM_RATE the framework uses the
        // system TTS rate, so a hard-coded 100 would make every prepared PCM a cache miss.
        val defaultRate=android.provider.Settings.Secure.getInt(ctx.contentResolver,android.provider.Settings.Secure.TTS_DEFAULT_RATE,100)
        val rate=(params?.takeIf { it.containsKey("rate") }?.getInt("rate",defaultRate) ?: defaultRate)/100f
        enqueue(ctx, text, requestedVoice, rate, com.brahmadeo.supertonic.tts.foreign.MultilingualVoice.single(voiceName))
    }
    /** A sentence a reader will send later, already prepared (KOReader: cut out of a paragraph its plugin sent ahead).
     * Its audio is made now with the voice and rate of the reader's own requests, into the RAM cache; when the sentence
     * comes, [takePrepared] gives the prepared text and the synthesis finds the audio ready — the reading also goes on
     * through a dropped connection while the buffer lasts. No LLM request here. */
    @Synchronized internal fun submitPrepared(ctx: Context, text: String, prepared: PreparedSpeechText, voiceName: String?, rate: Float) {
        if (!AssetManager.isRussianModel(ctx) || text.length > 6000 || text.isBlank()) return
        val owner = SpeechTextTrace.fingerprint(text)
        if (owner in snapshots && owner !in delivered) return
        delivered.remove(owner)
        val prefs = ctx.getSharedPreferences("SupertonicPrefs", 0)
        val requestedVoice = voiceName?.substringAfter("-supertonic-", "")?.takeIf { it.isNotEmpty() }?.plus(".json")
        val voice = requestedVoice ?: prefs.getString("selected_voice", "ru_f1.json")!!
        val snapshot = Snapshot(text, AssetManager.getModelType(ctx), voice, rate.coerceIn(.5f, 2.5f), prefs.getInt("diffusion_steps", 5),
            epoch.get(), com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache.generation, requestedVoice,
            com.brahmadeo.supertonic.tts.foreign.MultilingualVoice.single(voiceName))
        snapshots[owner] = snapshot
        while (snapshots.size > 256) snapshots.remove(snapshots.keys.first())
        preparedTexts.put(preparedTexts.token(), text, prepared.text, prepared.llmProcessed, prepared.voicePlan)
        if (queuedChars.get() + text.length > 192000) return
        queuedChars.addAndGet(text.length)
        val context = ctx.applicationContext
        val task = AheadTask(text.length) { synthesizeAhead(context, snapshot, prepared) }
        try { worker.execute(task) } catch (_: java.util.concurrent.RejectedExecutionException) { task.release() }
    }
    /** Sentences made ahead that will not be asked for any more (KOReader read past them or left the place): their
     * queued work is skipped and their audio stops counting against the ahead limit. Without this, audio of a page left
     * (or of a sentence its reader sent spelled a little differently) filled the 5 minutes ahead and nothing new was made. */
    @Synchronized internal fun drop(texts: Collection<String>) {
        for (text in texts) {
            val owner = SpeechTextTrace.fingerprint(text)
            if (snapshots.remove(owner) == null) continue
            preparedTexts.takePrepared(text)
            SupertonicTTS.releaseAheadCache(owner)
        }
    }
    /** Settings changed mid-reading: redo the reader's undelivered queue with the new settings
     * instead of dropping it (each paragraph would otherwise wait for the LLM deadline and
     * synthesize on demand until the reader queues new text). Call after LLM invalidation. */
    @Synchronized fun invalidate(ctx: Context) {
        val pending = snapshots.filterKeys { it !in delivered }.values.toList()
        cancel()
        if (pending.isEmpty() || !AssetManager.isRussianModel(ctx) ||
            !ctx.getSharedPreferences("SupertonicPrefs",0).getBoolean("reader_early_prepare",true)) return
        pending.forEach { enqueue(ctx, it.text, it.requestedVoice, it.rate, it.singleVoice) }
        android.util.Log.i("ReaderAhead", "Requeued undelivered texts=${pending.size} after settings change")
    }
    @Synchronized private fun enqueue(ctx: Context, text: String, requestedVoice: String?, rate: Float, singleVoice: Boolean = false) {
        val prefs=ctx.getSharedPreferences("SupertonicPrefs",0)
        val owner = SpeechTextTrace.fingerprint(text)
        val context=ctx.applicationContext;val generation=epoch.get();val model=AssetManager.getModelType(ctx)
        val textGeneration=preparedTexts.token()
        val cacheGeneration=com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache.generation
        val voice=requestedVoice ?: prefs.getString("selected_voice","ru_f1.json")!!
        val steps=prefs.getInt("diffusion_steps",5)
        val snapshot = Snapshot(text, model, voice, rate.coerceIn(.5f, 2.5f), steps, generation, cacheGeneration, requestedVoice, singleVoice)
        snapshots[owner] = snapshot
        while (snapshots.size > 256) snapshots.remove(snapshots.keys.first())
        android.util.Log.i("ReaderAhead","Queued early text chars=${text.length} model=$model")
        val prepare: () -> Unit = work@{
            try {
                if(isDelivered(owner) || !isCurrent(owner, snapshot) || generation!=epoch.get() || !AssetManager.isReady(context) || model!=AssetManager.getModelType(context)) return@work
                // Background work has the duration of earlier playback available;
                // the foreground's short startup deadline is inappropriate here.
                // The plugin sent whole paragraphs. Wait cooperatively for that single result, rather than
                // sending every queued sentence to the cloud too. A delivered/cancelled request never blocks
                // the next one for the remainder of a 30 s timeout.
                val from = android.os.SystemClock.elapsedRealtime()
                fun obsolete() = isDelivered(owner) || !isCurrent(owner, snapshot) || generation != epoch.get() ||
                    cacheGeneration != com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache.generation
                val paragraph = KoreaderAhead.awaitParagraph(text, 30_000L - (android.os.SystemClock.elapsedRealtime() - from)) { obsolete() }
                if (obsolete()) return@work
                val result = paragraph?.let { LlmPreparation.Result(it.text, "абзац", 0, !it.llmProcessed, voicePlan = it.voicePlan) }
                    ?: if (KoreaderAhead.hasParagraph(text)) LlmPreparation.Result(text, "словарь", 0, true)
                    else LlmPreparation.prepareResult(context,text,timeoutMs=30000,retainForPlayback=true,stillWanted = { !obsolete() })
                val prepared=result.text
                val llmProcessed=!result.fallback
                if(isDelivered(owner) || !isCurrent(owner, snapshot) || generation!=epoch.get() || model!=AssetManager.getModelType(context)) return@work
                preparedTexts.put(textGeneration,text,prepared,llmProcessed,result.voicePlan)
                synthesizeAhead(context, snapshot, PreparedSpeechText(prepared, llmProcessed, result.voicePlan))
            } catch(t: Throwable) { android.util.Log.w("ReaderAhead","Ahead preparation failed; normal synthesis remains available",t) }
        }
        if(queuedChars.get()+text.length>192000) {
            android.util.Log.w("ReaderAhead","Lookahead text budget reached; foreground synthesis will handle request")
            return
        }
        queuedChars.addAndGet(text.length)
        val task=AheadTask(text.length,prepare)
        try { worker.execute(task) } catch(_: java.util.concurrent.RejectedExecutionException) {
            task.release()
            android.util.Log.w("ReaderAhead","Lookahead queue full; foreground synthesis will handle request")
        }
    }
}
