package com.brahmadeo.supertonic.tts.cards

import android.content.Context
import android.util.Log
import com.brahmadeo.supertonic.tts.ambience.ClipLevel
import com.brahmadeo.supertonic.tts.ambience.Loudness
import com.brahmadeo.supertonic.tts.asr.GigaAm
import com.brahmadeo.supertonic.tts.llm.LlmProviders
import com.brahmadeo.supertonic.tts.utils.StreamingPcmResampler
import java.io.File

/** «Своя запись»: голос человека остаётся его голосом, Skaz чистит его и кладёт под него музыку, фон и звуки. У видео звук
 * не сдвигается ни на кадр: события ставятся в паузы, которые в нём уже есть. */
internal class CardTakeMaker(private val ctx: Context, private val card: Card, private val notes: MutableSet<String>, private val cloud: LlmProviders.CloudCancellation,
                             private val stopped: () -> Boolean, private val progress: (String, Int) -> Unit) {
    private val rate = CardMixer.RATE
    private fun check() { if (stopped()) throw InterruptedException("cancelled") }

    fun make(sounds: CardSounds): Card {
        val source = File(CardStore.dir(ctx, card.id), card.request.recording).takeIf { it.isFile } ?: throw CardProblem("Запись не найдена")
        // Видео сжимается, пока разбирается звук: на это уходит столько же времени.
        val over = java.util.concurrent.atomic.AtomicBoolean(); val percent = java.util.concurrent.atomic.AtomicInteger()
        val lost = java.util.concurrent.atomic.AtomicBoolean()
        val smaller = if (source.extension != "mp4") null else java.util.concurrent.FutureTask { 
            fun light(room: String) = CardVideo.light(ctx, source, card.request.retouch, room, { over.get() || stopped() }) { percent.set(it) }
            // Фон не вышел — ретушь ещё может выйти.
            light(card.request.backdrop) ?: if (card.request.backdrop.isNotEmpty()) { lost.set(true); light("") } else null
        }.also { Thread(it, "CardVideoLight").start() }
        try {
            val made = make(sounds, source) {
                while (smaller != null && !smaller.isDone) { check(); progress((if (card.request.backdrop.isNotEmpty()) "Меняю фон, " else if (card.request.retouch) "Ретуширую видео, " else "Уменьшаю видео, ") + "${percent.get()} %", 95); Thread.sleep(300) }
smaller?.get().also {
                    if (lost.get()) notes += "Заменить фон на этом телефоне не получилось: за вами осталось то, что снято"
                    if (it == null && smaller != null && card.request.retouch) notes += "Ретушь на этом телефоне не получилась: картинка осталась как снята"
                }
            }
            // Исходная копия больше не нужна: переделать открытку хватит и уменьшенной.
            val kept = smaller?.get()?.takeIf { it.isFile }?.renameTo(source) == true
            // Ретушь и фон уже в этой копии: при переделке второй раз они не накладываются.
            return if (kept) made.copy(request = made.request.copy(retouch = false, backdrop = "")) else made
        } finally { over.set(true); if (smaller != null) { runCatching { smaller.get()?.delete() } } }
    }

    private fun make(sounds: CardSounds, source: File, picture: () -> File?): Card {
        val request = card.request; val dir = CardStore.dir(ctx, card.id)
        progress("Слушаю запись", 5)
        val (info, raw) = load(source, stopped); check()
        val length = if (info.video) (info.seconds * rate).toInt() else raw.size
        val shift = if (info.video) (info.start * rate).toInt() else 0
        val x = if (shift == 0 && length == raw.size) raw else FloatArray(length) { raw.getOrElse(it - shift) { 0f } }
        val spans = CardTake.spans(x, rate)
        if (spans.isEmpty()) throw CardProblem("В записи не слышно голоса")
        progress("Разбираю слова", 20)
        val said = try { words(ctx, x, spans, stopped) } catch (e: InterruptedException) { throw e } catch (e: Exception) { check(); Log.w("Cards", "words: ${e.javaClass.simpleName}"); null }
        if (said == null) notes += if (GigaAm.ready(ctx)) "Слова распознать не удалось: добавлена только музыка" else "Слова не распознаны: скачайте распознавание речи в «Своей записи», и звуки встанут по смыслу"
        check(); progress("Подбираю музыку и звуки", 45)
        val spoken = spans.indices.filter { !said?.get(it).isNullOrBlank() }
        val lines = spoken.map { said!![it].replace('[', '(').replace(']', ')') }
        val text = lines.joinToString("\n")
        val marks = if (lines.isEmpty() && request.facts.isBlank()) null else CardMaker.mark(ctx, request.kind, text.ifEmpty { request.facts }, cloud, marked = lines.isEmpty() || !request.sounds, about = request.facts)
        check()
        if (marks == null && lines.isNotEmpty()) notes += "Облачная LLM не ответила: только музыка"
        val sad = marks?.solemn == true || marks == null && Regex(CardTheme.GRIEF).containsMatchIn((text + request.facts).lowercase())
        // Звуки стоят после фраз; до первой — только если перед ней есть место.
        val after = HashMap<Int, List<Cue>>(); var before = emptyList<Cue>()
        if (marks != null && lines.isNotEmpty() && request.sounds && !sad) for ((n, line) in CardMarks.lines(marks.text).withIndex()) {
            val span = spoken.getOrNull(n) ?: break; val s = CardScript.of(line); val end = s.paragraphs.size
            s.cues[0]?.let { if (n == 0) before = it else after[spoken[n - 1]] = (after[spoken[n - 1]].orEmpty() + it).distinct().take(4) }
            s.cues.filterKeys { it in 1..end }.toSortedMap().values.flatten().let { if (it.isNotEmpty()) after[span] = (after[span].orEmpty() + it).distinct().take(4) }
        }
        val music = request.musicHint.takeIf { it.isNotEmpty() }?.let { h -> (CardTheme.of(h) ?: CardTheme.described(h))?.key } ?: marks?.music?.ifEmpty { null } ?: if (sad) CardTheme.SAD.key else CardTheme.guess(text + " " + request.facts, request.kind).key
        val scene = CardDesign.Scene(0, marks?.place.orEmpty().ifEmpty { if (request.music || sad) "" else "quiet cozy room with crackling fireplace" }, music, marks?.mood?.ifEmpty { null } ?: "happy")
        val voice = CardTake.clean(x, rate, spans)
        val gain = level(voice, spans)
        progress("Готовлю звуки", 60)
        val track = if (request.music) sounds.music(scene) else emptyList()
        if (request.music && track.isEmpty()) notes += "Музыку скачать не удалось: нужен интернет"
        val bed = if (request.background) sounds.place(scene.place, lead = track.isEmpty()) else emptyList()
        val name = CardStore.fileName(request.title, info.video); val target = File(dir, name)
        val out = if (info.video) File(dir, "sound.m4a") else target
        val aac = CardAac(out)
        try {
            val start = FloatArray(rate * 3); var kept = 0
            val mixer = CardMixer { p -> var i = 0; while (i < p.size && kept < start.size) { start[kept++] = (p[i] + p[i + 1]) / 65536f; i += 2 }; aac.write(p) }
            if (track.isNotEmpty()) mixer.music(track); if (bed.isNotEmpty()) mixer.bed(bed)
            if (info.video) film(mixer, sounds, voice, gain, spans, before, after) else sound(mixer, sounds, voice, gain, spans, before, after)
            check(); progress("Сохраняю", 92)
            aac.finish()
            if (info.video) CardVideo.join(picture() ?: source, out, target, late(out, start.copyOf(kept)), stopped)
            val credits = sounds.credits.toList()
            runCatching { CardTags.write(target, mapOf("\u00a9nam" to request.title, "\u00a9ART" to "Skaz", "\u00a9cmt" to credits.joinToString("\n"), "cprt" to credits.joinToString("; "))) }
                .onFailure { Log.w("Cards", "tags: ${it.javaClass.simpleName}") }
            return card.copy(request = request.copy(text = marks?.text?.takeIf { lines.isNotEmpty() } ?: text), state = CardStore.DONE, error = "", file = name, seconds = mixer.seconds.toInt(), credits = credits, notes = notes.toList(), sampleVoice = false)
        } catch (e: Throwable) { aac.abort(); throw e } finally { if (info.video) out.delete() }
    }

    /** Задержка кодировщика этого телефона: готовый звук сравнивается с тем, что в него отдали. */
    private fun late(file: File, x: FloatArray): Int {
        val out = ClipLevel.stereo(file, 4.0, stopped)?.takeIf { it.second == rate }?.first?.let { p -> FloatArray(p.size / 2) { (p[it * 2] + p[it * 2 + 1]) / 2 } }
        return (out?.let { CardTake.lag(x, it) } ?: 2048).also { Log.i("Cards", "aac delay $it") }
    }

    /** Время видео не трогается: звук кладётся в готовую паузу, а в тесную не кладётся вовсе. */
    private fun film(mixer: CardMixer, sounds: CardSounds, x: FloatArray, gain: Float, spans: List<CardTake.Span>, before: List<Cue>, after: Map<Int, List<Cue>>) {
        fun put(cues: List<Cue>, from: Double, room: Double) {
            var at = from
            for (c in cues) { check(); if (at > from + room) break; val clip = sounds.cue(c) ?: continue; mixer.layer(clip, at.toFloat(), minOf(c.seconds.toDouble(), from + room + 0.7 - at).toFloat()); at += c.lead }
        }
        val whole = x.size.toDouble() / rate
        if (spans[0].from > rate * 0.8) put(before, 0.1, spans[0].from.toDouble() / rate - 0.3)
        for ((i, s) in spans.withIndex()) {
            val cues = after[i] ?: continue; val end = s.to.toDouble() / rate
            if (i == spans.size - 1) { val from = minOf(end, maxOf(0.0, whole - 1.8)); put(cues, from, whole - from) }
            else { val room = spans[i + 1].from.toDouble() / rate - end; if (room >= 0.45) put(cues, end, room) }
        }
        mixer.track(x, gain, CardTake.under(x.size, rate, spans), (rate * 1.2).toInt())
    }

    /** Без картинки запись можно раздвинуть: вступление, место для звуков, заминки не длиннее 0,7 с. */
    private fun sound(mixer: CardMixer, sounds: CardSounds, x: FloatArray, gain: Float, spans: List<CardTake.Span>, before: List<Cue>, after: Map<Int, List<Cue>>) {
        fun put(cues: List<Cue>): Double {
            var at = 0f; var hold = 0f; var end = 0f
            for (c in cues) { check(); val clip = sounds.cue(c) ?: continue; val n = minOf(clip.frames.toFloat() / rate, c.seconds); mixer.layer(clip, at, c.seconds); hold = maxOf(hold, at + minOf(n, 1.8f)); end = maxOf(end, at + n); at += c.lead }
            mixer.pause(minOf(hold, 4f).toDouble()); return end.toDouble()
        }
        if (mixer.hasMusic || mixer.hasBed) mixer.pause(if (before.isEmpty()) 3.5 else 1.2, open = true)
        if (before.isNotEmpty()) put(before)
        var tail = 0.0; val edge = rate / 50
        for ((i, s) in spans.withIndex()) {
            check(); val n = s.to - s.from
            mixer.voice(ShortArray(n) { k -> (x[s.from + k] * minOf(1f, k.toFloat() / edge, (n - k).toFloat() / edge)).coerceIn(-1f, 1f).let { v -> (v * 32767f).toInt().toShort() } }, gain)
            val cues = after[i].orEmpty()
            if (cues.isNotEmpty()) { mixer.pause(0.15); tail = put(cues) }
            else if (i < spans.size - 1) mixer.pause(((spans[i + 1].from - s.to).toDouble() / rate).coerceIn(0.0, 0.5))
        }
        mixer.finish(maxOf(if (mixer.hasMusic) 6.0 else 3.0, if (after[spans.size - 1].isNullOrEmpty()) 0.0 else tail * 1.6))
    }

    private fun level(x: FloatArray, spans: List<CardTake.Span>): Float {
        val some = spans.runningFold(0) { n, s -> n + s.to - s.from }.zip(spans).filter { it.first < rate * 40 }.map { it.second }
        val stereo = FloatArray(some.sumOf { it.to - it.from } * 2); var at = 0
        for (s in some) for (i in s.from until s.to) { stereo[at++] = x[i]; stereo[at++] = x[i] }
        val measured = Loudness.integrated(stereo, rate)
        return if (measured.isFinite()) CardMixer.db((-17.0 - measured).coerceIn(-12.0, 24.0)) else 1f
    }

    companion object {
        const val MAX_SECONDS = 125.0

        /** Запись целиком: моно [CardMixer.RATE]. */
        fun load(file: File, stopped: () -> Boolean): Pair<CardVideo.Info, FloatArray> {
            val info = CardVideo.info(file)
            if (info.seconds > MAX_SECONDS) throw CardProblem("Запись длиннее двух минут")
            val (pcm, rate) = try { ClipLevel.stereo(file, MAX_SECONDS + 1, stopped) } catch (e: InterruptedException) { throw e } catch (e: Exception) { null } ?: throw CardProblem("Звук этого файла прочитать не удалось")
            val mono = FloatArray(pcm.size / 2) { (pcm[it * 2] + pcm[it * 2 + 1]) / 2 }
            return info to resample(mono, rate, CardMixer.RATE)
        }

        private fun resample(x: FloatArray, from: Int, to: Int): FloatArray {
            if (from == to) return x
            val bytes = ByteArray(x.size * 2)
            for (i in x.indices) { val v = (x[i].coerceIn(-1f, 1f) * 32767f).toInt(); bytes[i * 2] = v.toByte(); bytes[i * 2 + 1] = (v shr 8).toByte() }
            val s = StreamingPcmResampler(from, to).let { r -> CardVoice.shorts(r.feed(bytes) + r.finish()) }
            return FloatArray(s.size) { s[it] / 32768f }
        }

        /** Слова каждой фразы; null — распознавание не скачано. */
        fun words(ctx: Context, x: FloatArray, spans: List<CardTake.Span>, stopped: () -> Boolean): List<String>? {
            if (!GigaAm.ready(ctx)) return null
            return spans.map { s ->
                if (stopped()) throw InterruptedException("cancelled")
                GigaAm.recognize(ctx, resample(x.copyOfRange(s.from, s.to), CardMixer.RATE, GigaAm.SAMPLE_RATE)).trim()
            }
        }

        /** Всё сказанное одной строкой: по нему пересобирается поздравление. */
        fun text(ctx: Context, file: File, stopped: () -> Boolean): String {
            val (_, x) = load(file, stopped)
            return words(ctx, x, CardTake.spans(x, CardMixer.RATE), stopped).orEmpty().filter { it.isNotEmpty() }.joinToString(" ")
        }
    }
}
