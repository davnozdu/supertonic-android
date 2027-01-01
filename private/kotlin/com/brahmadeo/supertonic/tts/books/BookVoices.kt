package com.brahmadeo.supertonic.tts.books

import android.content.Context
import com.brahmadeo.supertonic.tts.llm.MultiVoiceSettings
import com.brahmadeo.supertonic.tts.llm.VoiceRole
import com.brahmadeo.supertonic.tts.utils.AssetManager

/** Voices of a prepared book from the installed model ([BookVoiceAssign]): the narrator first (the multi-voice
 * narrator voice, it reads most of the text), then main characters, then the «прочие» from what is left.
 * Any of them can be chosen by hand on the books screen (per book and model); that choice wins. */
object BookVoices {
    private val cache = java.util.concurrent.ConcurrentHashMap<String, BookVoiceAssign.Assignment>()

    @Volatile private var migrated = false
    private fun prefs(ctx: Context): android.content.SharedPreferences {
        val prefs = ctx.getSharedPreferences("book_voices", Context.MODE_PRIVATE)
        if (!migrated) synchronized(this) {
            if (!migrated) {
                // Before 5.0.4-beta28 the choices were stored under the row id, lost with a deleted and prepared again
                // book: move them to its text (content_sha256).
                val all = prefs.all
                val edit = prefs.edit()
                for ((id, sha) in runCatching { BookLibrary.contentShas(ctx) }.getOrDefault(emptyMap())) {
                    for ((k, v) in all) if (k.startsWith("$id/")) {
                        val target = "s$sha/" + k.substringAfter('/')
                        if (target !in all) when (v) { is String -> edit.putString(target, v); is Boolean -> edit.putBoolean(target, v) }
                        edit.remove(k)
                    }
                }
                edit.apply(); migrated = true
            }
        }
        return prefs
    }
    /** Settings of a book live under its text, not its row id: a regenerated or re-imported book keeps them. */
    private fun id(ctx: Context, book: Long) = BookLibrary.contentSha(ctx, book)?.let { "s$it" } ?: book.toString()
    private fun key(ctx: Context, book: Long, character: String) = "${id(ctx, book)}/${AssetManager.getModelType(ctx)}/$character"
    private fun roleKey(ctx: Context, book: Long, role: VoiceRole) = key(ctx, book, "@" + role.name.lowercase())

    private fun modelKey(ctx: Context, book: Long) = "${id(ctx, book)}/models"
    fun configured(ctx: Context, book: Long): Boolean = prefs(ctx).contains(modelKey(ctx, book))
    fun models(ctx: Context, book: Long): List<String> = prefs(ctx).getString(modelKey(ctx, book), null)?.split(',')
        ?.filter { it in BookVoiceRef.models }?.distinct()?.takeIf { it.isNotEmpty() }
        ?: listOf(AssetManager.getModelType(ctx)).filter { it in BookVoiceRef.models }
    fun packEnabled(ctx: Context, book: Long): Boolean = prefs(ctx).getBoolean("${id(ctx, book)}/russian_pack",
        BookLibrary.get(ctx, book)?.voicePack == com.brahmadeo.supertonic.tts.pocket.PocketDesignedVoices.PACK)
    fun setPackEnabled(ctx: Context, book: Long, enabled: Boolean) {
        val hasPack = com.brahmadeo.supertonic.tts.pocket.PocketDesignedVoices.ready(ctx) ||
            com.brahmadeo.supertonic.tts.pocket.PocketLocalVoices.all(ctx).isNotEmpty()
        if (enabled) require(BookVoiceCatalog.ready(ctx, AssetManager.POCKET_MODEL) && hasPack) { "Сначала скачайте Shtorm и русский пак голосов" }
        prefs(ctx).edit().putBoolean("${id(ctx, book)}/russian_pack", enabled).apply()
        if (enabled) setModels(ctx, book, (models(ctx, book).filter { BookVoiceCatalog.ready(ctx, it) } + AssetManager.POCKET_MODEL).distinct())
        redistribute(ctx, book)
    }
    fun available(ctx: Context, book: Long): List<String> {
        val enabled = packEnabled(ctx, book)
        val active = (models(ctx, book) + if (enabled) listOf(AssetManager.POCKET_MODEL) else emptyList()).distinct()
        val result = if (configured(ctx, book) || enabled) BookVoiceCatalog.voices(ctx, active) else AssetManager.russianVoices(ctx)
        val embeddedSources = BookVoiceBundle.sources(ctx, book)
        return (result.filter { (enabled || !VoiceAge.designed(it)) && it !in embeddedSources } + BookVoiceBundle.voices(ctx, book)).distinct()
    }
    fun setModels(ctx: Context, book: Long, models: List<String>) {
        require(models.isNotEmpty() && models.all { BookVoiceCatalog.ready(ctx, it) })
        val edit = prefs(ctx).edit().putString(modelKey(ctx, book), models.distinct().joinToString(","))
        if (!configured(ctx, book)) for (role in VoiceRole.entries) {
            prefs(ctx).getString(roleKey(ctx, book, role), null)?.let { old ->
                edit.putString(mixKey(ctx, book, "@" + role.name.lowercase()), BookVoiceRef(AssetManager.getModelType(ctx), old).key)
            }
        }
        edit.apply()
        clear(); com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache.clear()
        com.brahmadeo.supertonic.tts.SupertonicTTS.trimBookEngines(models.toSet())
    }
    private fun mixKey(ctx: Context, book: Long, character: String) = "${id(ctx, book)}/mix/$character"

    private fun bindingKey(ctx: Context, book: Long) = "${id(ctx, book)}/binding"
    fun binding(ctx: Context, book: Long): BookVoiceBinding = BookVoiceBinding.parse(prefs(ctx).getString(bindingKey(ctx, book), null))
    @Synchronized private fun fix(ctx: Context, book: Long, change: (BookVoiceBinding) -> BookVoiceBinding?) {
        change(binding(ctx, book))?.let { prefs(ctx).edit().putString(bindingKey(ctx, book), it.json()).apply() }
    }
    private fun fixedRole(ctx: Context, book: Long, role: VoiceRole): String? = adapt(ctx, book, binding(ctx, book).roles[role.name.lowercase()])
    private fun adapt(ctx: Context, book: Long, voice: String?): String? {
        voice ?: return null
        val value = if (configured(ctx, book) && BookVoiceRef.parse(voice) == null) BookVoiceRef(AssetManager.getModelType(ctx), voice).key else voice
        return value.takeIf { it in available(ctx, book) } ?: BookVoiceBundle.alias(ctx, book, value)
    }
    /** Explicit redistribution replaces character overrides and the fixed voices, preserving narrator/other role
     * choices made by hand; the new distribution is fixed again as it is read. */
    fun redistribute(ctx: Context, book: Long) {
        if (!configured(ctx, book)) setModels(ctx, book, models(ctx, book))
        val prefix = "${id(ctx, book)}/mix/"
        val edit = prefs(ctx).edit()
        for (key in prefs(ctx).all.keys) if (key.startsWith(prefix) && !key.substringAfter(prefix).startsWith('@')) edit.remove(key)
        edit.remove(bindingKey(ctx, book))
        edit.putBoolean("${id(ctx, book)}/redistributed", true).apply()
        clear(); com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache.clear()
        com.brahmadeo.supertonic.tts.pocket.PocketVoiceWarmup.later(ctx, book)
    }

    fun manual(ctx: Context, book: Long, character: String): String? = if (configured(ctx, book)) {
        adapt(ctx, book, prefs(ctx).getString(mixKey(ctx, book, character), null) ?: if (!prefs(ctx).getBoolean("${id(ctx, book)}/redistributed", false)) prefs(ctx).getString(key(ctx, book, character), null) else null)
    } else prefs(ctx).getString(key(ctx, book, character), null)

    /** The voice chosen by hand for the book's narrator / «прочие», or null (automatic). */
    fun ownRole(ctx: Context, book: Long, role: VoiceRole): String? =
        adapt(ctx, book, prefs(ctx).getString(if (configured(ctx, book)) mixKey(ctx, book, "@" + role.name.lowercase()) else roleKey(ctx, book, role), null))

    /** [voice] null returns the character to the automatic assignment. */
    fun choose(ctx: Context, book: Long, character: String, voice: String?) = save(ctx, if (configured(ctx, book)) mixKey(ctx, book, character) else key(ctx, book, character), voice)

    /** [voice] null returns the narrator / «прочие» to the automatic choice. */
    fun chooseRole(ctx: Context, book: Long, role: VoiceRole, voice: String?) = save(ctx, if (configured(ctx, book)) mixKey(ctx, book, "@" + role.name.lowercase()) else roleKey(ctx, book, role), voice)

    /** «Рая» gives the book a narrator: [voice] of the model chosen now, kept like a choice by hand on the books
     * screen. False when the book cannot be read with it (then the reader takes the voice alone, without roles). */
    fun narrate(ctx: Context, book: Long, voice: String): Boolean {
        val recorded = AssetManager.ownRecording(ctx, voice) != null
        val model = if (recorded) AssetManager.POCKET_MODEL else AssetManager.getModelType(ctx)
        val ref = BookVoiceRef.parse(BookVoiceRef(model, voice).key) ?: return false
        val own = configured(ctx, book)
        // A recording lives in Shtorm: with another model chosen only a book with its own set of models can mix it in.
        if (recorded && !own || !recorded && voice !in AssetManager.russianVoices(ctx) || !BookVoiceCatalog.ready(ctx, model)) return false
        if (own && model !in models(ctx, book)) setModels(ctx, book, models(ctx, book).filter { BookVoiceCatalog.ready(ctx, it) } + model)
        val value = if (own) ref.key else voice
        // The same narrator again: nothing is written and the prepared sound stays.
        if (ownRole(ctx, book, VoiceRole.AUTHOR) != value) chooseRole(ctx, book, VoiceRole.AUTHOR, value)
        return ownRole(ctx, book, VoiceRole.AUTHOR) == value
    }

    private fun save(ctx: Context, key: String, voice: String?) {
        prefs(ctx).edit().apply { if (voice == null && "/mix/" !in key) remove(key) else putString(key, voice ?: "") }.apply()
        clear()
        // Paragraphs already prepared carry the old voices.
        com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache.clear()
    }

    /** The narrator of the book: chosen by hand, otherwise the voice it was first read with (the multi-voice narrator
     * voice then), fixed: a later change of the global narrator or a regenerated file does not move it. */
    fun author(ctx: Context, book: Long): String = ownRole(ctx, book, VoiceRole.AUTHOR) ?: fixedRole(ctx, book, VoiceRole.AUTHOR)
        ?: defaultRole(ctx, book, VoiceRole.AUTHOR).also { v -> fix(ctx, book) { it.withRole("author", v) } }
    private fun defaultRole(ctx: Context, book: Long, role: VoiceRole): String {
        if (packEnabled(ctx, book) && role == VoiceRole.AUTHOR) {
            available(ctx, book).filter { VoiceAge.age(it) == "narrator" }
                .sortedBy { !VoiceFavorites.contains(ctx, it) }.firstOrNull()?.let { return it }
        }
        adapt(ctx, book, MultiVoiceSettings.selected(ctx, role))?.let { return it }
        val model = models(ctx, book).firstOrNull { BookVoiceCatalog.ready(ctx, it) } ?: return MultiVoiceSettings.selected(ctx, role)
        val value = MultiVoiceSettings.selected(com.brahmadeo.supertonic.tts.utils.ModelContext(ctx, model), role)
        return if (configured(ctx, book)) BookVoiceRef(model, value).key else value
    }

    /** Voices of one group of characters (one story of a collection, or the whole novel even when its chapters
     * have separate casts): the same character keeps one voice in every chapter. */
    fun assignment(ctx: Context, book: Long, pkg: BookPackage, castIndex: Int): BookVoiceAssign.Assignment =
        assignGroup(ctx, book, pkg, pkg.groupOf(castIndex))

    /** Голоса одной части книги: персонажи, «прочие» мужчины и женщины. */
    private fun voicesOfGroup(ctx: Context, book: Long, pkg: BookPackage, group: Int): Set<String> =
        assignGroup(ctx, book, pkg, group).let { a -> a.characters.values.toSet() + setOfNotNull(a.male, a.female) }

    /** Кто уже носит каждый голос в книге. В меню выбора занятый голос не предлагается — ни для другого
     * персонажа, ни для другой части сборника: один голос звучит только за одного героя. */
    fun taken(ctx: Context, book: Long, pkg: BookPackage): Map<String, String> {
        val out = linkedMapOf(author(ctx, book) to "автор")
        for (i in pkg.groups.indices) {
            val a = runCatching { assignGroup(ctx, book, pkg, i) }.getOrNull() ?: continue
            val cast = runCatching { pkg.groupCast(i) }.getOrNull()
            a.characters.forEach { (id, voice) -> out.getOrPut(voice) { cast?.characters?.firstOrNull { it.id == id }?.name ?: "герой" } }
            a.male?.let { out.getOrPut(it) { "прочие" } }
            a.female?.let { out.getOrPut(it) { "прочие" } }
        }
        return out
    }

    private fun assignGroup(ctx: Context, book: Long, pkg: BookPackage, group: Int): BookVoiceAssign.Assignment {
        val cast = if (group >= 0) pkg.groupCast(group) else BookPackage.Cast(emptyList(), emptyList(), emptyList())
        val available = available(ctx, book)
        val author = author(ctx, book)
        val ownMale = ownRole(ctx, book, VoiceRole.MALE) ?: fixedRole(ctx, book, VoiceRole.MALE)
        val ownFemale = ownRole(ctx, book, VoiceRole.FEMALE) ?: fixedRole(ctx, book, VoiceRole.FEMALE)
        // Голоса, занятые в предыдущих частях книги: один голос — один персонаж на всю книгу.
        val blocked: Set<String> = if (group > 0) (0 until group).flatMap { g ->
            runCatching { voicesOfGroup(ctx, book, pkg, g) }.getOrDefault(emptySet())
        }.toSet() + author else emptySet()
        return cache.getOrPut("$book/g$group/${available.hashCode()}/$author/$ownMale/$ownFemale/${blocked.hashCode()}") {
            // Fixed voices first (as if chosen by hand): a character keeps the voice it was read with.
            val fixed = binding(ctx, book).resolve(cast.characters)
            val manual = cast.characters.mapNotNull { ch -> (manual(ctx, book, ch.id) ?: fixed[ch.id]?.let { adapt(ctx, book, it) }
                ?.takeIf { it != author && VoiceGenderSettings.gender(ctx, it) == ch.gender })?.let { ch.id to it } }.toMap()
            val effective = if (configured(ctx, book)) cast.copy(characters = cast.characters.map { it.copy(voiceHint = null) }) else cast
            val hasImported = available.any { VoiceAge.imported(it) }
            val ageAware = packEnabled(ctx, book) || hasImported
            // Детерминированное перемешивание пула на книгу: в разных книгах звучат разные голоса из пака
            // (а не одни и те же первые по алфавиту), при этом внутри книги состав остаётся стабильным.
            val mixedPool = if (!hasImported) available else available.toMutableList().also {
                java.util.Collections.shuffle(it, java.util.Random(id(ctx, book).hashCode().toLong()))
            }
            BookVoiceAssign.assign(effective, mixedPool, author, manual, ownMale, ownFemale,
                mixedPool.associateWith { VoiceGenderSettings.gender(ctx, it) }, blocked,
                mixedPool.filter { VoiceFavorites.contains(ctx, it) }.toSet(), ageAware, mixAll = hasImported)
                .also { a -> fix(ctx, book) { b ->
                    var next = b.with(cast.characters, a.characters) { it in available } ?: b
                    a.male?.let { v -> next = next.withRole("male", v) ?: next }
                    a.female?.let { v -> next = next.withRole("female", v) ?: next }
                    next.takeIf { it != b }
                } }
        }
    }

    /** Narrator / «прочие» voice of the book for [role]; with no voice left, the multi-voice one. */
    fun roleVoice(ctx: Context, book: Long, role: VoiceRole, assignment: BookVoiceAssign.Assignment?): String = when (role) {
        VoiceRole.AUTHOR -> author(ctx, book)
        VoiceRole.MALE -> assignment?.male
        VoiceRole.FEMALE -> assignment?.female
    } ?: defaultRole(ctx, book, role)

    fun context(ctx: Context, position: BookMatcher.Position?): BookContext? {
        position ?: return null
        val pkg = runCatching { BookLibrary.get(ctx, position.book) }.getOrNull() ?: return null
        // A section without characters still reads with the book's narrator voice.
        val index = pkg.sections.firstOrNull { it.id == position.section }?.cast ?: -1
        val cast = pkg.casts.getOrNull(index) ?: BookPackage.Cast(emptyList(), emptyList(), emptyList())
        val assignment = assignment(ctx, position.book, pkg, index)
        val roles = VoiceRole.entries.associateWith { roleVoice(ctx, position.book, it, assignment) }
        return BookContext(position.book, position.section, cast, assignment.characters, roles, firstPerson(ctx, position.book))
    }

    /** First-person narration for this book: true / false chosen on the books screen, null — the global setting. */
    fun firstPerson(ctx: Context, book: Long): Boolean? =
        prefs(ctx).getString("${id(ctx, book)}/first_person", null)?.let { it == "1" }
    fun setFirstPerson(ctx: Context, book: Long, value: Boolean?) {
        prefs(ctx).edit().apply { if (value == null) remove("${id(ctx, book)}/first_person") else putString("${id(ctx, book)}/first_person", if (value) "1" else "0") }.apply()
        clear()
        // Roles already prepared were marked with the old setting.
        com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache.clear()
    }

    /** Local explicit choices still win; missing global defaults use the portable book's own references. */
    internal fun restoreBundle(ctx: Context, book: Long, incoming: BookVoiceBinding, importedModels: List<String>, firstPerson: Boolean) {
        val existing = binding(ctx, book)
        val usable: (String) -> Boolean = { BookVoiceCatalog.file(ctx, it) != null }
        val merged = BookVoiceBinding(incoming.characters + existing.characters.filterValues { usable(it.voice) },
            incoming.roles + existing.roles.filterValues(usable))
        val edit = prefs(ctx).edit().putString(bindingKey(ctx, book), merged.json())
        edit.putString(modelKey(ctx, book), (models(ctx, book) + importedModels).filter { it in BookVoiceRef.models }.distinct().joinToString(","))
        val firstKey = "${id(ctx, book)}/first_person"
        if (!prefs(ctx).contains(firstKey)) edit.putString(firstKey, if (firstPerson) "1" else "0")
        edit.apply(); clear(); com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache.clear()
    }

    fun clear() = cache.clear()
}
