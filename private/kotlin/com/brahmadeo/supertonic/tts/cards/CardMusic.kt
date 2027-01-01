package com.brahmadeo.supertonic.tts.cards

import android.content.Context
import android.util.Log
import com.brahmadeo.supertonic.tts.utils.ResumableModelFile
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import java.io.File

/** Настоящая музыка под повод: записи Кевина Маклеода (CC BY 4.0), отобранные по описанию автора. Качается только та, что нужна. */
enum class CardTheme(val key: String, val label: String, val about: String) {
    NEW_YEAR("newyear", "новогодняя весёлая", "Новый год и Рождество, шумно и радостно"),
    WINTER("winter", "зимняя волшебная", "Новый год и Рождество, тепло и сказочно"),
    GRAND("grand", "торжественная", "юбилей, награда, официальный праздник"),
    PARTY("party", "застольная, лёгкий джаз", "тост, вечеринка, день рождения взрослого"),
    FUN("fun", "весёлая", "шутка, детский праздник, день рождения ребёнка"),
    ROMANCE("romance", "романтическая", "свадьба, годовщина, признание"),
    TENDER("tender", "нежное пианино", "личные тёплые слова, маме, рождение ребёнка"),
    WARM("warm", "тёплая гитара", "друзьям, благодарность, просто открытка"),
    OFFICIAL("official", "деловая, лёгкая", "коллегам, выпускной, работа"),
    TALE("tale", "сказочная", "сказка"),
    LULLABY("lullaby", "колыбельная", "на ночь, сон, покой"),
    SAD("sad", "печальная", "память, соболезнование, прощание");

    companion object {
        fun of(key: String) = entries.firstOrNull { it.key == key.trim().lowercase() }
        const val GRIEF = "соболезн|светлая память|скорб|похорон|поминк|умер(?!ен)|condolence|beileid"
        /** Описание словами: частые просьбы закрывают отобранные записи, поиск по чужим загрузкам — для остального. */
        fun described(text: String): CardTheme? {
            val t = text.lowercase()
            fun has(rx: String) = Regex(rx).containsMatchIn(t)
            return when {
                has("новогод|рождеств|christmas") -> NEW_YEAR; has("колыбель|lullaby") -> LULLABY; has("зим|снеж") -> WINTER
                has("груст|печаль|траур") -> SAD; has("свадеб|романт|любов") -> ROMANCE; has("торжеств|фанфар|марш") -> GRAND
                has("джаз|вечерин|застоль") -> PARTY; has("смешн|забав|шутлив|детск") -> FUN
                has("нежн|спокойн|тих|пианин|фортепиан|рояль|calm|piano") -> TENDER; has("т[её]пл|добр|солнеч|гитар") -> WARM
                else -> null
            }
        }
        /** Без облака: по прямым словам текста. */
        fun guess(text: String, kind: CardKind): CardTheme {
            val t = text.lowercase()
            fun has(rx: String) = Regex(rx).containsMatchIn(t)
            return when {
                kind == CardKind.TALE -> TALE
                has(GRIEF) -> SAD
                has("нов(ым|ого|ый|ому|ом) год|рождеств|new year|christmas|neues jahr|neuen jahr|weihnacht|nieuwjaar|kerst") -> NEW_YEAR
                has("свадьб|молодож|горько|wedding|hochzeit|bruiloft") -> ROMANCE
                has("юбиле") -> GRAND
                else -> of(kind.music) ?: WARM
            }
        }
        fun list() = entries.joinToString("; ") { "${it.key} — ${it.about}" }
    }
}

/** Место по английскому описанию модели. Порядок важен: гости у камина — это гости. */
internal object CardPlace {
    private val places = listOf(
        "guests" to "guest|party|banquet|celebrat|crowd|restaurant|cafe|toast|feast|wedding|chatter|festive table|dinner",
        "fire" to "fireplace|hearth|campfire|bonfire|crackling", "sea" to "\\bsea\\b|seaside|ocean|beach|waves",
        "winter" to "snow|winter|blizzard|frost", "garden" to "garden|birds|birdsong|meadow|spring|summer|\\bpark\\b").map { it.first to Regex(it.second) }
    fun of(prompt: String) = prompt.lowercase().let { p -> places.firstOrNull { it.second.containsMatchIn(p) }?.first }
}

internal object CardMusic {
    private const val BASE = "https://github.com/davnozdu/supertonic-android/releases/download/card-music-v1"
    private class Track(val theme: String, val file: String, val title: String, val size: Long, val sha: String)

    private fun tracks(ctx: Context) = ctx.assets.open("card_music.json").bufferedReader().use { JSONArray(it.readText()) }.let { a ->
        List(a.length()) { i -> a.getJSONObject(i).let { Track(it.getString("theme"), it.getString("file"), it.getString("title"), it.getLong("size"), it.getString("sha256")) } } }

    /** Запись и её подпись. Размер проверяется всегда, сумма — при скачивании. */
    fun find(ctx: Context, theme: CardTheme, salt: Int, online: Boolean, cancelled: () -> Boolean) = pick(ctx, theme.key, salt, online, cancelled)

    /** Долгая запись места для частых случаев: есть у каждого, без большой базы звуков. */
    fun bed(ctx: Context, place: String, salt: Int, online: Boolean, cancelled: () -> Boolean): Pair<File, String>? =
        CardPlace.of(place)?.let { pick(ctx, "bed_$it", salt, online, cancelled) }

    private fun pick(ctx: Context, key: String, salt: Int, online: Boolean, cancelled: () -> Boolean): Pair<File, String>? {
        val all = tracks(ctx).filter { it.theme == key }.ifEmpty { return null }
        val dir = File(ctx.filesDir, "card-music").apply { mkdirs() }
        fun ready(t: Track) = File(dir, t.file).takeIf { it.length() == t.size }
        fun credit(t: Track) = if (t.theme.startsWith("bed_")) "«${t.title}», Joseph SARDIN (bigsoundbank.com), CC0" else "«${t.title}», Kevin MacLeod (incompetech.com), CC BY 4.0, https://creativecommons.org/licenses/by/4.0/"
        val order = all.indices.map { all[Math.floorMod(salt + it, all.size)] }
        if (online) for (t in order.take(2)) {
            ready(t)?.let { return it to credit(t) }
            if (cancelled()) throw InterruptedException("cancelled")
            try {
                val part = File(dir, t.file + ".part")
                runBlocking { ResumableModelFile.fetch("$BASE/${t.file}", part, t.size, t.sha) { _, _ -> if (cancelled()) throw java.io.InterruptedIOException("cancelled") } }
                if (part.renameTo(File(dir, t.file))) return File(dir, t.file) to credit(t)
            } catch (e: Exception) { if (cancelled()) throw InterruptedException("cancelled"); Log.w("Cards", "music ${t.file}: ${e.javaClass.simpleName}") }
        }
        return order.firstNotNullOfOrNull { t -> ready(t)?.let { it to credit(t) } }
    }
}
