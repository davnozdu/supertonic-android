package com.brahmadeo.supertonic.tts.books.prepare

import com.brahmadeo.supertonic.tts.llm.VoiceRole
import com.brahmadeo.supertonic.tts.llm.VoiceRoleText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Правки разметки реплик: рассказчик от первого лица и продолжение реплики после ремарки. */
class ReplyRepairTest {

    private fun speech(text: String, character: String) = VoiceRoleText(text, VoiceRole.MALE, character)
    private fun author(text: String) = VoiceRoleText(text, VoiceRole.AUTHOR)

    @Test fun theNarratorIsTheOneNeverNamedInARemark() {
        // «— сказал я» модель отдала автору, короткие ответы — персонажу b: это один человек.
        val speakers = mapOf("a" to 0, "b" to 0, "c" to 12)
        val plans = listOf(
            listOf(author("— Да, — "), author("сказал я.")),
            listOf(speech("— Нет! ", "b"), author("— ответил я.")),
            listOf(speech("— Ну? ", "b")),
            listOf(speech("— Иди сюда. ", "c"), author("— позвал он.")),
            listOf(speech("— Сейчас. ", "b"))
        )
        assertEquals("b", ReplyRepair.narrator(speakers, plans))
        // Двое «неназванных» с равным числом реплик — не угадываем.
        val ambiguous = listOf(listOf(speech("— Да. ", "a")), listOf(speech("— Нет. ", "b")))
        assertNull(ReplyRepair.narrator(mapOf("a" to 0, "b" to 0), ambiguous))
        // Персонаж, которого называют в ремарках, рассказчиком не бывает.
        assertNull(ReplyRepair.narrator(mapOf("c" to 3), listOf(listOf(speech("— Да. ", "c")))))
    }

    @Test fun aCharacterNamedInRemarksElsewhereInTheBookIsNotTheNarrator() {
        // Глава с письмом героя («я» в трети абзацев) в части состава, где у него нет ремарок; в другой части их три.
        fun ch(id: String, speaker: Int) = com.brahmadeo.supertonic.tts.books.BookPackage.Character(id, id, "m", speaker, 10, emptyList(), null)
        val casts = listOf(com.brahmadeo.supertonic.tts.books.BookPackage.Cast(listOf("s11"), listOf(ch("writer", 0)), emptyList()),
            com.brahmadeo.supertonic.tts.books.BookPackage.Cast(listOf("s10"), listOf(ch("writer", 3)), emptyList()))
        val letter = listOf(listOf(speech("Я люблю вас. ", "writer")), listOf(speech("Простите меня. ", "writer")))
        assertEquals(3, ReplyRepair.bookSpeakers(casts)["writer"])
        assertNull(ReplyRepair.narrator(ReplyRepair.bookSpeakers(casts), letter))
        assertEquals("writer", ReplyRepair.narrator(mapOf("writer" to 0), letter))
    }

    @Test fun theRemarkGoesOnUntilTheNextDash() {
        val text = "– Как хорошо! – говорила Анна, идя по дорожке. – Посидим?"
        val plan = listOf(speech("– Как хорошо! ", "anna"), author("– говорила Анна, "), speech("идя по дорожке. – Посидим?", "anna"))
        val fixed = ReplyRepair.remarkTail(text, plan)!!
        assertEquals(listOf("– Как хорошо! ", "– говорила Анна, идя по дорожке. ", "– Посидим?"), fixed.map { it.text })
        assertEquals(listOf(VoiceRole.MALE, VoiceRole.AUTHOR, VoiceRole.MALE), fixed.map { it.role })
        // Без нового тире всё продолжение — автор.
        val end = "– Да, – сказал он, улыбаясь."
        assertEquals(listOf(VoiceRole.MALE, VoiceRole.AUTHOR),
            ReplyRepair.remarkTail(end, listOf(speech("– Да, ", "a"), author("– сказал он, "), speech("улыбаясь.", "a")))!!.map { it.role })
        // Речь после нового тире или в кавычках, повествовательный абзац — не трогаем.
        assertNull(ReplyRepair.remarkTail(text, listOf(speech("– Как хорошо! ", "anna"), author("– говорила Анна, идя по дорожке. "), speech("– Посидим?", "anna"))))
        assertNull(ReplyRepair.remarkTail("Он сказал: «Вы католичка?»", listOf(author("Он сказал: «Вы "), speech("католичка?»", "z"))))
    }

    @Test fun repeatLinesOfTheNarratorBecomeTheAuthorVoice() {
        val plan = listOf(speech("— Кто первый? ", "larry"), author("— спросил я."), speech("— Я!", "larry"))
        val fixed = ReplyRepair.toNarrator(plan, "larry")!!
        assertEquals(listOf(VoiceRole.AUTHOR, VoiceRole.AUTHOR, VoiceRole.AUTHOR), fixed.map { it.role })
        assertEquals(plan.joinToString("") { it.text }, fixed.joinToString("") { it.text })
        assertNull(ReplyRepair.toNarrator(plan, "someoneElse"))
    }

    @Test fun aQuoteAfterAnInnerRemarkKeepsItsSpeaker() {
        val text = "— Выдержит! — ответила она уверенно. — Я легче тебя!"
        val plan = listOf(speech("— Выдержит! ", "kitty"), author("— ответила она уверенно. — Я легче тебя!"))
        val fixed = ReplyRepair.afterRemark(text, plan)!!
        assertEquals(text, fixed.joinToString("") { it.text })
        assertEquals(VoiceRole.MALE, fixed.last().role)
        assertEquals("kitty", fixed.last().character)
        assertEquals(VoiceRole.AUTHOR, fixed[1].role)
    }

    @Test fun narrationAfterARemarkIsNotSpeech() {
        // После тире идёт повествование (строчная буква, глагол действия), а не продолжение реплики.
        val text = "— Ладно. — Она кивнула и вышла."
        val plan = listOf(speech("— Ладно. ", "kitty"), author("— Она кивнула и вышла."))
        assertEquals(null, ReplyRepair.afterRemark(text, plan))
    }

    @Test fun aNewSpeakerAfterARemarkIsLeftToTheModel() {
        val text = "— Да. — сказал он ей. — Нет, — ответил ей брат."
        val plan = listOf(speech("— Да. ", "a"), author("— сказал он ей. — Нет, — ответил ей брат."))
        assertEquals(null, ReplyRepair.afterRemark(text, plan))
    }

    @Test fun aLeadingDashIsRequired() {
        val text = "Она ответила сразу. — Я приду, — сказала она. — Завтра."
        val plan = listOf(author("Она ответила сразу. "), author("— Я приду, — сказала она. — Завтра."))
        assertEquals(null, ReplyRepair.afterRemark(text, plan))
    }
}
