package com.brahmadeo.supertonic.tts.cards

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import com.brahmadeo.supertonic.tts.ambience.*
import com.brahmadeo.supertonic.tts.books.EventKinds
import com.brahmadeo.supertonic.tts.utils.StreamingPcmResampler
import org.json.JSONObject
import java.io.File

/** Музыка и звуки открытки: из того, что уже есть на телефоне и включено в «Фоновой музыке», затем Freesound, если он
 * включён. Последним, как в аудиоспектакле, работает встроенный генератор: для меток и фона места, если его модель скачана. */
internal class CardSounds(private val ctx: Context, private val salt: Int, private val cancelled: () -> Boolean) : AutoCloseable {
    private var generator: Sa3Generator? = null
    private val online: Boolean
    private val metered: Boolean
    val credits = LinkedHashSet<String>()
    private val events = HashMap<String, CardClip?>()
    private val cues = HashMap<Cue, CardClip?>()

    init {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        online = runCatching { cm.activeNetwork != null }.getOrDefault(false)
        metered = runCatching { cm.isActiveNetworkMetered }.getOrDefault(true)
    }

    fun music(scene: CardDesign.Scene): List<CardClip> {
        CardTheme.of(scene.music)?.let { theme ->
            CardMusic.find(ctx, theme, salt, online, cancelled)?.let { (file, credit) -> clip(file, 120.0, -19.5, false, credit)?.let { return listOf(it) } }
        }
        // Настроение без инструмента и темпа: подходящая музыка другим инструментом лучше тишины.
        val files = listOf(scene.music.takeIf { CardTheme.of(it) == null }.orEmpty(), "${scene.mood} instrumental music").filter { it.isNotBlank() }.firstNotNullOfOrNull { prompt ->
            (0..1).mapNotNull { search("music") { MusicBank.find(ctx, prompt, salt + it, online, cancelled, recorded = true) } }.distinctBy { it.path }.ifEmpty { null }
        }.orEmpty()
        return files.mapNotNull { clip(it, 60.0, -19.5, false) }
    }

    /** [lead]: музыки нет, фон ведёт запись сам. */
    fun place(prompt: String, lead: Boolean): List<CardClip> {
        val lufs = if (lead) -26.0 else -33.0
        if (prompt.isBlank()) return emptyList()
        CardMusic.bed(ctx, prompt, salt, online, cancelled)?.let { (file, credit) -> clip(file, 120.0, lufs, false, credit)?.let { return listOf(it) } }
        val file = search("scene") {
            (if (bank("scenes")) OpenSoundBank.sceneOne(ctx, prompt, cancelled) else null)
                ?: CloudBank.find(ctx, "scene", "", prompt)
                ?: FreesoundBank.find(ctx, "", prompt, false, online, cancelled)
        }
        return listOfNotNull(if (file != null) clip(file, 90.0, lufs, false) else made(prompt, prompt, 30f, lufs, false))
    }

    fun event(e: CardDesign.Event): CardClip? {
        val kind = EventKinds.resolve(e.kind) ?: e.kind.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')
        return events.getOrPut("$kind|${e.sound}") {
            val file = search("event") {
                (if (bank("events")) OpenSoundBank.events(ctx, kind, e.sound, cancelled).firstOrNull() else null)
                    ?: (if (SoundBank.legacyOn(ctx) && !HumanReactions.contains(kind, e.sound)) SoundBank.all(ctx, kind, e.sound, cancelled).firstOrNull() else null)
                    ?: CloudBank.find(ctx, "event", kind, e.sound)
                    ?: FreesoundBank.find(ctx, kind, e.sound, true, online, cancelled)
            }
            file?.let { clip(it, 8.0, -22.0, true) }
        }
    }

    /** Звук метки: громче события, потому что ради него диктор замолчал. */
    fun cue(cue: Cue): CardClip? = cues.getOrPut(cue) {
        (if (cue in CardCue.exact) exact(cue) else null) ?: cue.kinds.firstNotNullOfOrNull { event(CardDesign.Event(0, "", it, cue.sound)) }
            // Смех и крики — только настоящие записи: у генератора они выходят жуткими.
            ?: (if (HumanReactions.contains(cue.kinds[0], cue.sound)) null else made(cue.kinds[0], cue.sound, cue.seconds.coerceIn(3f, 8f), -22.0, true))
        ?.let { CardClip(it.pcm, it.gain * CardMixer.db(3.0)) }
    }

    /** Мимо открытой базы: точный клип нашей, а голоса людей — настоящая запись из сети. */
    private fun exact(cue: Cue): CardClip? = search("cue") {
        val kind = cue.kinds[0]
        if (HumanReactions.contains(kind, cue.sound)) CloudBank.find(ctx, "event", kind, cue.sound) ?: FreesoundBank.find(ctx, kind, cue.sound, true, online, cancelled)
        else if (SoundBank.legacyOn(ctx)) SoundBank.own(ctx, kind).firstOrNull() else null
    }?.let { clip(it, 8.0, -22.0, true) }

    /** По мобильной сети ничего большого: только база, которая уже скачана. */
    private fun bank(channel: String) = OpenSoundBank.enabled(ctx, channel) && (!metered || OpenSoundBank.downloaded(ctx, channel) > 0)

    private fun search(what: String, find: () -> File?): File? = try { find() } catch (e: InterruptedException) { throw e } catch (e: Exception) {
        Log.w("Cards", "$what: ${e.javaClass.simpleName}"); null
    }

    private fun clip(file: File, seconds: Double, lufs: Double, short: Boolean, credit: String? = null): CardClip? {
        val (pcm, rate) = search("decode") { file }?.let { ClipLevel.stereo(it, seconds, cancelled) } ?: return null
        return level(pcm, rate, lufs, short)?.also { if (credit != null) credits += credit else credit(file) }
    }

    private fun level(pcm: FloatArray, rate: Int, lufs: Double, short: Boolean): CardClip? {
        val measured = if (short) Loudness.momentaryMax(pcm, rate) else Loudness.integrated(pcm, rate)
        if (!measured.isFinite()) return null
        return CardClip(resample(pcm, rate), CardMixer.db((lufs - measured).coerceIn(-40.0, 18.0)))
    }

    /** Генератор: на процессоре, 3–8 с на звук. Занят книгой или мало памяти — без звука, открытка не ждёт. */
    private fun made(kind: String, prompt: String, seconds: Float, lufs: Double, short: Boolean): CardClip? {
        if (!AmbienceModel.ready(ctx) || AmbienceModel.busy) return null
        val memory = android.app.ActivityManager.MemoryInfo().also { ctx.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(it) }
        if (generator == null && (memory.lowMemory || memory.availMem < 2_000_000_000L)) { Log.i("Cards", "no memory for the generator"); return null }
        return try {
            val pcm = AmbienceModel.exclusive {
                val g = generator ?: Sa3Generator(AmbienceModel.root(ctx), 4).also { generator = it }
                g.generate(prompt, seconds, (prompt.hashCode() + salt).toLong(), cancelled).pcm
            }
            if (short && EventTone.brokenPcm(pcm, CardMixer.RATE, kind, prompt)) null
            else level(pcm, CardMixer.RATE, lufs, short)?.also { credits += GENERATED; Log.i("Cards", "generated: $prompt") }
        } catch (e: InterruptedException) { throw e } catch (e: Exception) { Log.w("Cards", "generator: ${e.javaClass.simpleName}"); null }
    }

    override fun close() { generator?.close(); generator = null }

    private fun resample(pcm: FloatArray, rate: Int): ShortArray {
        fun s(x: Float) = (x.coerceIn(-1f, 1f) * 32767f).toInt()
        if (rate == CardMixer.RATE) return ShortArray(pcm.size) { s(pcm[it]).toShort() }
        val sides = (0..1).map { c ->
            val bytes = ByteArray(pcm.size)
            for (i in 0 until pcm.size / 2) { val v = s(pcm[i * 2 + c]); bytes[i * 2] = v.toByte(); bytes[i * 2 + 1] = (v shr 8).toByte() }
            StreamingPcmResampler(rate, CardMixer.RATE).let { r -> CardVoice.shorts(r.feed(bytes) + r.finish()) }
        }
        return ShortArray(minOf(sides[0].size, sides[1].size) * 2) { sides[it and 1][it shr 1] }
    }

    /** Открытку пересылают, а записи с лицензией CC BY требуют имени автора. */
    private fun credit(file: File) {
        val book = File(file.parentFile, SoundCredits.FILE).takeIf { it.isFile }
        val c = book?.let { runCatching { JSONObject(it.readText()).optJSONObject(file.name) }.getOrNull() }
            ?: TemperamentBank.credit(ctx, file) ?: SoundCredits.of(ctx, file)
        val made = c?.optString("origin") == "generated" || c == null && (SoundBank.isBankFile(ctx, file) || file.parentFile?.name == "music-generated")
        if (made) credits += GENERATED
        else if (c != null && c.optString("title").isNotBlank())
            credits += "«${c.optString("title")}», ${c.optString("author")}, ${CardText.license(c.optString("license"))}, ${c.optString("url")}".trim()
    }

    private companion object { const val GENERATED = "Часть звука создана Stable Audio (Powered by Stability AI)" }
}
