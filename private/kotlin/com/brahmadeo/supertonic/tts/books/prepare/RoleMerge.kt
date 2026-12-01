package com.brahmadeo.supertonic.tts.books.prepare

import com.brahmadeo.supertonic.tts.llm.VoiceRole
import com.brahmadeo.supertonic.tts.llm.VoiceRoleText

/** A validated model plan is authoritative, including narration and first-person dialogue.
 * Local rules are a fallback only when the model supplied no valid plan. Repainting AUTHOR spans
 * changes deliberate narrator replies and author remarks into guessed characters.
 *
 * One exception: a line the model gave to «male»/«female» WITHOUT naming the speaker. Such a line is read by the
 * shared «прочие» voice, so all characters of that gender sound the same. When the local rules name a character of
 * the same gender for exactly this text, the name is taken — the role (author / male / female) stays the model's. */
object RoleMerge {
    fun merge(model: List<VoiceRoleText>?, local: List<VoiceRoleText>?): List<VoiceRoleText>? {
        val m = model?.takeIf { it.isNotEmpty() } ?: return local
        if (local.isNullOrEmpty() || m.none { it.role != VoiceRole.AUTHOR && it.character == null }) return m
        if (m.joinToString("") { it.text } != local.joinToString("") { it.text }) return m
        val localAt = ArrayList<VoiceRoleText>()
        for (part in local) repeat(part.text.length) { localAt += part }
        var pos = 0
        return m.map { part ->
            val start = pos; pos += part.text.length
            if (part.role == VoiceRole.AUTHOR || part.character != null) return@map part
            // Only letters count: a dash or a space at the edge of a line can fall on the neighbouring local part.
            val names = (start until pos).filter { part.text[it - start].isLetterOrDigit() }.map { localAt[it] }
                .map { if (it.role == part.role) it.character else null }.distinct()
            val id = names.singleOrNull() ?: return@map part
            part.copy(character = id, voice = null)
        }
    }
}
