package com.brahmadeo.supertonic.tts.utils

/**
 * «Мягкие стыки голосов»: куски разных голосов одной фразы («— Да, — сказал он. — Иди.») синтезируются отдельно и
 * раньше шли встык — последний слог реплики обрывался, следующий голос вступал на том же сэмпле. Поток моно PCM16
 * проходит через [push]: последние [fadeOutMs] придерживаются, на стыке [join] отдаёт их с плавным затуханием и
 * готовит плавное вступление следующего голоса ([fadeInMs]); [flush] отдаёт придержанное как есть (конец фразы).
 * Пауза между голосами — [gap]: только недостающая тишина до [GAP_MS] после уже имеющейся тишины модели.
 * Затухание короткое (6 мс, только против щелчка): 40 мс съедали последнюю согласную реплики, когда модель
 * обрывала звук без тишины («— Да, — сказал он» → «Д…»). Пауза и комната дают мягкость, а не затухание.
 */
class SoftJoin(rate: Int, fadeOutMs: Int = 6, fadeInMs: Int = 3) {
    private val holdBytes = (rate * fadeOutMs / 1000) * 2
    private val fadeInSamples = (rate * fadeInMs / 1000).coerceAtLeast(1)
    private var held = ByteArray(0)
    private var fadeInLeft = 0

    /** Байты, которые можно отдать сейчас (всё, кроме придержанного хвоста). */
    fun push(data: ByteArray): ByteArray {
        val old = held
        val size = old.size + data.size
        val keep = minOf(holdBytes, size).let { if ((size - it) % 2 != 0) it + 1 else it }.coerceAtMost(size)
        val emitted = size - keep
        val out = ByteArray(emitted)
        held = ByteArray(keep)
        val oldHead = minOf(old.size, emitted)
        old.copyInto(out, endIndex = oldHead)
        data.copyInto(out, destinationOffset = oldHead, endIndex = emitted - oldHead)
        old.copyInto(held, startIndex = oldHead)
        data.copyInto(held, destinationOffset = old.size - oldHead, startIndex = emitted - oldHead)
        fadeIn(out)
        return out
    }

    /** Стык голосов: придержанный хвост с затуханием; следующий голос войдёт плавно. */
    fun join(): ByteArray {
        val out = held; held = ByteArray(0)
        fadeIn(out)
        val n = out.size / 2
        for (i in 0 until n) {
            val g = 1f - (i + 1).toFloat() / n
            val s = ((out[2 * i].toInt() and 255) or (out[2 * i + 1].toInt() shl 8)).toShort()
            val v = (s * g).toInt()
            out[2 * i] = v.toByte(); out[2 * i + 1] = (v shr 8).toByte()
        }
        fadeInLeft = fadeInSamples
        return out
    }

    /** Конец без смены голоса: хвост как есть. */
    fun flush(): ByteArray { val out = held; held = ByteArray(0); fadeIn(out); return out }

    private fun fadeIn(out: ByteArray) {
        if (fadeInLeft <= 0) return
        val n = out.size / 2
        var i = 0
        while (i < n && fadeInLeft > 0) {
            val g = 1f - fadeInLeft.toFloat() / fadeInSamples
            val s = ((out[2 * i].toInt() and 255) or (out[2 * i + 1].toInt() shl 8)).toShort()
            val v = (s * g).toInt()
            out[2 * i] = v.toByte(); out[2 * i + 1] = (v shr 8).toByte()
            fadeInLeft--; i++
        }
    }

    companion object {
        const val KEY = "voice_soft_joins"
        const val GAP_MS = 220
        fun enabled(prefs: android.content.SharedPreferences) = prefs.getBoolean(KEY, true)

        /** Тишина, которой не хватает после [pcm] (моно PCM16) до [GAP_MS]. */
        fun gap(pcm: ByteArray?, rate: Int): ByteArray {
            val missing = if (pcm == null) rate * GAP_MS / 1000
                else com.brahmadeo.supertonic.tts.tera.TeraPunctuationPauses.missingSilenceSamples(pcm, GAP_MS, rate)
            return ByteArray(missing.coerceAtLeast(0) * 2)
        }
    }
}
