package com.brahmadeo.supertonic.tts.cards

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import com.brahmadeo.supertonic.tts.ambience.CodecGuard
import java.io.File
import java.nio.ByteOrder

/** Стерео PCM16 → .m4a по мере поступления (AacFile требует весь звук в памяти, а сказка бывает на полчаса).
 * Каждый кусок идёт под сторожем: зависший кодек срывает открытку, а не вешает её навсегда. */
class CardAac(private val target: File, private val rate: Int = CardMixer.RATE, bitrate: Int = 128_000) {
    private val part = File(target.path + ".part").apply { delete() }
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val muxer = MediaMuxer(part.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val info = MediaCodec.BufferInfo()
    private var track = -1
    private var frames = 0L
    private var released = false
    // Полсекунды-секунда за вызов: поток сторожа не заводится на каждые 90 мс звука.
    private val pending = ArrayList<ShortArray>()
    private var waiting = 0

    init {
        try {
            codec.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) { abort(); throw e }
    }

    fun write(pcm: ShortArray) { pending += pcm; waiting += pcm.size; if (waiting >= rate * 8) send(false) }

    private fun send(end: Boolean) {
        val all = ShortArray(waiting); var at = 0
        for (p in pending) { p.copyInto(all, at); at += p.size }
        pending.clear(); waiting = 0
        CodecGuard.run("card-aac", 60_000) { encode(all, end) }
    }

    private fun encode(pcm: ShortArray, end: Boolean) {
        var at = 0; var inputDone = false
        while (!inputDone) {
            val index = codec.dequeueInputBuffer(10_000)
            if (index >= 0) {
                val buffer = codec.getInputBuffer(index)!!.apply { clear(); order(ByteOrder.nativeOrder()) }
                val n = minOf(pcm.size - at, buffer.capacity() / 4 * 2)
                buffer.asShortBuffer().put(pcm, at, n)
                val time = frames * 1_000_000L / rate
                at += n; frames += n / 2
                inputDone = at >= pcm.size
                codec.queueInputBuffer(index, 0, n * 2, time, if (inputDone && end) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
            }
            drain(false)
        }
        if (end) drain(true)
    }

    private fun drain(toEnd: Boolean) {
        while (true) {
            val out = codec.dequeueOutputBuffer(info, if (toEnd) 10_000 else 0)
            if (out == MediaCodec.INFO_TRY_AGAIN_LATER) { if (toEnd) continue else return }
            if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track = muxer.addTrack(codec.outputFormat); muxer.start(); continue }
            if (out < 0) continue
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0 && track >= 0)
                muxer.writeSampleData(track, codec.getOutputBuffer(out)!!, info)
            val last = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            codec.releaseOutputBuffer(out, false)
            if (last) return
        }
    }

    fun finish() {
        try {
            send(true)
            check(track >= 0) { "AAC: пустой файл" }
            muxer.stop()
        } catch (e: Exception) { abort(); throw e }
        release()
        check(part.renameTo(target)) { part.delete(); "Не удалось сохранить файл" }
    }

    fun abort() { release(); part.delete() }

    private fun release() {
        if (released) return
        released = true
        runCatching { codec.stop() }; runCatching { codec.release() }; runCatching { muxer.release() }
    }
}
