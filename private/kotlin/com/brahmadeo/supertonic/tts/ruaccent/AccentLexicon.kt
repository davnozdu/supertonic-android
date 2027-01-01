package com.brahmadeo.supertonic.tts.ruaccent

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** Словарь однозначных форм RUAccent 2.0 (3,37 млн) в 14 МБ: отсортированные слова блоками по 32 с общими
 * префиксами, файл отображается в память. Собирает private/tools/ruaccent2/pack.py. Ключ — строчными, ё → е. */
class AccentLexicon(file: File) {
    /** [stress]: номер ударной буквы; [yo]: номера букв, которые на самом деле ё. */
    class Entry(val stress: Int, val yo: IntArray)

    private val map: ByteBuffer = RandomAccessFile(file, "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()) }
    private val blocks: Int
    private val count: Int
    private val base: Int

    init {
        require(map.getInt(0) == 0x52414431) { "RUAccent: чужой формат словаря" }
        count = map.getInt(4); blocks = map.getInt(8); base = 12 + blocks * 4
    }

    private fun encode(word: String): ByteArray? {
        if (word.isEmpty() || word.length > 120) return null
        val out = ByteArray(word.length)
        for (i in word.indices) {
            val c = word[i]
            out[i] = when { c in 'а'..'я' -> (c - 'а' + 1).toByte(); c == 'ё' -> 6; c == '-' -> 33; else -> return null }
        }
        return out
    }

    /** Первое слово блока против [key]. */
    private fun compareFirst(block: Int, key: ByteArray): Int {
        var p = base + map.getInt(12 + block * 4)
        var n = map.get(p++).toInt() and 15
        if (n == 15) n = map.get(p++).toInt() and 255
        for (i in 0 until minOf(n, key.size)) { val d = map.get(p + i) - key[i]; if (d != 0) return d }
        return n - key.size
    }

    fun lookup(word: String): Entry? {
        val key = encode(word) ?: return null
        var lo = 0; var hi = blocks - 1
        while (lo < hi) { val mid = (lo + hi + 1) ushr 1; if (compareFirst(mid, key) <= 0) lo = mid else hi = mid - 1 }
        var p = base + map.getInt(12 + lo * 4)
        val current = ByteArray(256); var length: Int
        repeat(minOf(32, count - lo * 32)) {
            val head = map.get(p++).toInt() and 255
            var prefix = head ushr 4; var suffix = head and 15
            if (prefix == 15) prefix = map.get(p++).toInt() and 255
            if (suffix == 15) suffix = map.get(p++).toInt() and 255
            for (i in 0 until suffix) current[prefix + i] = map.get(p++)
            length = prefix + suffix
            val value = map.get(p++).toInt() and 255
            var stress = value and 127; var yo = NONE
            if (value == 0x7F) { stress = map.get(p++).toInt(); yo = IntArray(map.get(p++).toInt()) { map.get(p++).toInt() } }
            else if (value >= 128) yo = intArrayOf(stress)
            if (length == key.size && key.indices.all { current[it] == key[it] }) return Entry(stress, yo)
        }
        return null
    }

    private companion object { val NONE = IntArray(0) }
}
