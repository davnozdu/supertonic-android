package com.brahmadeo.supertonic.tts.ruaccent

import java.io.File
import java.nio.ByteBuffer

/** Байтовый BPE (GPT-2) кодировщика RUAccent 2.0. Работает на числах: байт → токен, пара токенов → слияние;
 * строк словаря в памяти нет (bpe.bin, 0,8 МБ). */
class AccentTokenizer(file: File) {
    val cls: Int
    val sep: Int
    private val bytes = IntArray(256)
    private val pairs: LongArray
    private val ranks: IntArray
    private val merged: IntArray
    private val cache = HashMap<String, IntArray>()

    init {
        val b = ByteBuffer.wrap(file.readBytes())
        require(b.getInt() == 0x52414231) { "RUAccent: чужой формат токенизатора" }
        cls = b.getInt(); sep = b.getInt(); val n = b.getInt()
        for (i in 0..255) bytes[i] = b.getInt()
        pairs = LongArray(n) { b.getLong() }; ranks = IntArray(n) { b.getInt() }; merged = IntArray(n) { b.getInt() }
    }

    /** Границы кусков GPT-2: сокращения, [пробел]буквы, [пробел]цифры, [пробел]знаки, пробелы. */
    internal fun split(text: String): List<String> {
        val out = ArrayList<String>(); var i = 0; val n = text.length
        while (i < n) {
            val c = CONTRACTIONS.firstOrNull { text.startsWith(it, i) }
            if (c != null) { out += c; i += c.length; continue }
            val j = if (text[i] == ' ' && i + 1 < n && !text[i + 1].isWhitespace()) i + 1 else i
            val ch = text[j]; var k = j
            if (ch.isLetter()) while (k < n && text[k].isLetter()) k++
            else if (ch.isDigit()) while (k < n && text[k].isDigit()) k++
            else if (!ch.isWhitespace()) while (k < n && !text[k].isWhitespace() && !text[k].isLetter() && !text[k].isDigit()) k++
            else {
                while (k < n && text[k].isWhitespace()) k++
                if (k < n) k--
                if (k == i) k = i + 1
            }
            out += text.substring(i, k); i = k
        }
        return out
    }

    private fun bpe(piece: String): IntArray = cache[piece] ?: run {
        val raw = piece.toByteArray(Charsets.UTF_8)
        var ids = IntArray(raw.size) { bytes[raw[it].toInt() and 255] }
        while (ids.size > 1) {
            var best = Int.MAX_VALUE; var at = -1; var to = 0
            for (i in 0 until ids.size - 1) {
                val m = pairs.binarySearch((ids[i].toLong() shl 32) or ids[i + 1].toLong())
                if (m >= 0 && ranks[m] < best) { best = ranks[m]; at = i; to = merged[m] }
            }
            if (at < 0) break
            val old = ids
            ids = IntArray(old.size - 1) { if (it < at) old[it] else if (it == at) to else old[it + 1] }
        }
        if (cache.size > 20_000) cache.clear()
        cache[piece] = ids
        ids
    }

    fun encode(text: String): List<Int> { val out = ArrayList<Int>(); for (p in split(text)) for (t in bpe(p)) out += t; return out }

    private companion object { val CONTRACTIONS = listOf("'s", "'t", "'re", "'ve", "'m", "'ll", "'d") }
}
