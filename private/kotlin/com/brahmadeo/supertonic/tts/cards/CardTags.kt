package com.brahmadeo.supertonic.tts.cards

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile

/** Название и авторы звуков внутри самого .m4a: открытку пересылают без сопроводительного текста, а CC BY просит имя автора.
 * MediaMuxer подписей не умеет. Звук не трогается: новый заголовок с подписями пишется в конец файла, старый становится пустым местом. */
object CardTags {
    fun write(file: File, tags: Map<String, String>) {
        RandomAccessFile(file, "rw").use { f ->
            var at = 0L; var moov = -1L; var size = 0L
            while (at + 8 <= f.length()) {
                f.seek(at)
                val short = f.readInt().toLong() and 0xffffffffL; val type = ByteArray(4).also(f::readFully).toString(Charsets.ISO_8859_1)
                val length = when (short) { 0L -> f.length() - at; 1L -> f.readLong(); else -> short }
                if (length < 8) return
                if (type == "moov") { moov = at; size = length }
                at += length
            }
            if (moov < 0 || at != f.length() || size > 16_000_000) return
            val old = ByteArray(size.toInt() - 8).also { f.seek(moov + 8); f.readFully(it) }
            // Сначала новый заголовок целиком, потом отмена старого: обрыв посередине не портит файл.
            f.seek(f.length()); f.write(box("moov", old + udta(tags)))
            f.seek(moov + 4); f.write("free".toByteArray())
        }
    }

    private fun udta(tags: Map<String, String>): ByteArray {
        val items = tags.filterValues { it.isNotBlank() }.map { (k, v) -> box(k, box("data", int(1) + int(0) + v.toByteArray())) }
        val hdlr = box("hdlr", int(0) + int(0) + "mdirappl".toByteArray() + ByteArray(9))
        return box("udta", box("meta", int(0) + hdlr + box("ilst", join(items))))
    }
    private fun join(parts: List<ByteArray>) = ByteArrayOutputStream().also { o -> parts.forEach(o::write) }.toByteArray()
    private fun int(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun box(type: String, body: ByteArray) = int(body.size + 8) + type.toByteArray(Charsets.ISO_8859_1) + body
}
