package com.brahmadeo.supertonic.tts.cards

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.brahmadeo.supertonic.tts.foreign.ForeignTts
import com.brahmadeo.supertonic.tts.foreign.OwnVoices
import com.brahmadeo.supertonic.tts.utils.StreamingPcmResampler
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/** Нерусский текст без Fish Audio: движок речи телефона (обычно Google) пишет каждый абзац в файл, вслух ничего не звучит. */
internal class SystemReader(private val ctx: Context, private val language: String, private val cancelled: () -> Boolean) : CardReader {
    override val sample = false
    /** Скачанный голос Skaz этого языка: выбранный в «Мультиязычной озвучке», иначе любой скачанный. */
    private val own = (listOf(ForeignTts.languages(ctx).firstOrNull { it.language == language }?.engine.orEmpty()).filter { it.startsWith(OwnVoices.PREFIX) && OwnVoices.ready(ctx, it) && OwnVoices.speaks(ctx, it, language) } + OwnVoices.installed(ctx, language)).firstOrNull()
    override val stage = if (own != null) "Читаю голосом Skaz" else "Читаю голосом телефона"
    private var paragraphs = emptyList<String>()
    private val phone = lazy { connect() }
    private val tts get() = phone.value
    init { if (own == null) phone.value }

    private fun connect(): TextToSpeech {
        val chosen = ForeignTts.languages(ctx).firstOrNull { it.language == language }?.engine.orEmpty()
        val engines = (listOf(chosen) + ForeignTts.engines(ctx).sortedByDescending { it.system }.map { it.id }).filter { it.isNotEmpty() && !it.startsWith(OwnVoices.PREFIX) }.distinct()
        for (engine in engines) {
            if (cancelled()) throw InterruptedException("cancelled")
            val ready = CompletableFuture<Int>()
            val t = TextToSpeech(ctx, { ready.complete(it) }, engine)
            val ok = runCatching { ready.get(10, TimeUnit.SECONDS) == TextToSpeech.SUCCESS && t.setLanguage(Locale.forLanguageTag(language)) >= TextToSpeech.LANG_AVAILABLE }.getOrDefault(false)
            if (ok) return t.apply { setSpeechRate(1f); setPitch(1f) }
            runCatching { t.shutdown() }
        }
        throw CardProblem("На телефоне нет голоса, который читает на этом языке (${CardLanguage.names[language] ?: language}). Включите Fish Audio или скачайте язык в движке речи Android")
    }

    override fun open(paragraphs: List<String>, voiced: List<String>, pool: ExecutorService) { this.paragraphs = paragraphs }
    override fun next(i: Int) = CardText.paragraphs(paragraphs[i]).flatMap { FishText.sentences(it) }.map { CardReader.Piece(it, say(it)) }
    override fun notice() = emptyList<CardReader.Piece>()
    override fun close() { if (phone.isInitialized()) runCatching { tts.stop(); tts.shutdown() } }

    private fun say(text: String): ShortArray {
        if (cancelled()) throw InterruptedException("cancelled")
        if (own != null) return ForeignTts.synthesize(ctx, text, language, 1f, CardMixer.RATE, 1f, own)?.let(CardVoice::shorts) ?: throw CardProblem("Голос Skaz не смог прочитать фразу")
        val file = File.createTempFile("card", ".wav", ctx.cacheDir)
        try {
            val done = CompletableFuture<Boolean>()
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { if (id == file.name) done.complete(true) }
                @Deprecated("Deprecated in Java") override fun onError(id: String?) { if (id == file.name) done.complete(false) }
                override fun onError(id: String?, code: Int) { if (id == file.name) done.complete(false) }
            })
            check(tts.synthesizeToFile(text, Bundle(), file, file.name) == TextToSpeech.SUCCESS)
            val from = System.nanoTime()
            while (!done.isDone) {
                if (cancelled()) throw InterruptedException("cancelled")
                if (System.nanoTime() - from > 60e9) break
                Thread.sleep(50)
            }
            if (!done.getNow(false)) throw CardProblem("Голос телефона не смог прочитать фразу")
            return wav(file.readBytes())
        } finally { file.delete() }
    }

    private fun wav(b: ByteArray): ShortArray {
        val h = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        var at = 12; var rate = 0; var channels = 1
        while (at + 8 <= b.size) {
            val id = String(b, at, 4, Charsets.ISO_8859_1); val size = h.getInt(at + 4)
            if (id == "fmt ") { check(h.getShort(at + 8).toInt() == 1 && h.getShort(at + 22).toInt() == 16) { "PCM16" }; channels = h.getShort(at + 10).toInt(); rate = h.getInt(at + 12) }
            if (id == "data") {
                val end = if (size <= 0 || at + 8 + size > b.size) b.size else at + 8 + size
                val all = CardVoice.shorts(b.copyOfRange(at + 8, end - (end - at) % 2))
                val mono = if (channels == 1) all else ShortArray(all.size / channels) { all[it * channels] }
                if (rate == CardMixer.RATE) return mono
                val bytes = ByteArray(mono.size * 2) { val v = mono[it shr 1].toInt(); (if (it and 1 == 0) v else v shr 8).toByte() }
                return StreamingPcmResampler(rate, CardMixer.RATE).let { CardVoice.shorts(it.feed(bytes) + it.finish()) }
            }
            at += 8 + size + (size and 1)
        }
        throw CardProblem("Голос телефона не смог прочитать фразу")
    }
}
