package com.brahmadeo.supertonic.tts.books.prepare

import com.brahmadeo.supertonic.tts.llm.VoiceRole
import com.brahmadeo.supertonic.tts.llm.VoiceRoleText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReplyAnchorsTest {
    private val cast = listOf(ReplyAnchors.Person("lonnie", "m", listOf("Лонни")),
        ReplyAnchors.Person("doris", "f", listOf("Дорис")))

    /** Издания набирают тире реплики по-разному: «—», «–» или дефис с пробелами. Ремарка видна во всех. */
    @Test fun remarkIsFoundWithAnyDialogueDash() {
        for (d in listOf("—", "–", "-")) {
            assertEquals("lonnie", ReplyAnchors.of("$d Благодарю вас, $d сказал Лонни и снова сел.", cast).speaker)
            assertEquals("doris", ReplyAnchors.of("$d Прекрасно, $d сказала Дорис.", cast).speaker)
        }
        // Дефис внутри слова — не тире.
        assertNull(ReplyAnchors.of("Они ехали в Крауч-энд, сказал Лонни.", cast).speaker)
    }

    @Test fun unnamedLinesTakeTheNameFromTheRemark() {
        val text = "- Благодарю вас, - сказал Лонни."
        val plan = listOf(VoiceRoleText("- Благодарю вас, ", VoiceRole.MALE), VoiceRoleText("- сказал Лонни.", VoiceRole.AUTHOR))
        val filled = ReplyAnchors.fillUnnamed(plan, ReplyAnchors.of(text, cast), cast)!!
        assertEquals(listOf("lonnie", null), filled.map { it.character })
    }

    /** Модель уже назвала кого-то или пол реплики другой — ничего не меняем. */
    @Test fun namedOrOtherGenderLinesAreLeftAlone() {
        val anchor = ReplyAnchors.of("— Да, — сказал Лонни.", cast)
        assertNull(ReplyAnchors.fillUnnamed(listOf(VoiceRoleText("— Да, ", VoiceRole.MALE, "other"),
            VoiceRoleText("— сказал Лонни.", VoiceRole.AUTHOR)), anchor, cast))
        assertNull(ReplyAnchors.fillUnnamed(listOf(VoiceRoleText("— Да, ", VoiceRole.FEMALE),
            VoiceRoleText("— сказал Лонни.", VoiceRole.AUTHOR)), anchor, cast))
    }

    @Test fun otherDashesOfConvertersToo() {
        for (d in listOf("―", "--", "−")) assertEquals("lonnie", ReplyAnchors.of("$d Да, $d сказал Лонни.", cast).speaker)
    }

    /** Реплики в кавычках без тире: ремарка — текст вне кавычек, но только в книге с таким оформлением. */
    @Test fun quotedLinesInAQuoteStyleBook() {
        val quotes = DialogueStyle.detect((1..6).map { "«Реплика $it», сказал Лонни." } + "Обычное повествование.")
        assertEquals(DialogueStyle.Kind.QUOTES, quotes.kind)
        assertEquals("lonnie", ReplyAnchors.of("«Благодарю вас», сказал Лонни.", cast, quotes).speaker)
        assertEquals("doris", ReplyAnchors.of("«Прекрасно, — сказала Дорис. — Едем».", cast, quotes).speaker)
        // В книге с тире кавычки — это вывески и цитаты, а не реплики: ремарку из них не берём.
        assertNull(ReplyAnchors.of("«Макдональдс», сказал Лонни.", cast, DialogueStyle.DASH).speaker)
        // Повествование с кавычками в середине — не реплика.
        assertNull(ReplyAnchors.of("Они проехали вывеску «Макдональдс», сказал Лонни.", cast, quotes).speaker)
    }

    @Test fun styleOfTheBook() {
        val hyphen = DialogueStyle.detect((1..6).map { "- Да, - сказал он." } + listOf("Он ушёл.", "«Цитата»."))
        assertEquals(DialogueStyle.Kind.DASH, hyphen.kind); assertEquals('-', hyphen.dash)
        assertEquals(DialogueStyle.Kind.DASH, DialogueStyle.detect((1..6).map { "— Да." }).kind)
        assertEquals(DialogueStyle.Kind.NONE, DialogueStyle.detect(listOf("Он ушёл.", "Она осталась.")).kind)
        // Слова через дефис в начале абзаца («Крауч-энд») — не тире реплики.
        assertEquals(0, DialogueStyle.detect((1..6).map { "Крауч-энд был тих." }).dashLines)
    }
}
