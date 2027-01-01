package com.brahmadeo.supertonic.tts.cards

import android.content.Context
import com.brahmadeo.supertonic.tts.llm.LlmPreparation
import com.brahmadeo.supertonic.tts.llm.LlmProviders
import com.brahmadeo.supertonic.tts.llm.VoiceEffects
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

/** Кто читает открытку: голос Skaz или Fish Audio. Абзацы берут по порядку, подготовка идёт вперёд в [ExecutorService]. */
internal interface CardReader {
    class Piece(val text: String, val pcm: ShortArray)
    /** Голос сделан по записи человека: в конце об этом говорит [notice]. */
    val sample: Boolean
    val credit: String? get() = null
    val stage: String
    /** [voiced]: те же абзацы с указаниями интонации. */
    fun open(paragraphs: List<String>, voiced: List<String>, pool: ExecutorService)
    fun next(i: Int): List<Piece>
    fun notice(): List<Piece>
    fun close() {}
    companion object {
        const val AHEAD = 5
        const val NOTICE = "Запись прочитана голосом, который создала программа."
        val NOTICES = mapOf("uk" to "Запис прочитано голосом, який створила програма.", "en" to "This recording was read by a computer-generated voice.",
            "de" to "Diese Aufnahme wurde von einer computergenerierten Stimme gelesen.", "nl" to "Deze opname is voorgelezen door een computergegenereerde stem.",
            "fr" to "Cet enregistrement a été lu par une voix générée par ordinateur.", "es" to "Esta grabación ha sido leída por una voz generada por ordenador.",
            "it" to "Questa registrazione è stata letta da una voce generata al computer.", "pl" to "Nagranie przeczytał głos wygenerowany przez komputer.",
            "cs" to "Nahrávku přečetl hlas vytvořený počítačem.", "tr" to "Bu kayıt bilgisayar tarafından üretilen bir sesle okundu.",
            "pt" to "Esta gravação foi lida por uma voz gerada por computador.")
    }
}

/** Несколько голосов: у каждого свой читатель и свои абзацы. [cast] — кто читает абзац с этим номером. */
internal class CastReader(private val cast: List<CardReader>) : CardReader {
    private val readers = cast.distinct()
    private val place = cast.indices.map { i -> (0 until i).count { cast[it] === cast[i] } }
    override val sample get() = readers.any { it.sample }
    override val credit get() = readers.firstNotNullOfOrNull { it.credit }
    override val stage get() = (readers.firstOrNull { it.credit != null } ?: readers[0]).stage
    override fun open(paragraphs: List<String>, voiced: List<String>, pool: ExecutorService) {
        for (r in readers) { val own = cast.indices.filter { cast[it] === r }; r.open(own.map(paragraphs::get), own.map(voiced::get), pool) }
    }
    override fun next(i: Int) = cast[i].next(place[i])
    override fun notice() = readers.first { it.sample }.notice()
    override fun close() = readers.forEach { it.close() }
}

internal class SkazReader(private val ctx: Context, request: CardRequest, private val cancelled: () -> Boolean) : CardReader {
    /** Сказку просто читаем: ударения ставят словари телефона, облако не тратим. */
    private val plain = request.kind == CardKind.TALE
    private val voice = CardVoice(ctx, request, cancelled)
    private val waiting = ArrayDeque<Future<LlmPreparation.Result>>()
    private lateinit var paragraphs: List<String>; private lateinit var pool: ExecutorService
    private var asked = 0; private var failed = 0
    override val sample get() = voice.sample
    override val stage = "Читаю и свожу звук"

    private lateinit var voiced: List<String>
    override fun open(paragraphs: List<String>, voiced: List<String>, pool: ExecutorService) { this.paragraphs = paragraphs; this.voiced = voiced; this.pool = pool }
    /** Голоса телефона не умеют интонаций, но темп и громкость меняют. */
    private fun delivery(i: Int) = when (CardTone.leading(voiced[i])) {
        null, CardTone.CALM, CardTone.PROUD, CardTone.WARM, CardTone.GRATEFUL, CardTone.MYSTERY -> VoiceEffects.Delivery.NORMAL
        CardTone.SOFT, CardTone.MOVED -> VoiceEffects.Delivery.QUIET
        CardTone.WHISPER -> VoiceEffects.Delivery.WHISPER; CardTone.LOUD -> VoiceEffects.Delivery.LOUD
        CardTone.SAD, CardTone.SIGH -> VoiceEffects.Delivery.SAD
        else -> VoiceEffects.Delivery.JOY
    }
    private fun ask() { while (asked < paragraphs.size && waiting.size < CardReader.AHEAD) { val p = paragraphs[asked++]; waiting += pool.submit(Callable { if (plain) said(p) else voice.prepare(p) }) } }

    override fun next(i: Int): List<CardReader.Piece> {
        ask()
        var ready = waiting.removeFirst().get()
        // Облако оступилось на одном абзаце: запись останется навсегда, стоит спросить ещё раз. Не отвечает подряд — не ждём.
        if (!plain && ready.fallback && LlmPreparation.enabled(ctx) && failed < 2 && !cancelled()) ready = voice.prepare(paragraphs[i])
        failed = if (ready.fallback) failed + 1 else 0
        ask()
        return voice.speak(paragraphs[i], ready, delivery(i))
    }
    private fun said(text: String) = LlmPreparation.Result(text, "автономно", 0, true)
    override fun notice() = voice.speak(CardReader.NOTICE, said(CardReader.NOTICE))
}

/** Облачный голос. Числа и ударения сервис ставит сам; роли не нужны, голос один. */
internal class FishReader(ctx: Context, private val voice: FishAudio.Voice, private val language: String, private val stop: LlmProviders.CloudCancellation,
                          /** Интонация абзаца, у которого своей нет. */ private val mood: String = "") : CardReader {
    private val key = FishAudio.key(ctx); private val model = FishAudio.model(ctx)
    private lateinit var texts: List<String>; private lateinit var pool: ExecutorService
    private lateinit var groups: List<IntRange>
    private val waiting = ArrayDeque<Future<List<List<CardReader.Piece>>>>()
    private val ready = ArrayDeque<List<CardReader.Piece>>()
    private var asked = 0
    override val sample get() = voice.own
    override val credit = "Голос: Fish Audio, https://fish.audio"
    override val stage = if (model == FishAudio.Model.BEST) "Жду голос S3 Pro (бесплатная очередь)" else "Читаю голосом Fish Audio"

    override fun open(paragraphs: List<String>, voiced: List<String>, pool: ExecutorService) {
        // Фраза о голосе идёт последним абзацем: отдельный запрос ждал бы очереди ещё раз.
        texts = (voiced.map { if (mood.isEmpty() || it.startsWith("[")) it else "[$mood] $it" } + listOfNotNull(CardReader.NOTICES[language].takeIf { sample } ?: CardReader.NOTICE.takeIf { sample })).map(FishText::clean)
        this.pool = pool; groups = FishText.groups(texts, if (model == FishAudio.Model.BEST) 400 else 900); ask()
    }
    // Бесплатная S3 Pro держит в очереди ~75 секунд каждый кусок текста, но пять запросов ждут одновременно: мелкие куски готовы раньше.
    private fun ask() { while (asked < groups.size && waiting.size < CardReader.AHEAD) { val g = texts.slice(groups[asked++]); waiting += pool.submit(Callable { group(g) }) } }

    override fun next(i: Int): List<CardReader.Piece> {
        if (ready.isEmpty()) {
            ready += try { waiting.removeFirst().get() } catch (e: ExecutionException) { throw e.cause ?: e }
            ask()
        }
        return ready.removeFirst()
    }
    override fun notice() = next(texts.lastIndex)

    private fun group(texts: List<String>): List<List<CardReader.Piece>> {
        val sentences = texts.map(FishText::sentences)
        val said = request(texts.joinToString("\n"))
        val cuts = FishText.cuts(sentences.flatten(), said.words)
        if (cuts == null) return if (texts.size > 1) texts.map { group(listOf(it))[0] } else listOf(listOf(CardReader.Piece(FishText.plain(texts[0]), CardVoice.shorts(said.pcm))))
        val pcm = CardVoice.shorts(said.pcm)
        val edges = listOf(0) + cuts.map { (it * CardMixer.RATE).toInt().coerceIn(0, pcm.size) } + pcm.size
        var n = 0
        return sentences.map { s -> s.map { CardReader.Piece(FishText.plain(it), pcm.copyOfRange(edges[n], edges[n + 1])).also { n++ } } }
    }

    private fun request(text: String): FishAudio.Speech {
        for (wait in longArrayOf(3_000, 8_000, 20_000, 0)) {
            stop.check()
            val problem = try { return FishAudio.speak(key, model, voice.id, language, text, stop) } catch (e: FishAudio.Problem) { e }
                catch (e: IOException) { stop.check(); FishAudio.Problem("Нет связи с Fish Audio", true) }
            android.util.Log.w("Cards", "fish: ${problem.message}")
            if (!problem.retry || wait == 0L) throw problem
            Thread.sleep(wait)
        }
        error("unreachable")
    }
}
