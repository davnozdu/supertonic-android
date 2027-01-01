package com.brahmadeo.supertonic.tts.cards

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/** Картинка снятого видео с новым звуком. Кадры копируются как есть, с их же временем: губы остаются на месте, качество тоже. */
internal object CardVideo {
    /** [start]: на сколько первый звук позже первого кадра, с. */
    class Info(val seconds: Double, val video: Boolean, val start: Double)

    private fun MediaExtractor.track(kind: String) = (0 until trackCount).firstOrNull { getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(kind) == true }

    fun info(file: File): Info {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(file.path)
            val audio = ex.track("audio/") ?: throw CardProblem("В файле нет звука")
            fun length(t: Int) = ex.getTrackFormat(t).let { if (it.containsKey(MediaFormat.KEY_DURATION)) it.getLong(MediaFormat.KEY_DURATION) / 1e6 else 0.0 }
            fun first(t: Int): Long { ex.selectTrack(t); ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC); return ex.sampleTime.coerceAtLeast(0).also { ex.unselectTrack(t) } }
            val video = ex.track("video/") ?: return Info(length(audio), false, 0.0)
            return Info(length(video), true, (first(audio) - first(video)) / 1e6)
        } catch (e: CardProblem) { throw e } catch (e: Exception) { throw CardProblem("Телефон не понимает этот файл") } finally { ex.release() }
    }

    /** Камера снимает 4K по полгигабайта за минуту: такое не переслать. Запись пережимается до Full HD (H.264, без HDR), время кадров
     * прежнее. null — и так лёгкая или не вышло: тогда берётся как есть. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun light(ctx: android.content.Context, file: File, retouch: Boolean, backdrop: String, cancelled: () -> Boolean, progress: (Int) -> Unit): File? {
        val ex = MediaExtractor(); var side = 0
        val heavy = try {
            ex.setDataSource(file.path); val f = ex.getTrackFormat(ex.track("video/") ?: return null)
            fun n(key: String) = if (f.containsKey(key)) f.getInteger(key) else 0
            val seconds = info(file).seconds.coerceAtLeast(1.0)
            side = minOf(n(MediaFormat.KEY_WIDTH), n(MediaFormat.KEY_HEIGHT))
            side > 1088 || file.length() * 8 / seconds > 14_000_000 || n(MediaFormat.KEY_COLOR_TRANSFER) in 6..7 ||
                f.getString(MediaFormat.KEY_MIME) !in setOf("video/avc", "video/hevc")
        } finally { ex.release() }
        if (!heavy && !retouch && backdrop.isEmpty()) return null
        val part = File(file.path + ".light").apply { delete() }
        val thread = android.os.HandlerThread("CardVideo").apply { start() }; val handler = android.os.Handler(thread.looper)
        val done = java.util.concurrent.CountDownLatch(1); var problem: Throwable? = null; var work: androidx.media3.transformer.Transformer? = null; val percent = java.util.concurrent.atomic.AtomicInteger()
        try {
            handler.post {
                try {
                    val settings = androidx.media3.transformer.VideoEncoderSettings.Builder().setBitrate(if (side in 1..720) 3_000_000 else if (retouch || backdrop.isNotEmpty()) 8_000_000 else 6_000_000).build()
                    val t = androidx.media3.transformer.Transformer.Builder(ctx).setLooper(thread.looper).setVideoMimeType("video/avc").setAudioMimeType("audio/mp4a-latm")
                        .setEncoderFactory(androidx.media3.transformer.DefaultEncoderFactory.Builder(ctx).setRequestedVideoEncoderSettings(settings).setEnableFallback(true).build())
                        .addListener(object : androidx.media3.transformer.Transformer.Listener {
                            override fun onCompleted(composition: androidx.media3.transformer.Composition, result: androidx.media3.transformer.ExportResult) { done.countDown() }
                            override fun onError(composition: androidx.media3.transformer.Composition, result: androidx.media3.transformer.ExportResult, e: androidx.media3.transformer.ExportException) { problem = e; done.countDown() }
                        }).build()
                    val item = androidx.media3.transformer.EditedMediaItem.Builder(androidx.media3.common.MediaItem.fromUri(android.net.Uri.fromFile(file)))
                        .setEffects(androidx.media3.transformer.Effects(emptyList(), listOfNotNull(if (side > 1088) androidx.media3.effect.Presentation.createForShortSide(1080) else null, if (retouch) CardRetouch() else null, if (backdrop.isNotEmpty()) CardBackdrop(backdrop) else null))).build()
                    val whole = androidx.media3.transformer.Composition.Builder(androidx.media3.transformer.EditedMediaItemSequence.withAudioAndVideoFrom(listOf(item)))
                        .setHdrMode(androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL).build()
                    work = t; t.start(whole, part.path)
                } catch (e: Throwable) { problem = e; done.countDown() }
            }
            val holder = androidx.media3.transformer.ProgressHolder()
            while (!done.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                if (cancelled()) throw InterruptedException("cancelled")
                handler.post { work?.let { if (it.getProgress(holder) == androidx.media3.transformer.Transformer.PROGRESS_STATE_AVAILABLE) percent.set(holder.progress) } }
                progress(percent.get())
            }
            problem?.let { throw it }
            check(kotlin.math.abs(info(part).seconds - info(file).seconds) < 0.5) { "length" }
            android.util.Log.i("Cards", "video ${file.length() shr 20} -> ${part.length() shr 20} MB")
            return part
        } catch (e: Throwable) { part.delete(); if (e is InterruptedException) throw e; android.util.Log.w("Cards", "video stays as it is: ${e.javaClass.simpleName} ${e.message}"); return null } finally {
            if (done.count > 0) { val stop = java.util.concurrent.CountDownLatch(1); handler.post { runCatching { work?.cancel() }; stop.countDown() }; stop.await(3, java.util.concurrent.TimeUnit.SECONDS) }
            thread.quitSafely()
        }
    }

    /** [late]: на сколько отсчётов кодировщик задержал звук; лишние кадры звука выбрасываются, остальные встают на своё время. */
    fun join(picture: File, sound: File, target: File, late: Int, cancelled: () -> Boolean) {
        val part = File(target.path + ".part").apply { delete() }
        val v = MediaExtractor(); val a = MediaExtractor(); var muxer: MediaMuxer? = null
        try {
            v.setDataSource(picture.path); a.setDataSource(sound.path)
            val vt = v.track("video/")!!; val at = a.track("audio/")!!
            v.selectTrack(vt); a.selectTrack(at)
            val format = v.getTrackFormat(vt)
            val m = MediaMuxer(part.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { muxer = it }
            val turned = MediaMetadataRetriever().let { r -> try { r.setDataSource(picture.path); r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0 } finally { r.release() } }
            if (turned in setOf(90, 180, 270)) m.setOrientationHint(turned)
            val out = try { m.addTrack(format) to m.addTrack(a.getTrackFormat(at)).also { m.start() } } catch (e: Exception) {
                throw CardProblem("Такое видео телефон пересобрать не умеет. Снимите его камерой телефона или сохраните как обычный MP4") }
            val size = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
            val buffer = ByteBuffer.allocateDirect(size.coerceIn(4 shl 20, 32 shl 20)); val info = MediaCodec.BufferInfo()
            val zero = v.sampleTime.coerceAtLeast(0); val shift = late * 1_000_000L / CardMixer.RATE
            while (a.sampleTime in 0 until shift - 500) a.advance()
            while (true) {
                if (cancelled()) throw InterruptedException("cancelled")
                val vTime = v.sampleTime; val aTime = a.sampleTime.let { if (it < 0) -1 else (it - shift).coerceAtLeast(0) }
                if (vTime < 0 && aTime < 0) break
                val picked = vTime >= 0 && (aTime < 0 || vTime - zero <= aTime); val ex = if (picked) v else a
                buffer.clear(); val n = ex.readSampleData(buffer, 0); if (n < 0) break
                info.set(0, n, (if (picked) vTime - zero else aTime).coerceAtLeast(0), if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                m.writeSampleData(if (picked) out.first else out.second, buffer, info)
                ex.advance()
            }
            m.stop()
        } catch (e: Throwable) { part.delete(); throw e } finally { runCatching { muxer?.release() }; v.release(); a.release() }
        check(part.renameTo(target)) { part.delete(); "Не удалось сохранить видео" }
    }
}
