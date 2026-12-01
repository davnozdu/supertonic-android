package com.brahmadeo.supertonic.tts.books.prepare

import com.brahmadeo.supertonic.tts.books.prepare.RoleMerge
import com.brahmadeo.supertonic.tts.llm.VoiceRole
import com.brahmadeo.supertonic.tts.llm.VoiceRoleText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Validated model decisions win; local rules are a fallback for a missing answer. */
class ReplyMarkingMergeTest {
    private val text = "— Ты уверена? — спросил он."

    @Test fun modelNarratorIsNeverRepaintedAsALocalCharacter() {
        val model = listOf(VoiceRoleText(text, VoiceRole.AUTHOR))
        val local = listOf(VoiceRoleText(text, VoiceRole.MALE, "ivan"))
        assertEquals(model, RoleMerge.merge(model, local))
    }

    @Test fun modelSpeechWinsOverLocalGuess() {
        val model = listOf(
            VoiceRoleText("— Ты уверена?", VoiceRole.FEMALE, "anna"),
            VoiceRoleText(" — спросил он.", VoiceRole.AUTHOR))
        val local = listOf(
            VoiceRoleText("— Ты уверена?", VoiceRole.MALE, "ivan"),
            VoiceRoleText(" — спросил он.", VoiceRole.AUTHOR))
        val merged = RoleMerge.merge(model, local)!!
        assertEquals(VoiceRole.FEMALE, merged.first().role)
        assertEquals("anna", merged.first().character)
        assertEquals(text, merged.joinToString("") { it.text })
    }

    @Test fun authorStaysAuthorWhenBothAgree() {
        val model = listOf(VoiceRoleText(text, VoiceRole.AUTHOR))
        val merged = RoleMerge.merge(model, model)!!
        assertEquals(VoiceRole.AUTHOR, merged.single().role)
        assertEquals(text, merged.single().text)
    }

    @Test fun differentTextsNeverMerge() {
        val model = listOf(VoiceRoleText(text, VoiceRole.AUTHOR))
        val other = listOf(VoiceRoleText("совсем другой текст", VoiceRole.MALE))
        assertEquals(model, RoleMerge.merge(model, other))
        assertNull(RoleMerge.merge(null, null))
        assertEquals(model, RoleMerge.merge(model, null))
    }

    /** Одинаковый голос, но разные персонажи — разные куски: у каждого персонажа свой тембр. */
    @Test fun sameRoleDifferentCharactersStayApart() {
        val full = "— Да. — Нет."
        val model = listOf(VoiceRoleText(full, VoiceRole.AUTHOR))
        val local = listOf(
            VoiceRoleText("— Да.", VoiceRole.MALE, "ivan"),
            VoiceRoleText(" ", VoiceRole.AUTHOR),
            VoiceRoleText("— Нет.", VoiceRole.MALE, "petr"))
        val merged = RoleMerge.merge(null, local)!!
        assertEquals(full, merged.joinToString("") { it.text })
        assertEquals(listOf("ivan", "petr"), merged.filter { it.role == VoiceRole.MALE }.map { it.character })
    }

    /** Модель дала только роль без персонажа: она остаётся, кусок не разрастается. */
    @Test fun roleWithoutCharacterIsKept() {
        val full = "— Да."
        val model = listOf(VoiceRoleText(full, VoiceRole.FEMALE))
        val local = listOf(VoiceRoleText(full, VoiceRole.MALE, "ivan"))
        val merged = RoleMerge.merge(model, local)!!
        assertEquals(VoiceRole.FEMALE, merged.single().role)
        assertEquals(null, merged.single().character)
    }

    /** Границы кусков идут ровно по смене голоса: иначе индекс реплик сдвинется на слово. */
    @Test fun spansFollowVoiceChanges() {
        val full = "Он молчал. — Да. — Нет!"
        val model = listOf(VoiceRoleText(full, VoiceRole.AUTHOR))
        val local = listOf(
            VoiceRoleText("Он молчал. ", VoiceRole.AUTHOR),
            VoiceRoleText("— Да.", VoiceRole.FEMALE, "anna"),
            VoiceRoleText(" ", VoiceRole.AUTHOR),
            VoiceRoleText("— Нет!", VoiceRole.MALE, "ivan"))
        val merged = RoleMerge.merge(null, local)!!
        assertEquals(full, merged.joinToString("") { it.text })
        assertEquals(listOf(VoiceRole.AUTHOR, VoiceRole.FEMALE, VoiceRole.AUTHOR, VoiceRole.MALE), merged.map { it.role })
        assertEquals(listOf("anna", "ivan"), merged.filter { it.character != null }.map { it.character })
    }

    @Test fun authorRemarkBetweenPartsOfTheSameSpeakerCannotBecomeAnotherVoice() {
        val model = listOf(VoiceRoleText("— Да. ", VoiceRole.MALE, "first"),
            VoiceRoleText("Он усмехнулся. ", VoiceRole.AUTHOR), VoiceRoleText("— Продолжим.", VoiceRole.MALE, "first"))
        val local = listOf(VoiceRoleText(model.joinToString("") { it.text }, VoiceRole.MALE, "other"))
        assertEquals(model, RoleMerge.merge(model, local))
    }

    @Test fun twoMaleSpeakersCannotCollapseIntoTheSameGenericVoice() {
        val model = listOf(VoiceRoleText("— Вы закончили? ", VoiceRole.MALE, "first"),
            VoiceRoleText("— Ещё нет.", VoiceRole.MALE, "second"))
        val local = listOf(VoiceRoleText(model.joinToString("") { it.text }, VoiceRole.MALE, "first"))
        val result = RoleMerge.merge(model, local)!!
        assertEquals(listOf("first", "second"), result.map { it.character })
        assertEquals(model, result)
    }

    /** Облако дало «мужчина» без имени, локальные правила называют мужчину ровно этой реплики: имя берётся,
     * роль остаётся моделью. Иначе реплику читает общий голос «прочих», один на всех мужчин книги. */
    @Test fun unnamedLineTakesLocalNameOfTheSameGender() {
        val model = listOf(VoiceRoleText("— Зябко? ", VoiceRole.MALE), VoiceRoleText("— спросил Рогожин.", VoiceRole.AUTHOR))
        val local = listOf(VoiceRoleText("— Зябко? ", VoiceRole.MALE, "rogozhin"), VoiceRoleText("— спросил Рогожин.", VoiceRole.AUTHOR))
        val merged = RoleMerge.merge(model, local)!!
        assertEquals(listOf("rogozhin", null), merged.map { it.character })
        assertEquals(listOf(VoiceRole.MALE, VoiceRole.AUTHOR), merged.map { it.role })
    }

    /** Под одной безымянной репликой локальные правила видят двух разных людей — угадывать нельзя. */
    @Test fun unnamedLineSpanningTwoLocalSpeakersStaysUnnamed() {
        val full = "— Да. — Нет."
        val model = listOf(VoiceRoleText(full, VoiceRole.MALE))
        val local = listOf(VoiceRoleText("— Да.", VoiceRole.MALE, "ivan"), VoiceRoleText(" ", VoiceRole.AUTHOR),
            VoiceRoleText("— Нет.", VoiceRole.MALE, "petr"))
        assertEquals(model, RoleMerge.merge(model, local))
    }
}
