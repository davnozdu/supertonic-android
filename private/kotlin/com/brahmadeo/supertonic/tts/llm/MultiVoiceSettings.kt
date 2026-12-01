package com.brahmadeo.supertonic.tts.llm

import android.content.Context
import com.brahmadeo.supertonic.tts.utils.AssetManager

object MultiVoiceSettings {
    private fun key(ctx: Context, role: VoiceRole) = "multi_voice_${AssetManager.getModelType(ctx)}_${role.name.lowercase()}"
    fun selected(ctx: Context, role: VoiceRole): String {
        val voices = AssetManager.russianVoices(ctx)
        val p = ctx.getSharedPreferences("SupertonicPrefs", 0)
        val configured = p.getString(key(ctx, role), "").orEmpty()
        if (configured in voices) return configured
        val current = p.getString("selected_voice", "").orEmpty().removeSuffix(".json")
        val author = p.getString(key(ctx, VoiceRole.AUTHOR), "").orEmpty().takeIf { it in voices } ?: current
        return VoiceRoleDefaults.select(AssetManager.getModelType(ctx), role, author, voices)
    }
    /** The author's voice is also the main voice of the model (MyTTS screen, «MyTTS Один голос»), and back. */
    fun save(ctx: Context, role: VoiceRole, voice: String) {
        require(voice in AssetManager.russianVoices(ctx))
        ctx.getSharedPreferences("SupertonicPrefs", 0).edit().putString(key(ctx, role), voice)
            .apply { if (role == VoiceRole.AUTHOR) putString("selected_voice", "$voice.json") }.apply()
        com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache.clear()
    }
    /** «Голос заголовков глав»: заголовок («Глава вторая.», «Часть первая», «Пролог», «IV») читает свой постоянный
     * голос, а не та роль, которую угадала разметка короткой фразы (то мужчина, то женщина). По умолчанию —
     * голос-рассказчик пака, не занятый автором; иначе голос, не занятый ролями. */
    private fun headingKey(ctx: Context) = "multi_voice_${AssetManager.getModelType(ctx)}_heading"
    fun headingVoice(ctx: Context): String {
        val voices = AssetManager.russianVoices(ctx)
        val configured = ctx.getSharedPreferences("SupertonicPrefs", 0).getString(headingKey(ctx), "").orEmpty()
        if (configured in voices) return configured
        val roles = VoiceRole.entries.map { selected(ctx, it) }.toSet()
        val author = selected(ctx, VoiceRole.AUTHOR)
        return voices.firstOrNull { it != author && com.brahmadeo.supertonic.tts.books.VoiceAge.age(it) == "narrator" }
            ?: voices.firstOrNull { it !in roles } ?: author
    }
    fun saveHeading(ctx: Context, voice: String) {
        require(voice in AssetManager.russianVoices(ctx))
        ctx.getSharedPreferences("SupertonicPrefs", 0).edit().putString(headingKey(ctx), voice).apply()
        com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache.clear()
    }

    private val ordinalWord = "[\\p{L}\\u0301]+(?:а\\u0301?я|о\\u0301?й|и\\u0301?й|ы\\u0301?й|о\\u0301?е|ь\\u0301?я|ь\\u0301?е)"
    private val heading = Regex("^\\s*((?:(?:[ГгЧчКкТтРр][\\p{L}\\u0301]{0,6})\\s+(?:[IVXLCDM]{1,8}|\\d{1,3}|$ordinalWord(?:\\s+$ordinalWord)?)|[Пп]ро\\u0301?лог|[Ээ]\\u0301?пило\\u0301?г|[IVXLCDM]{1,8})\\.?)(?=\\s|$)")
    private val headingWords = setOf("глава", "часть", "книга", "том", "раздел")

    /** «Пауза после заголовка главы», ms (0 — none; default 1.5 s): «Глава вторая» — a breath — then the text. */
    const val HEADING_PAUSE = "chapter_heading_pause_ms"
    fun headingPauseMs(ctx: Context) = ctx.getSharedPreferences("SupertonicPrefs", 0).getInt(HEADING_PAUSE, 1500).coerceIn(0, 5000)
    /** The heading at the start of [text] and the rest, or null. Only what the book's layout marks: a heading word
     * with a number or an ordinal («Глава вторая.», «Часть 2»), «Пролог», «Эпилог» or a bare Roman numeral. */
    fun splitHeading(text: String): Pair<String, String>? {
        val m = heading.find(text) ?: return null
        val head = m.groupValues[1]
        val first = head.trim().substringBefore(' ').replace("\u0301", "").lowercase()
        val roman = Regex("[IVXLCDM]{1,8}\\.?").matches(head.trim())
        if (!roman && first !in headingWords && !first.startsWith("пролог") && !first.startsWith("эпилог")) return null
        val end = m.range.first + m.groupValues[0].length
        return text.substring(0, end) to text.substring(end)
    }

    /** All synthesis paths share the same validated segmentation and voice selection. */
    fun parts(ctx: Context, text: String, plan: List<VoiceRoleText>, fallbackStyle: String): List<Pair<String, String>> =
        routes(ctx, text, plan, fallbackStyle).map { it.text to it.style }

    /** A piece of text, its voice file and whether it is a character's line (not the author / narrator / «я»): only
     * those get the room's reverb («Акустика помещения»). */
    data class Route(val text: String, val style: String, val dialogue: Boolean,
                     /** «Аудиоспектакль»: how this piece is delivered and where on the stage it sounds ([VoiceEffects]). */
                     val delivery: VoiceEffects.Delivery = VoiceEffects.Delivery.NORMAL, val pan: Float = 0f,
                     /** Posture/distance/identity for the headphone scene (a character who stood up, came closer). */
                     val stage: VoiceEffects.Stage? = null,
                     /** A chapter heading («Глава вторая»): a pause follows it ([headingPauseMs]). */
                     val heading: Boolean = false)
    /** [live]: the piece is about to sound (the reader's request, the player), not prepared ahead — only then the
     * dialogue turn-taking of unnamed speakers advances ([VoiceEffects.Turns]). */
    fun routes(ctx: Context, text: String, plan: List<VoiceRoleText>, fallbackStyle: String, live: Boolean = false, owner: String = "ahead"): List<Route> {
        if (!AssetManager.isRussianModel(ctx) || !LlmSettings.multiVoiceEnabled(ctx)) return listOf(Route(text, fallbackStyle, false))
        val parts = VoiceRolePlan.safe(text, plan)
        val remarks = VoiceEffects.remarks(ctx); val inner = VoiceEffects.inner(ctx); val stereo = VoiceEffects.stereo(ctx)
        val dialogueParagraph = text.trimStart().firstOrNull()?.let { it == '—' || it == '–' || it == '-' } == true
        val speechShare = parts.filter { it.role != VoiceRole.AUTHOR }.sumOf { it.text.length }.toFloat() / text.length.coerceAtLeast(1)
        fun deliveryOf(i: Int): VoiceEffects.Delivery {
            val part = parts[i]
            if (part.role == VoiceRole.AUTHOR) return VoiceEffects.Delivery.NORMAL
            // The remark after the line («— Тише, — прошептал он»), else the one before it («…прошептал он: — Тише»).
            val remark = parts.getOrNull(i + 1)?.takeIf { it.role == VoiceRole.AUTHOR }?.text
                ?: parts.getOrNull(i - 1)?.takeIf { it.role == VoiceRole.AUTHOR }?.text.orEmpty()
            val byRemark = VoiceEffects.ofRemark(remark, inner, remarks)
            if (byRemark != VoiceEffects.Delivery.NORMAL) return byRemark
            // A character's text that is not a dialogue line and fills the paragraph: a letter, a note, a document.
            if (inner && !dialogueParagraph && speechShare > 0.8f) return VoiceEffects.Delivery.LETTER
            return VoiceEffects.Delivery.NORMAL
        }
        val scope = VoiceEffects.scope(ctx, owner)
        val scene = com.brahmadeo.supertonic.tts.books.BookMatcher.recognised.value?.let { pos ->
            when (val found = com.brahmadeo.supertonic.tts.books.BookLibrary.scenes(ctx, pos.book)?.find(text, emptyList())) {
                is com.brahmadeo.supertonic.tts.books.SceneIndex.At -> found.location.id
                com.brahmadeo.supertonic.tts.books.SceneIndex.Outside -> "outdoor"
                else -> null
            }
        }
        val turns = VoiceEffects.Turns.begin(live, scope, scene ?: "unchanged")
        // The characters of the chapter: a movement in the author's text («Анна подошла к окну») is theirs.
        val cast by lazy {
            com.brahmadeo.supertonic.tts.books.BookMatcher.recognised.value?.let { pos ->
                com.brahmadeo.supertonic.tts.books.BookLibrary.get(ctx, pos.book)?.castOf(pos.section)?.characters }.orEmpty()
        }
        var lastSpeakerHere: String? = null
        val routed = parts.mapIndexed { index, part ->
            // A recognised character of a prepared book has its own voice; otherwise the role's voice («прочие»).
            val mixedFile = part.voice?.let { com.brahmadeo.supertonic.tts.books.BookVoiceCatalog.file(ctx, it) }
            val voice = part.voice?.takeIf { it in AssetManager.russianVoices(ctx) } ?: selected(ctx, part.role)
            val file = mixedFile ?: AssetManager.voiceFile(ctx, voice)
            com.brahmadeo.supertonic.tts.utils.DiagLog.i("MultiVoice", "Route role=${part.role} character=${part.character} voice=${file.parentFile?.name}/${file.name} source=${SpeechTextTrace.fingerprint(part.text)}")
            val delivery = deliveryOf(index)
            if (stereo && part.role == VoiceRole.AUTHOR) turns.motion(part.text, lastSpeakerHere, cast)
            // A thought sounds inside the listener's head (centre, dry), not from the character's place in the room.
            val placed = stereo && part.role != VoiceRole.AUTHOR && delivery != VoiceEffects.Delivery.THOUGHT
            // The remark of this line («— шепнула она ему на ухо», «— крикнула мать из кухни») says how it sounds.
            val remark = parts.getOrNull(index + 1)?.takeIf { it.role == VoiceRole.AUTHOR }?.text
                ?: parts.getOrNull(index - 1)?.takeIf { it.role == VoiceRole.AUTHOR }?.text.orEmpty()
            val line = if (placed) VoiceEffects.Turns.lineMove(remark) else null
            val pan = if (placed) (if (part.character == null) turns.unnamed(ctx, part.role.name, line)
                else turns.named(ctx, part.character, VoiceEffects.pan(ctx, part.character), line)) else 0f
            if (placed) lastSpeakerHere = turns.speaker
            Route(part.text, if (file.isFile) file.absolutePath else fallbackStyle, part.role != VoiceRole.AUTHOR,
                delivery, pan, if (placed) turns.lastStage else null)
        }
        turns.end()
        // A chapter heading at the start is read by the heading voice, the rest as marked.
        val first = routed.firstOrNull() ?: return routed
        val (head, rest) = splitHeading(first.text) ?: return routed
        val file = AssetManager.voiceFile(ctx, headingVoice(ctx))
        val headRoute = Route(head, if (file.isFile) file.absolutePath else first.style, false, heading = true)  // in the middle, plain
        return listOf(headRoute) + (if (rest.isBlank()) emptyList() else listOf(first.copy(text = rest))) + routed.drop(1)
    }
}
