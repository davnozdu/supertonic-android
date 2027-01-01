package com.brahmadeo.supertonic.tts.cards

import android.content.Context
import com.brahmadeo.supertonic.tts.books.BookVoiceCatalog
import com.brahmadeo.supertonic.tts.books.BookVoiceRef
import com.brahmadeo.supertonic.tts.books.VoiceAge
import com.brahmadeo.supertonic.tts.books.VoiceGenderSettings
import com.brahmadeo.supertonic.tts.llm.LlmProviders
import com.brahmadeo.supertonic.tts.utils.AssetManager

/** Раздаёт голоса говорящим. Выбранный человеком голос читает первого; остальные подбираются по полу и возрасту. */
internal class CardCast(private val ctx: Context, private val salt: Int, private val language: String, private val notes: MutableCollection<String>,
                        private val stop: LlmProviders.CloudCancellation, private val sad: Boolean, private val cancelled: () -> Boolean) {
    private val taken = HashSet<String>()

    fun phone(script: CardScript, request: CardRequest): CardReader {
        val several = script.voices.distinct().size > 1
        if (language != "ru") return SystemReader(ctx, language, cancelled).also { if (several) notes += "На этом языке разными голосами читает только Fish Audio" }
        val base = request.copy(voice = if (request.voice.startsWith(FishAudio.PREFIX)) "" else request.voice, roles = request.roles && script.voices.all { it == null })
        val prefs = ctx.getSharedPreferences("SupertonicPrefs", 0)
        val selected = BookVoiceRef(AssetManager.getModelType(ctx), prefs.getString("selected_voice", "").orEmpty().removeSuffix(".json")).key
        val main = SkazReader(ctx, base, cancelled)
        taken.clear(); taken += base.voice.ifEmpty { selected }
        val lead = script.voices.firstOrNull()
        return cast(script, main, request) { who ->
            // Голос приложения подходит первому говорящему, если совпал пол, а возраст не особый.
            if (who == lead && (base.voice.isNotEmpty() || who.kind in plain && VoiceGenderSettings.gender(ctx, selected) == who.kind?.sex)) main
            else skaz(who)
        }
    }

    fun fish(script: CardScript, request: CardRequest, voice: FishAudio.Voice): CardReader {
        val mood = if (sad || request.kind == CardKind.TALE || request.kind == CardKind.TEXT) "" else CardTone.ENERGETIC.tag
        fun reader(v: FishAudio.Voice) = FishReader(ctx, v, language, stop, mood)
        val main = reader(voice)
        if (script.voices.all { it == null }) return main
        val all = try { FishAudio.voices(ctx, FishAudio.key(ctx), language) } catch (e: java.io.IOException) { throw FishAudio.Problem("Нет связи с Fish Audio") }
        val auto = request.voice.isEmpty(); val lead = script.voices.firstOrNull()
        taken.clear(); taken += voice.id
        return cast(script, main, request, ::reader) { who ->
            if (who == lead && (!auto || who.kind in plain && all.firstOrNull { it.id == voice.id }?.sex == who.kind?.sex)) main
            else {
                val fits = if (who.kind == null) all.filter { it.title.startsWith(who.name, true) } else {
                    val same = all.filter { !it.own && it.sex == who.kind.sex && it.id !in taken && (sad || !it.flat) }.sortedByDescending { "energetic" in it.tags }
                    val tags = when (who.kind) {
                        CardSpeaker.Kind.BOY, CardSpeaker.Kind.GIRL -> setOf("child"); CardSpeaker.Kind.GRANDPA, CardSpeaker.Kind.GRANDMA -> setOf("old")
                        CardSpeaker.Kind.LAD, CardSpeaker.Kind.LASS -> setOf("young"); else -> setOf("middle-aged")
                    }
                    same.filter { v -> v.tags.any { it in tags } }.ifEmpty { if (who.kind in plain) same else emptyList() }
                }
                pick(fits)?.let { taken += it.id; reader(it) } ?: (if (language == "ru") skaz(who) else null)
                    ?: (if (who.kind == null) null else all.firstOrNull { it.sex == who.kind.sex && !it.own && it.id !in taken })?.let { taken += it.id; reader(it) }
            }
        }
    }

    /** [fish]: чем читать голос Fish Audio, выбранный участнику; null — сервис выключен. */
    private fun cast(script: CardScript, main: CardReader, request: CardRequest, fish: ((FishAudio.Voice) -> CardReader)? = null, find: (CardSpeaker) -> CardReader?): CardReader {
        val readers = HashMap<CardSpeaker?, CardReader>(); readers[null] = main
        val people = request.people.associateBy { it.speaker }
        for (p in request.people) if (p.voice.isNotEmpty()) taken += p.voice.removePrefix(FishAudio.PREFIX)
        fun reader(who: CardSpeaker): CardReader? {
            val p = people[who]
            if (p != null && p.voice.isNotEmpty()) {
                val v = FishAudio.voice(ctx, p.voice)
                if (v != null) { if (fish != null) return fish(v); notes += "Fish Audio выключен: голос «${p.name}» подобран автоматически" }
                else if (language == "ru") return SkazReader(ctx, CardRequest(CardKind.TEXT, "", "", p.voice, false, false, false, ""), cancelled)
                else notes += "Образцы и голоса Skaz читают только по-русски"
            }
            // Имя без участника («[голос: Мама]») понятно по слову родства, иначе это имя голоса из списка.
            return find(who)?.takeIf { p == null } ?: find(CardSpeaker(p?.kind ?: CardPerson.guess(who.name), "", 0))
        }
        val list = script.voices.map { who -> readers.getOrPut(who) { reader(who!!) ?: main.also { notes += "Голоса «${who.label}» нет: прочитал основной" } } }
        return if (list.distinct().size == 1) list[0] else CastReader(list)
    }

    private fun skaz(who: CardSpeaker): CardReader? {
        val models = (listOf(AssetManager.getModelType(ctx), AssetManager.POCKET_MODEL) + BookVoiceRef.models.keys).distinct()
        val kind = who.kind
        val key = if (kind == null) BookVoiceCatalog.voices(ctx, models).firstOrNull { who.name.lowercase() in BookVoiceCatalog.label(ctx, it).lowercase() }
        else models.firstNotNullOfOrNull { model ->
            // Чужие голоса, сделанные по записи человека, сами не выбираются.
            val same = BookVoiceCatalog.voices(ctx, listOf(model)).filter { !BookVoiceRef.parse(it)!!.voice.startsWith("my_") && VoiceGenderSettings.gender(ctx, it) == kind.sex && it !in taken }
            pick(kind.ages.firstNotNullOfOrNull { age -> same.filter { VoiceAge.age(it) == age }.ifEmpty { null } }
                ?: if (kind in plain) same.filter { VoiceAge.age(it) == null } else emptyList())
        }
        return key?.let { taken += it; SkazReader(ctx, CardRequest(CardKind.TEXT, "", "", it, false, false, false, ""), cancelled) }
    }

    /** В одной открытке подбор постоянный, в разных — разный. */
    private fun <T> pick(from: List<T>): T? = from.takeIf { it.isNotEmpty() }?.let { it[Math.floorMod(salt, it.size)] }

    private companion object { val plain = setOf(CardSpeaker.Kind.MAN, CardSpeaker.Kind.WOMAN) }
}
