package com.brahmadeo.supertonic.tts.cards

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import com.brahmadeo.supertonic.tts.utils.ResumableModelFile
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.roundToInt

/** Отделяет человека от комнаты без зелёного экрана: Robust Video Matting (GPL-3.0). Сеть помнит прошлые кадры, поэтому край не дрожит.
 * Работает на телефоне, скачивается по просьбе. Кадры подаются по порядку, один экземпляр на одно видео. */
internal class CardMatte(context: Context) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession = OrtSession.SessionOptions().use { it.setIntraOpNumThreads(THREADS); env.createSession(file(context).path, it) }
    private var memory: OrtSession.Result? = null
    private val ratio = OnnxTensor.createTensor(env, floatArrayOf(0.5f))
    private val empty = List(4) { OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(1)), longArrayOf(1, 1, 1, 1)) }
    private var input = FloatArray(0)

    /** [rgba] — кадр w×h, сверху вниз. Ответ: цвет человека без примеси комнаты и его непрозрачность (последний байт). */
    fun next(rgba: ByteArray, w: Int, h: Int, out: ByteArray) {
        val n = w * h; if (input.size != n * 3) input = FloatArray(n * 3)
        for (c in 0 until 3) for (i in 0 until n) input[c * n + i] = (rgba[i * 4 + c].toInt() and 255) / 255f
        OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, h.toLong(), w.toLong())).use { src ->
            val old = memory; val feed = HashMap<String, OnnxTensor>(); feed["src"] = src; feed["downsample_ratio"] = ratio
            for (i in 0 until 4) feed["r${i + 1}i"] = if (old == null) empty[i] else old.get("r${i + 1}o").get() as OnnxTensor
            val made = session.run(feed); memory = made; old?.close()
            val color = (made.get("fgr").get() as OnnxTensor).floatBuffer; val cover = (made.get("pha").get() as OnnxTensor).floatBuffer
            fun byte(v: Float) = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
            for (i in 0 until n) { for (c in 0 until 3) out[i * 4 + c] = byte(color.get(c * n + i)); out[i * 4 + 3] = byte(cover.get(i)) }
        }
    }

    override fun close() { memory?.close(); memory = null; empty.forEach { it.close() }; ratio.close(); session.close() }

    companion object {
        private const val THREADS = 4
        private const val NAME = "rvm_mobilenetv3_fp32.onnx"
        private const val SIZE = 14975696L
        private const val SHA = "88d4531297118f595bf2fd60f6f566aec2e559393802d1f436c380f0cbbd2828"
        private const val URL = "https://github.com/davnozdu/supertonic-android/releases/download/card-video-v1/$NAME"
        const val SIZE_MB = 15
        /** Готовые фоны: рисунки Skaz, у каждого вертикальный и горизонтальный вид. */
        val ROOMS = listOf("snowman" to "Снеговик", "street" to "Вечерняя улица", "fire" to "Камин и ёлка", "balloons" to "Шары", "garden" to "Весенний сад", "lights" to "Огоньки")
        const val OWN = "own"

        private fun file(ctx: Context) = File(File(ctx.applicationContext.noBackupFilesDir, "card_matte").apply { mkdirs() }, NAME)
        fun ready(ctx: Context) = file(ctx).length() == SIZE
        suspend fun download(ctx: Context, progress: (Int) -> Unit) {
            val target = file(ctx); val part = File(target.path + ".part")
            ResumableModelFile.fetch(URL, part, SIZE, SHA) { got, _ -> progress((got * 100 / SIZE).toInt()) }
            check(part.renameTo(target)) { "rename" }
        }

        /** Размер кадра для сети: короткая сторона 288, обе кратны 32. */
        fun size(w: Int, h: Int): Pair<Int, Int> {
            val long = (288.0 * maxOf(w, h) / minOf(w, h) / 32).roundToInt().coerceIn(9, 24) * 32
            return if (w <= h) 288 to long else long to 288
        }

        fun own(ctx: Context) = File(ctx.applicationContext.noBackupFilesDir, "card_room.jpg")
        /** Своя картинка: повёрнута как надо, не больше 2400 точек. */
        fun keepOwn(ctx: Context, uri: Uri) {
            @Suppress("DEPRECATION")
            val b = if (android.os.Build.VERSION.SDK_INT < 28) android.provider.MediaStore.Images.Media.getBitmap(ctx.contentResolver, uri) else android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(ctx.contentResolver, uri)) { d, info, _ ->
                d.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE; val k = 2400.0 / maxOf(info.size.width, info.size.height)
                if (k < 1) d.setTargetSize((info.size.width * k).toInt().coerceAtLeast(1), (info.size.height * k).toInt().coerceAtLeast(1))
            }
            val part = File(own(ctx).path + ".part"); part.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 92, it) }; b.recycle(); check(part.renameTo(own(ctx)))
        }

        /** Фон под кадр w×h: обрезан по середине до тех же сторон. */
        fun room(ctx: Context, key: String, w: Int, h: Int): Bitmap {
            val b = checkNotNull(if (key == OWN) BitmapFactory.decodeFile(own(ctx).path) else ctx.assets.open("card_rooms/${key}_${if (w <= h) "p" else "l"}.webp").use { BitmapFactory.decodeStream(it) }) { "room" }
            val k = maxOf(w.toFloat() / b.width, h.toFloat() / b.height); val cw = (w / k).toInt().coerceIn(1, b.width); val ch = (h / k).toInt().coerceIn(1, b.height)
            return Bitmap.createBitmap(b, (b.width - cw) / 2, (b.height - ch) / 2, cw, ch, Matrix().apply { postScale(minOf(1f, k), minOf(1f, k)) }, true).copy(Bitmap.Config.ARGB_8888, false)
        }

        /** Свет нового места чуть ложится на человека: в тёмном лесу лицо темнее, у камина теплее. */
        fun light(room: Bitmap): FloatArray {
            val s = Bitmap.createScaledBitmap(room, 16, 16, true); val m = FloatArray(3)
            for (y in 0 until 16) for (x in 0 until 16) { val p = s.getPixel(x, y); m[0] += (p shr 16 and 255) / 65280f; m[1] += (p shr 8 and 255) / 65280f; m[2] += (p and 255) / 65280f }
            return light(m)
        }
        fun light(mean: FloatArray): FloatArray {
            val all = (mean.sum() / 3).coerceAtLeast(0.02f); val bright = minOf(1f, 0.88f + 0.3f * all)
            return FloatArray(3) { Math.pow((mean[it] / all).coerceAtLeast(0.05f).toDouble(), 0.1).toFloat() * bright }
        }

        /** Один кадр видео на новом фоне, чтобы посмотреть до сборки. */
        fun preview(ctx: Context, video: File, key: String): Bitmap {
            val r = android.media.MediaMetadataRetriever()
            val shot = try { r.setDataSource(video.path); checkNotNull(r.getFrameAtTime(1_000_000, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)) { "frame" } } finally { r.release() }
            val (w, h) = size(shot.width, shot.height); val n = w * h
            val frame = Bitmap.createScaledBitmap(shot.copy(Bitmap.Config.ARGB_8888, false), w, h, true); val buffer = java.nio.ByteBuffer.allocate(n * 4)
            frame.copyPixelsToBuffer(buffer); val rgba = buffer.array(); val man = ByteArray(n * 4)
            // Первые кадры сеть только осматривается.
            CardMatte(ctx).use { m -> repeat(4) { m.next(rgba, w, h, man) } }
            val room = Bitmap.createScaledBitmap(room(ctx, key, w, h), w, h, true); val light = light(room); val back = IntArray(n); room.getPixels(back, 0, w, 0, 0, w, h)
            for (i in 0 until n) {
                val t = (((man[i * 4 + 3].toInt() and 255) / 255f - 0.25f) / 0.67f).coerceIn(0f, 1f); val a = t * t * (3 - 2 * t); var p = 0xff
                for (c in 0 until 3) {
                    val own = (rgba[i * 4 + c].toInt() and 255) * a + (man[i * 4 + c].toInt() and 255) * (1 - a)
                    p = p shl 8 or (own * light[c] * a + (back[i] shr (16 - c * 8) and 255) * (1 - a)).toInt().coerceIn(0, 255)
                }
                back[i] = p
            }
            return Bitmap.createBitmap(back, w, h, Bitmap.Config.ARGB_8888)
        }
    }
}
