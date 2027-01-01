package com.brahmadeo.supertonic.tts.cards

import android.content.Context
import android.os.SystemClock
import com.brahmadeo.supertonic.tts.SupertonicTTS
import com.brahmadeo.supertonic.tts.books.BookVoiceCatalog
import com.brahmadeo.supertonic.tts.books.BookVoiceRef
import com.brahmadeo.supertonic.tts.llm.LlmPreparation
import com.brahmadeo.supertonic.tts.llm.MultiVoiceSettings
import com.brahmadeo.supertonic.tts.llm.VoiceEffects
import com.brahmadeo.supertonic.tts.utils.AssetManager
import com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache
import com.brahmadeo.supertonic.tts.utils.StreamingPcmResampler
import com.brahmadeo.supertonic.tts.utils.TextNormalizer

/** Голос открытки: та же подготовка текста, роли и движки, что при чтении, но без звука наружу. Живое чтение важнее:
 * синтез идёт как фоновый и пропускает читалку вперёд. */
internal class CardVoice(private val ctx: Context, request: CardRequest, private val cancelled: () -> Boolean) {
    private val roles = request.roles
    private val normalizer = TextNormalizer()
    private val steps = ctx.getSharedPreferences("SupertonicPrefs", 0).getInt("diffusion_steps", 5)
    private val name: String
    private val style: String
    init {
        val (n, s) = find(request.voice)
        name = n; style = s
    }
    /** Свои голоса называются «my_…»: сделаны по записи человека. */
    val sample get() = name.startsWith("my_")

    private fun find(wanted: String): Pair<String, String> {
        if (wanted.isEmpty() && !AssetManager.isReady(ctx)) throw CardProblem("Скачайте модель озвучки в Skaz")
        if (wanted.isEmpty()) {
            val voice = ctx.getSharedPreferences("SupertonicPrefs", 0).getString("selected_voice", "ru_f1.json")!!
            return voice.removeSuffix(".json") to AssetManager.voiceFile(ctx, voice).path
        }
        BookVoiceRef.parse(wanted)?.let { ref -> BookVoiceCatalog.file(ctx, wanted)?.let { return ref.voice to it.path } }
        // Голос из списка Android: сначала выбранная модель, потом остальные (свой голос работает только в Shtorm).
        val models = listOf(AssetManager.getModelType(ctx)) + BookVoiceRef.models.keys
        for (model in models.distinct()) if (BookVoiceCatalog.ready(ctx, model))
            BookVoiceCatalog.file(ctx, "$model::$wanted")?.let { return wanted to it.path }
        throw CardProblem("Голос не найден в Skaz: выберите другой")
    }

    /** Ударения, ё, числа, роли. Долго ждать можно: никто не слушает. */
    fun prepare(text: String): LlmPreparation.Result =
        LlmPreparation.prepareResult(ctx, text, timeoutMs = 60_000, roleWaitMs = if (roles) 20_000 else 0, stillWanted = { !cancelled() })

    fun speak(source: String, prepared: LlmPreparation.Result, delivery: VoiceEffects.Delivery = VoiceEffects.Delivery.NORMAL): List<CardReader.Piece> {
        val llm = !prepared.fallback
        val parts = if (roles) MultiVoiceSettings.routes(ctx, prepared.text, prepared.voicePlan, style, owner = "card")
            else listOf(MultiVoiceSettings.Route(prepared.text, style, false))
        val owner = "card-" + source.hashCode()
        val out = ArrayList<CardReader.Piece>()
        for (part in parts) for (sentence in normalizer.splitIntoSentences(part.text, "ru", preservePunctuation = true)) {
            val text = normalizer.normalize(sentence, "ru", skipStress = llm)
            if (text.none { it.isLetterOrDigit() }) continue
            out += CardReader.Piece(sentence, synthesize(text, if (part.delivery == VoiceEffects.Delivery.NORMAL) part.copy(delivery = delivery) else part, llm, owner))
        }
        return out
    }

    private fun synthesize(text: String, part: MultiVoiceSettings.Route, llm: Boolean, owner: String): ShortArray {
        var failures = 0
        while (true) {
            waitForEngine()
            val generation = SpeechPreparationCache.generation
            val rate = SupertonicTTS.getAudioSampleRate()
            val pcm = VoiceEffects.with(part.delivery, 0f) { SupertonicTTS.asDialogue(part.dialogue) {
                SupertonicTTS.generateAudio(text, "ru", part.style, 1f, 0f, steps, 2.5f, preparationGeneration = generation, skipDictionary = llm, aheadOwner = owner)
            } }
            SupertonicTTS.releaseAheadCache(owner)
            // Настройки или модель сменили посреди фразы: частота звука уже другая, фразу надо прочитать заново.
            val changed = generation != SpeechPreparationCache.generation || rate != SupertonicTTS.getAudioSampleRate()
            if (pcm != null && pcm.isNotEmpty() && !changed) return resample(pcm, rate)
            if (!changed && !SupertonicTTS.isCancelled() && ++failures >= 3) throw CardProblem("Голос не смог прочитать фразу")
            pause(500)
        }
    }

    /** «Стоп» в читалке останавливает общий движок, пока его снова не попросят. Ждём, когда там всё утихнет. */
    private fun waitForEngine() {
        val from = SystemClock.elapsedRealtime()
        while (SupertonicTTS.isCancelled()) {
            if (SystemClock.elapsedRealtime() - from > 3000 && SupertonicTTS.idleMs() > 3000) { SupertonicTTS.setCancelled(false); break }
            pause(200)
        }
        if (cancelled()) throw InterruptedException("cancelled")
    }

    private fun pause(ms: Long) { if (cancelled()) throw InterruptedException("cancelled"); Thread.sleep(ms) }

    private fun resample(pcm: ByteArray, rate: Int): ShortArray =
        if (rate == CardMixer.RATE) shorts(pcm) else StreamingPcmResampler(rate, CardMixer.RATE).let { shorts(it.feed(pcm) + it.finish()) }

    companion object {
        fun shorts(b: ByteArray) = ShortArray(b.size / 2) { ((b[it * 2].toInt() and 255) or (b[it * 2 + 1].toInt() shl 8)).toShort() }
    }
}
