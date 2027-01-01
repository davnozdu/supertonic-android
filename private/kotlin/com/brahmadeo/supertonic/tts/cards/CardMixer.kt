package com.brahmadeo.supertonic.tts.cards

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh

/** Interleaved stereo PCM16 at [CardMixer.RATE] with the gain that brings it to the level of its group. */
class CardClip(val pcm: ShortArray, val gain: Float) { val frames get() = pcm.size / 2 }

/**
 * Сводит аудиооткрытку: голос в центре, под ним музыка и фон места, звуки событий в нужных словах. Работает потоком: в
 * памяти только текущие фрагменты музыки и фона, а не вся сказка. Музыка сама уходит под голос и поднимается в паузах.
 * Без Android: [sink] получает готовые куски стерео PCM16.
 */
class CardMixer(private val sink: (ShortArray) -> Unit) {
    companion object {
        const val RATE = 44100
        private const val BLOCK = 4096
        private const val CROSS = RATE * 2
        private const val LEAD = RATE * 9 / 10
        fun db(value: Double) = 10.0.pow(value / 20).toFloat()
        /** Музыка под речью и фон под речью относительно их уровня в паузах. */
        val MUSIC_UNDER = db(-15.0)
        val BED_UNDER = db(-5.0)
        private val DUCK = 1f - exp(-1.0 / (RATE * 0.28)).toFloat()
        /** Мягкое ограничение: тихое и среднее не меняется, пики не доходят до предела: сжатие AAC добавляет к ним до 2 дБ. */
        fun limit(x: Float): Float { val a = abs(x); return if (a <= 0.6f) x else (if (x < 0) -1f else 1f) * (0.6f + 0.16f * tanh((a - 0.6f) / 0.16f)) }
    }

    /** Фрагменты по очереди, без шва: конец одного переходит в начало следующего (единственный — в своё начало). */
    private class Loop(private val clips: List<CardClip>) {
        private var index = 0
        private var at = 0
        var left = 0f; private set
        var right = 0f; private set
        private fun cross(a: CardClip, b: CardClip) = minOf(CROSS, a.frames / 3, b.frames / 3)
        fun step() {
            val clip = clips[index]
            val next = clips[(index + 1) % clips.size]
            val fade = cross(clip, next)
            val into = at - (clip.frames - fade)
            var l = clip.pcm[at * 2] * clip.gain; var r = clip.pcm[at * 2 + 1] * clip.gain
            if (into >= 0 && fade > 0) {
                val t = (into + 0.5) / fade * PI / 2
                val a = cos(t).toFloat(); val b = sin(t).toFloat() * next.gain
                l = l * a + next.pcm[into * 2] * b; r = r * a + next.pcm[into * 2 + 1] * b
            }
            left = l; right = r
            if (++at >= clip.frames) { index = (index + 1) % clips.size; at = fade }
        }
    }

    /** Слой с плавной сменой: старый фрагмент затихает, новый входит. */
    private inner class Layer(under: Float) {
        private val under = under
        private var now: Loop? = null
        private var old: Loop? = null
        private var t = 1f
        private var level = 1f
        var left = 0f; private set
        var right = 0f; private set
        fun set(clips: List<CardClip>) {
            old = now; now = clips.filter { it.frames > RATE / 4 }.takeIf { it.isNotEmpty() }?.let { Loop(it) }; t = 0f
        }
        val active get() = now != null
        fun step(speech: Boolean) {
            level += ((if (speech) under else 1f) - level) * DUCK
            var l = 0f; var r = 0f
            val inGain = if (t < 1f) sin(t * PI / 2).toFloat() else 1f
            now?.let { it.step(); l += it.left * inGain; r += it.right * inGain }
            if (t < 1f) {
                old?.let { it.step(); val g = cos(t * PI / 2).toFloat(); l += it.left * g; r += it.right * g }
                t += 1f / CROSS
                if (t >= 1f) old = null
            }
            left = l * level; right = r * level
        }
    }

    private class Shot(val clip: CardClip, val start: Long, val frames: Int)

    private val music = Layer(MUSIC_UNDER)
    private val bed = Layer(BED_UNDER)
    private val shots = ArrayList<Shot>()
    private var shotsEnd = 0L
    private val block = ShortArray(BLOCK * 2)
    private var filled = 0
    var frames = 0L; private set
    val seconds get() = frames.toDouble() / RATE
    val hasMusic get() = music.active
    val hasBed get() = bed.active

    fun music(clips: List<CardClip>) = music.set(clips)
    fun bed(clips: List<CardClip>) = bed.set(clips)

    /** Звук события через [afterFrames] от текущего места, не длиннее [maxSeconds]. Два события не накладываются. */
    fun event(clip: CardClip, afterFrames: Int, maxSeconds: Float = 4f): Boolean {
        val start = frames + afterFrames.coerceAtLeast(0)
        val length = minOf(clip.frames, (maxSeconds * RATE).toInt())
        if (length < RATE / 20 || start < shotsEnd) return false
        shots += Shot(clip, start, length); shotsEnd = start + length + RATE / 2
        return true
    }

    /** Звук метки: такие накладываются друг на друга, на речь и на музыку. */
    fun layer(clip: CardClip, afterSeconds: Float, maxSeconds: Float) {
        val length = minOf(clip.frames, (maxSeconds * RATE).toInt())
        if (length < RATE / 20) return
        val start = frames + (afterSeconds * RATE).toLong()
        shots += Shot(clip, start, length); shotsEnd = maxOf(shotsEnd, start + length)
    }

    /** Моно PCM16 (44,1 кГц), уже приведённый к своей громкости множителем [gain]. */
    fun voice(pcm: ShortArray, gain: Float) { for (s in pcm) frame(s * gain, true, 1f) }

    /** Живая запись целиком, отсчёт в отсчёт: музыка уходит под голос там, где в [under] сказано, что говорят. Конец растворяется за [fade]. */
    fun track(x: FloatArray, gain: Float, under: BooleanArray, fade: Int) {
        for (i in x.indices) {
            val left = (x.size - i).toFloat() / fade.coerceIn(1, x.size)
            frame(x[i] * 32767f * gain * minOf(1f, left * 4), under[i / CardTake.BLOCK], minOf(1f, left))
        }
        flush()
    }

    /** Пауза речи. [open]: музыка поднимается и к концу паузы уходит под голос; короткая пауза её не трогает. */
    fun pause(seconds: Double, open: Boolean = false) {
        val n = (seconds * RATE).toInt()
        for (i in 0 until n) frame(0f, !(open && i < n - LEAD), 1f)
    }

    /** Конец: музыка поднимается и растворяется, звук события доигрывает. */
    fun finish(outro: Double) {
        val n = maxOf((outro * RATE).toInt(), RATE / 5)
        for (i in 0 until n) { val left = 1f - i.toFloat() / n; frame(0f, false, minOf(1f, left * 1.6f)) }
        flush()
    }

    private fun frame(voice: Float, speech: Boolean, tail: Float) {
        music.step(speech); bed.step(speech)
        var l = voice + (music.left + bed.left) * tail
        var r = voice + (music.right + bed.right) * tail
        if (shots.isNotEmpty()) {
            val it = shots.iterator()
            while (it.hasNext()) {
                val s = it.next(); val at = (frames - s.start).toInt()
                if (at < 0) continue
                if (at >= s.frames) { it.remove(); continue }
                // Обрезанный звук затихает, а не обрывается.
                val edge = minOf(1f, (s.frames - at) / (RATE * 0.35f), (at + 1) / (RATE * 0.01f)) * s.clip.gain * tail
                l += s.clip.pcm[at * 2] * edge; r += s.clip.pcm[at * 2 + 1] * edge
            }
        }
        block[filled * 2] = (limit(l / 32768f) * 32767f).toInt().toShort()
        block[filled * 2 + 1] = (limit(r / 32768f) * 32767f).toInt().toShort()
        frames++
        if (++filled == BLOCK) flush()
    }

    private fun flush() { if (filled > 0) { sink(block.copyOf(filled * 2)); filled = 0 } }
}
