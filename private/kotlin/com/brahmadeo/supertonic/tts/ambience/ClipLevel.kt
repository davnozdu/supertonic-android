package com.brahmadeo.supertonic.tts.ambience

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.nio.ByteOrder

/**
 * Одна громкость для всех звуков книги. База звуков публикует записи с разными уровнями (события −22 LUFS, сцены
 * −26, старые наборы −14), а переиспользованная музыка приходит из чужих книг со своим уровнем. Плеер играет фон,
 * музыку и события своими ползунками, поэтому клип приводится к цели своей группы, когда попадает в книгу: декодировать,
 * выровнять, записать AAC. Фон локации ещё и режется куском [SEGMENT_SECONDS] со сдвигом по варианту — все варианты
 * одного места берутся из ОДНОЙ записи, а не из трёх похожих.
 */
internal object ClipLevel {
    /** Готовый клип базы: берём запись ЦЕЛИКОМ (в базе есть места и по минуте), длиннее [MAX_SECONDS] режем по
     * вариантам — 3 варианта по 2 минуты уже 6 минут одного места, больше не нужно. Сгенерированный фон остаётся
     * 30 секундами (AmbienceBook.SECONDS) и зацикливается. */
    const val MAX_SECONDS = 120.0
    /** Сдвиг куска для варианта k: то же место, но другой отрезок записи. */
    /** Сколько секунд минимум остаётся в клипе, если вариант начинается со сдвигом. */
    private const val MIN_VARIANT_SECONDS = 8.0

    fun offset(k: Int) = k * 15.0

    /** К чему выравнивать клип. */
    enum class Kind(val lufs: Double, val peakDb: Double, val momentary: Boolean) {
        /** Фон локации: интегральная громкость, как у остальных фонов и у генератора. */
        BED(Loudness.TARGET_LUFS, -3.0, false),
        /** Музыка настроения: как у встроенных треков, чтобы один ползунок подходил всем. */
        MUSIC(Loudness.MUSIC_LUFS, Loudness.MUSIC_PEAK_DB, false),
        /** Звук события: по самой громкой четверти секунды — у короткого клипа интегральная почти вся из тишины. */
        EVENT(Loudness.EVENT_LUFS, -1.5, true)
    }

    private class Decoded(val pcm: FloatArray, val rate: Int)

    /** Моно-сигнал клипа (до [seconds]) для проверок звучания, например [EventTone]. */
    fun mono(source: File, seconds: Double = 10.0): Pair<FloatArray, Int>? {
        val d = decode(source, 0.0, seconds) { false } ?: return null
        val out = FloatArray(d.pcm.size / 2) { (d.pcm[it * 2] + d.pcm[it * 2 + 1]) * 0.5f }
        return out to d.rate
    }

    /** Стерео клипа (до [seconds]) и его частота: сборка аудиооткрытки сводит звук сама. */
    fun stereo(source: File, seconds: Double, cancelled: () -> Boolean): Pair<FloatArray, Int>? =
        AudioPreparationSlots.run(cancelled) { decode(source, 0.0, seconds, cancelled)?.let { it.pcm to it.rate } }

    /** Интегральная громкость клипа (LUFS) по первым [seconds] секундам; null — не удалось декодировать. */
    fun loudness(source: File, seconds: Double = 60.0): Double? {
        val d = decode(source, 0.0, seconds) { false } ?: return null
        return Loudness.integrated(d.pcm, d.rate).takeIf { !it.isInfinite() }
    }

    /** Декодирует [source] с [startSeconds] не длиннее [seconds]; mono разворачивается в стерео. */
    private fun decode(source: File, startSeconds: Double, seconds: Double?, cancelled: () -> Boolean): Decoded? =
        CodecGuard.run("clip-decode", 180_000) { decodeUnguarded(source, startSeconds, seconds, cancelled) }

    private fun decodeUnguarded(source: File, startSeconds: Double, seconds: Double?, cancelled: () -> Boolean): Decoded? {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(source.path)
            val track = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            ex.selectTrack(track)
            val format = ex.getTrackFormat(track)
            val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            require(rate in 8000..48000 && channels in 1..2)
            // Буфер — на реальную длину записи (от точки старта), а не всегда на [MAX_SECONDS]: короткие записи
            // не держат лишнюю память и не мешают соседним потокам.
            val left = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1e6 - startSeconds + 1.0 else null
            val maxFrames = (minOf(seconds ?: MAX_SECONDS, left?.takeIf { it > 0 } ?: Double.MAX_VALUE) * rate).toInt().coerceAtLeast(rate / 4)
            val runtime = Runtime.getRuntime()
            fun free() = runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory()
            // Звук и его обрезанная копия; громкость считается потоком (без массивов во всю длину) — два размера звука.
            val need = maxFrames.toLong() * 2 * 4 * 2 + 16L * 1024 * 1024
            // Звуки книги готовятся в несколько потоков: соседний поток мог занять память — ждём его, а не
            // сдаёмся (иначе клип ушёл бы копией без выравнивания громкости).
            val until = SystemClock.elapsedRealtime() + 30_000
            while (need >= free() && SystemClock.elapsedRealtime() < until) {
                if (cancelled()) throw InterruptedException("cancelled")
                System.gc(); Thread.sleep(250)
            }
            require(need < free()) { "Insufficient clip memory" }
            if (startSeconds > 0) {
                ex.seekTo((startSeconds * 1_000_000).toLong(), MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                // Первый кадр после seek может оказаться раньше начала: пропускаем всё до нужного времени.
                val want = (startSeconds * 1_000_000).toLong()
                while (ex.sampleTime >= 0 && ex.sampleTime + 20_000 < want) ex.advance()
            }
            val pcm = FloatArray(maxFrames * 2)
            var frames = 0
            val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = decoder
            decoder.configure(format, null, null, 0); decoder.start()
            var inputDone = false; var complete = false; var encoding = AudioFormat.ENCODING_PCM_16BIT
            val info = MediaCodec.BufferInfo(); val deadline = SystemClock.elapsedRealtime() + 30_000
            while (!complete && SystemClock.elapsedRealtime() < deadline) {
                if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("cancelled")
                if (!inputDone) {
                    val i = decoder.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val count = ex.readSampleData(decoder.getInputBuffer(i)!!, 0)
                        if (count < 0) { decoder.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else { decoder.queueInputBuffer(i, 0, count, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = decoder.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = decoder.outputFormat
                    if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) encoding = f.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE) && f.getInteger(MediaFormat.KEY_SAMPLE_RATE) != rate) return null
                    if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT) && f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) != channels) return null
                } else if (o >= 0) {
                    try {
                        val buf = decoder.getOutputBuffer(o)!!.duplicate().order(ByteOrder.nativeOrder())
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        val frameBytes = channels * if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
                        while (buf.remaining() >= frameBytes && frames < maxFrames) {
                            fun sample() = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) buf.float else buf.short / 32768f
                            val left = sample(); val right = if (channels == 1) left else sample()
                            if (!left.isFinite() || !right.isFinite()) return null
                            pcm[frames * 2] = left; pcm[frames * 2 + 1] = right; frames++
                        }
                    } finally { decoder.releaseOutputBuffer(o, false) }
                    complete = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 || frames >= maxFrames
                }
            }
            if (frames < rate / 4) return null
            return Decoded(pcm.copyOf(frames * 2), rate)
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            Log.w("ClipLevel", "decode ${source.name}: ${e.javaClass.simpleName}")
            return null
        } finally {
            runCatching { codec?.stop() }; runCatching { codec?.release() }; runCatching { ex.release() }
        }
    }

    private fun apply(d: Decoded, kind: Kind): Double {
        val gain = if (kind.momentary) Loudness.normalizeMomentary(d.pcm, d.rate, kind.lufs, kind.peakDb)
        else Loudness.normalize(d.pcm, d.rate, kind.lufs, kind.peakDb)
        // 10 мс по краям: усиление не должно давать щелчка в начале и конце клипа.
        val fade = minOf(d.rate / 100, d.pcm.size / 4)
        for (i in 0 until fade) {
            val g = i.toFloat() / fade
            d.pcm[i * 2] *= g; d.pcm[i * 2 + 1] *= g
            d.pcm[d.pcm.size - 2 - i * 2] *= g; d.pcm[d.pcm.size - 1 - i * 2] *= g
        }
        return gain
    }

    /** Запись с [startSeconds] (null в [seconds] — до конца, но не длиннее [MAX_SECONDS]), выровненная по [kind]. */
    fun write(source: File, target: File, kind: Kind, startSeconds: Double = 0.0, seconds: Double? = null,
              cancelled: () -> Boolean = { false }): Boolean = AudioPreparationSlots.run(cancelled) {
        writePrepared(source, target, kind, startSeconds, seconds, cancelled)
    }

    private fun writePrepared(source: File, target: File, kind: Kind, startSeconds: Double, seconds: Double?, cancelled: () -> Boolean): Boolean {
        // Сдвиг варианта не может выйти за длину записи: у короткой записи третий вариант иначе — пустой хвост.
        val total = if (startSeconds > 0.0) AudioDuration.of(source) else 0.0
        val start = if (total > 0.0) minOf(startSeconds, maxOf(0.0, total - MIN_VARIANT_SECONDS)) else startSeconds
        val d = decode(source, start, seconds, cancelled) ?: return false
        val gain = apply(d, kind)
        val part = File(target.path + ".part")
        return try {
            AacFile.write(part, d.pcm, d.rate, if (kind == Kind.BED) 64_000 else 128_000)
            check(part.renameTo(target)) { "rename ${target.name}" }
            Log.i("ClipLevel", "${target.name}: ${kind.name} ${"%.1f".format(gain)} dB from ${source.name} @${start.toInt()}s")
            true
        } catch (e: InterruptedException) {
            part.delete(); throw e
        } catch (e: Exception) {
            Log.w("ClipLevel", "write ${target.name}: ${e.javaClass.simpleName}")
            part.delete(); false
        }
    }

    /** Готовый файл книги приводится к [kind] (без обрезки; длиннее [MAX_SECONDS] — только начало). */
    fun ensure(file: File, kind: Kind, seconds: Double? = null, cancelled: () -> Boolean = { false }): Boolean = AudioPreparationSlots.run(cancelled) {
        ensurePrepared(file, kind, seconds, cancelled)
    }

    private fun ensurePrepared(file: File, kind: Kind, seconds: Double?, cancelled: () -> Boolean): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        val d = decode(file, 0.0, seconds, cancelled) ?: return false
        apply(d, kind)
        val tmp = File(file.path + ".new")
        return try {
            AacFile.write(tmp, d.pcm, d.rate, if (kind == Kind.BED) 64_000 else 128_000)
            check(tmp.renameTo(file)) { "rename ${file.name}" }
            Log.i("ClipLevel", "${file.name}: ${kind.name} выровнен")
            true
        } catch (e: InterruptedException) {
            tmp.delete(); throw e
        } catch (e: Exception) {
            Log.w("ClipLevel", "ensure ${file.name}: ${e.javaClass.simpleName}")
            tmp.delete(); false
        }
    }
}
