package com.brahmadeo.supertonic.tts.ambience

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import kotlin.math.roundToInt

/** Compact storage for generated ambience: AAC-LC in .m4a through the platform encoder (Android has no MP3 encoder);
 * MediaPlayer plays it the same way as the bundled MP3 music. */
object AacFile {
    fun write(file: File, pcm: FloatArray, sampleRate: Int = Sa3Generator.SAMPLE_RATE, bitrate: Int = 96_000) =
        CodecGuard.run("aac-encode", 180_000) { writeUnguarded(file, pcm, sampleRate, bitrate) }

    private fun writeUnguarded(file: File, pcm: FloatArray, sampleRate: Int, bitrate: Int) {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val tmp = File(file.path + ".part").apply { delete() }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        var muxer: MediaMuxer? = null
        var ok = false
        try {
            val m = MediaMuxer(tmp.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); codec.start()
            val info = MediaCodec.BufferInfo()
            var track = -1; var frame = 0; var inputDone = false
            val frames = pcm.size / 2
            while (true) {
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index)!!.apply { clear(); order(java.nio.ByteOrder.nativeOrder()) }
                        val n = minOf(frames - frame, buffer.capacity() / 4)
                        for (k in 0 until n * 2) buffer.putShort((pcm[frame * 2 + k].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort())
                        val time = frame * 1_000_000L / sampleRate
                        frame += n
                        inputDone = frame >= frames
                        codec.queueInputBuffer(index, 0, n * 4, time, if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    }
                }
                // Drain everything ready; wait only once the input is finished.
                var finished = false
                while (true) {
                    val out = codec.dequeueOutputBuffer(info, if (inputDone) 10_000 else 0)
                    if (out == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track = m.addTrack(codec.outputFormat); m.start(); continue }
                    if (out < 0) continue
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0 && track >= 0)
                        m.writeSampleData(track, codec.getOutputBuffer(out)!!, info)
                    codec.releaseOutputBuffer(out, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { finished = true; break }
                }
                if (finished) break
            }
            if (track >= 0) m.stop()
            ok = track >= 0
        } finally {
            runCatching { codec.stop() }; runCatching { codec.release() }; runCatching { muxer?.release() }
            if (!ok) tmp.delete()
        }
        check(tmp.renameTo(file)) { tmp.delete(); "rename ${tmp.path}" }
    }
}
