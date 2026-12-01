package com.brahmadeo.supertonic.tts.books.prepare

import org.junit.Assert.*
import org.junit.Test

/** Фамилии на -ев, напечатанные без ё («Понамарев»): облако может вернуть ё, и она должна дойти до текста. */
class BookNameStressYoTest {
    @Test fun yoWithoutAcuteIsAValidAnswer() {
        assertTrue(BookNameStress.valid("Понамарев", "Понамарёв"))
        assertTrue(BookNameStress.valid("Понамарева", "Понамарёва"))
        assertTrue(BookNameStress.valid("Бахтинский", "Бахти́нский"))
        assertFalse(BookNameStress.valid("Понамарев", "Понамарев"))       // no stress at all
        // The model "fixes" an unstressed vowel to a familiar surname: only stress and ё are taken from it.
        assertTrue(BookNameStress.valid("Понамарев", "Пономарёв"))
        assertFalse(BookNameStress.valid("Понамарев", "Понамарёвы"))      // other length
        assertFalse(BookNameStress.valid("Понамарев", "Понамарёк"))       // other consonant
    }
    @Test fun applyWritesTheYoAndKeepsCase() {
        val marks = mapOf(BookNameStress.key("Понамарев") to "Понамарёв", BookNameStress.key("Бахтинский") to "Бахти́нский")
        assertEquals("Сам Понамарёв и Бахти́нский.", BookNameStress.apply("Сам Понамарев и Бахтинский.", marks))
        assertEquals("Сам Понамарёв.", BookNameStress.apply("Сам Понамарёв.", marks))
        val spelled = mapOf(BookNameStress.key("Понамарев") to "Пономарёв")
        assertEquals("Полковник Понамарёв.", BookNameStress.apply("Полковник Понамарев.", spelled))
        // A hyphenated name missing as a whole takes each part's stress.
        val parts = mapOf(BookNameStress.key("Тугановский") to "Тугано́вский")
        assertEquals("Була́т-Тугано́вский постучал.", BookNameStress.apply("Була́т-Туга́новский постучал.", parts))
    }
    @Test fun doubleAndTripleSurnamesKeepAStressInEachPart() {
        assertTrue(BookNameStress.valid("Мирза-Булат", "Мирза́-Була́т"))
        assertTrue(BookNameStress.valid("Мирза-Булат-Тугановский", "Мирза́-Була́т-Тугано́вский"))
        assertTrue(BookNameStress.valid("Уч-Кош", "Уч-Ко́ш"))
        assertFalse(BookNameStress.valid("Мирза-Булат", "Мирза́-Булат"))      // the second part lost its stress
        assertFalse(BookNameStress.valid("Мирза-Булат", "Мирза́"))            // a part is missing
        val marks = mapOf(BookNameStress.key("Мирза-Булат-Тугановский") to "Мирза́-Була́т-Тугано́вский")
        assertEquals("Князь Мирза́-Була́т-Тугано́вский.", BookNameStress.apply("Князь Мирза-Булат-Тугановский.", marks))
    }
}

class BookNameStressVoteTest {
    @Test fun equalAnswersIgnoreAnAcuteOverYo() {
        assertTrue(BookNameStress.same("Понамарёв", "Понамарё́в"))
        assertTrue(BookNameStress.same("Бахти́нский", "Бахти́нский"))
        assertFalse(BookNameStress.same("Тугано́вский", "Туга́новский"))
        assertFalse(BookNameStress.same("Тугано́вский", null))
    }
}
