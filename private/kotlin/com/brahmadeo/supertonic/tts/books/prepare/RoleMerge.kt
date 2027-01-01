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
        var localIndex = 0
        var localOffset = 0
        fun advancePastConsumed() {
            while (localIndex < local.size && localOffset == local[localIndex].text.length) {
                localIndex++
                localOffset = 0
            }
        }

        val result = ArrayList<VoiceRoleText>(m.size)
        for (part in m) {
            var offset = 0
            var character: String? = null
            var canName = part.role != VoiceRole.AUTHOR && part.character == null
            while (offset < part.text.length) {
                advancePastConsumed()
                val candidate = local.getOrNull(localIndex) ?: return m
                val count = minOf(part.text.length - offset, candidate.text.length - localOffset)
                if (!part.text.regionMatches(offset, candidate.text, localOffset, count)) return m
                if (canName) {
                    // Punctuation at a boundary may belong to a different segment of the local plan.
                    val containsWord = (offset until offset + count).any { part.text[it].isLetterOrDigit() }
                    if (containsWord) {
                        val named = candidate.character
                        if (candidate.role != part.role || named == null || character != null && character != named) {
                            canName = false
                        } else character = named
                    }
                }
                offset += count
                localOffset += count
            }
            result += if (canName && character != null) part.copy(character = character, voice = null) else part
        }
        advancePastConsumed()
        return if (localIndex == local.size) result else m
    }
}
