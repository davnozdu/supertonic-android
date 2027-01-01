package com.brahmadeo.supertonic.tts.bridge

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Что и докуда дочитали по просьбе другой программы: сказка, книга, голос, место, последние строки. Пишется на паузе и
 * в конце, не чаще. Место [place] понимает только та читалка, что его прислала (у KOReader это XPointer). */
object ReadingJournal {
    const val MAX = 60
    private const val TEXT = 3000
    private val FIELDS = mapOf("id" to 200, "file" to 1000, "title" to 300, "author" to 200, "voice" to 260, "place" to 1000, "state" to 20)
    private fun file(ctx: Context) = File(ctx.noBackupFilesDir, "reading-journal.json")

    @Synchronized fun all(ctx: Context): List<JSONObject> = parse(runCatching { file(ctx).readText() }.getOrDefault(""))
    fun parse(json: String): List<JSONObject> = runCatching { JSONArray(json).let { a -> List(a.length()) { a.getJSONObject(it) } } }.getOrDefault(emptyList())

    @Synchronized fun save(ctx: Context, said: JSONObject, reader: String): JSONObject? {
        val list = all(ctx); val made = merged(list, said, reader, System.currentTimeMillis()) ?: return null
        val part = File(file(ctx).path + ".part"); part.writeText(JSONArray(made).toString()); if (!part.renameTo(file(ctx))) part.delete()
        return made.first()
    }
    @Synchronized fun forget(ctx: Context, said: JSONObject): Boolean {
        val list = all(ctx); val left = if (said.length() == 0) emptyList() else find(list, said)?.let { list - it } ?: return false
        if (left.isEmpty()) file(ctx).delete() else file(ctx).writeText(JSONArray(left).toString()); return true
    }

    /** Новая запись первой; та же книга не двоится. null: нечем отличить книгу. */
    internal fun merged(list: List<JSONObject>, said: JSONObject, reader: String, now: Long): List<JSONObject>? {
        val old = if (listOf("id", "file", "title").any { said.optString(it).isNotEmpty() }) find(list, said) else null; val o = JSONObject()
        for ((k, n) in FIELDS) (if (said.has(k)) said.optString(k) else old?.optString(k).orEmpty()).take(n).takeIf { it.isNotEmpty() }?.let { o.put(k, it) }
        if (!o.has("id") && !o.has("file") && !o.has("title")) return null
        o.put("percent", said.optInt("percent", old?.optInt("percent") ?: 0).coerceIn(0, 100)).put("reader", reader).put("at", now)
        val text = if (said.has("text")) said.optString("text") else old?.optString("text").orEmpty(); if (text.isNotEmpty()) o.put("text", text.takeLast(TEXT))
        return (listOf(o) + list.filter { it !== old }).take(MAX)
    }
    /** По номеру сказки, затем по файлу, затем по названию; пустая просьба — последнее чтение. */
    internal fun find(list: List<JSONObject>, by: JSONObject): JSONObject? {
        for (k in listOf("id", "file", "title")) { val v = by.optString(k); if (v.isNotEmpty()) return list.firstOrNull { it.optString(k).equals(v, k == "title") } ?: if (k == "title") null else continue }
        return if (listOf("id", "file", "title").any { by.optString(it).isNotEmpty() }) null else list.firstOrNull()
    }
}
