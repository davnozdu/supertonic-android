package com.brahmadeo.supertonic.tts.cards

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.brahmadeo.supertonic.tts.pocket.PocketCustomVoices
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Открытка на диске: files/cards/<id>/ с просьбой, итогом и одним .m4a. Пишется два раза: при создании и по окончании. */
data class Card(val id: String, val request: CardRequest, val state: String, val error: String = "", val file: String = "",
                val seconds: Int = 0, val credits: List<String> = emptyList(), val notes: List<String> = emptyList(),
                /** Читал голос, сделанный по образцу живого человека; об этом сказано в конце записи. */
                val sampleVoice: Boolean = false) {
    val video get() = file.endsWith(".mp4")
    val mime get() = if (video) "video/mp4" else "audio/mp4"
}

/** Причина, которую можно показать человеку; прочие ошибки остаются в журнале. */
class CardProblem(message: String) : Exception(message)

object CardStore {
    const val QUEUED = "queued"; const val DONE = "done"; const val ERROR = "error"; const val CANCELLED = "cancelled"
    private val ID = Regex("[0-9]{13}")
    private var last = 0L

    private fun root(ctx: Context) = File(ctx.filesDir, "cards")
    fun dir(ctx: Context, id: String): File { require(ID.matches(id)) { "Неверный номер" }; return File(root(ctx), id) }

    @Synchronized fun create(ctx: Context, request: CardRequest): Card {
        last = maxOf(System.currentTimeMillis(), last + 1)
        return Card(last.toString(), request, QUEUED).also { save(ctx, it) }
    }

    /** Открытка из живой записи: файл [take] переезжает в её папку и удаляется вместе с ней. */
    fun create(ctx: Context, request: CardRequest, take: File): Card {
        val id = synchronized(this) { last = maxOf(System.currentTimeMillis(), last + 1); last.toString() }
        val dir = dir(ctx, id).apply { mkdirs() }; val name = "take." + take.extension
        try { if (!take.renameTo(File(dir, name))) { take.copyTo(File(dir, name), true); take.delete() }; return Card(id, request.copy(recording = name), QUEUED).also { save(ctx, it) } }
        catch (e: Exception) { dir.deleteRecursively(); throw e }
    }
    /** Запись, из которой открытку ещё не собрали. */
    fun draft(ctx: Context, extension: String) = File(root(ctx), "new").apply { mkdirs(); listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 24 * 3600_000L }?.forEach { it.delete() } }.let { File(it, "${System.currentTimeMillis()}.$extension") }

    fun save(ctx: Context, card: Card) {
        val dir = dir(ctx, card.id).apply { mkdirs() }
        val part = File(dir, "card.json.part")
        part.writeText(JSONObject().put("request", card.request.json()).put("state", card.state).put("error", card.error).put("file", card.file)
            .put("seconds", card.seconds).put("credits", JSONArray(card.credits)).put("notes", JSONArray(card.notes)).put("sample_voice", card.sampleVoice).toString())
        check(part.renameTo(File(dir, "card.json"))) { "Не удалось сохранить открытку" }
    }

    fun load(ctx: Context, id: String): Card? {
        if (!ID.matches(id)) return null
        return runCatching {
            val o = JSONObject(File(dir(ctx, id), "card.json").readText())
            fun strings(key: String) = o.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
            Card(id, CardRequest.of(o.getJSONObject("request")), o.getString("state"), o.optString("error"), o.optString("file"),
                o.optInt("seconds"), strings("credits"), strings("notes"), o.optBoolean("sample_voice"))
        }.getOrNull()
    }

    fun list(ctx: Context): List<Card> = root(ctx).list()?.filter { ID.matches(it) }?.sortedDescending()?.mapNotNull { load(ctx, it) }.orEmpty()

    fun audio(ctx: Context, card: Card): File? = card.file.takeIf { it.isNotEmpty() && File(it).name == it }?.let { File(dir(ctx, card.id), it) }?.takeIf { it.isFile && it.length() > 0 }
    fun uri(ctx: Context, card: Card): Uri? = audio(ctx, card)?.let { FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", it) }
    fun delete(ctx: Context, id: String, /** Участники открытки, которую сейчас правят. */ editing: List<CardPerson> = emptyList()) {
        if (!ID.matches(id)) return
        val own = load(ctx, id)?.request?.let(::samples).orEmpty()
        dir(ctx, id).deleteRecursively()
        // Образец живёт, пока он нужен хоть одной открытке.
        (own - kept(ctx) - editing.map { it.voice.substringAfter("::") }.toSet()).forEach { PocketCustomVoices.delete(ctx, it) }
    }
    /** От кого быстрые поздравления: имя, пол и голос. Задаётся один раз. */
    fun me(ctx: Context): CardPerson? = ctx.getSharedPreferences("SupertonicPrefs", 0).getString(ME, null)?.let { runCatching { CardPerson.of(JSONArray(it)).firstOrNull() }.getOrNull() }
    fun setMe(ctx: Context, p: CardPerson?) = ctx.getSharedPreferences("SupertonicPrefs", 0).edit().apply { if (p == null) remove(ME) else putString(ME, JSONArray(listOf(p.json())).toString()) }.apply()
    private const val ME = "card_me"
    private fun kept(ctx: Context) = list(ctx).flatMapTo(HashSet()) { samples(it.request) }.apply { me(ctx)?.let { add(it.voice.substringAfter("::")) } }
    private fun samples(r: CardRequest) = (r.people.map { it.voice } + r.voice).map { it.substringAfter("::") }.filter(PocketCustomVoices::isCard).toSet()
    /** Открытки живут 60 дней со дня последней сборки: нужную человек сохраняет сам. */
    const val KEEP_DAYS = 60
    fun days(ctx: Context, id: String): Int = ((System.currentTimeMillis() - File(dir(ctx, id), "card.json").lastModified()) / 86_400_000L).toInt()
    /** Готовые и неудавшиеся старше [days] дней; то, что собирается, не трогается. */
    fun older(ctx: Context, days: Int) = list(ctx).filter { c -> CardJobs.state(c).let { it == DONE || it == ERROR || it == CANCELLED } && File(dir(ctx, c.id), "card.json").lastModified().let { it > 0 && System.currentTimeMillis() - it >= days * 86_400_000L } }
    fun expire(ctx: Context) = older(ctx, KEEP_DAYS).forEach { delete(ctx, it.id) }
    /** Образцы, записанные для открытки, которую так и не собрали. */
    fun sweep(ctx: Context) = PocketCustomVoices.sweepCards(ctx, kept(ctx), 24 * 3600_000L)

    /** Имя файла видит получатель: название открытки без знаков, которые не любят файловые системы. */
    fun fileName(title: String, video: Boolean = false) = title.replace(Regex("[^\\p{L}\\p{N} _-]"), " ").replace(Regex("\\s+"), " ").trim().take(60).ifEmpty { "Открытка" } + if (video) ".mp4" else ".m4a"
}
