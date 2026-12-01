package com.brahmadeo.supertonic.tts.foreign

import com.brahmadeo.supertonic.tts.utils.RussianBookNormalizer
import org.junit.Assert.*
import org.junit.Test

class RomanRoutingTest {
    @Test fun romanChapterHeadingsStayOnTheMainRussianVoice() {
        for (text in listOf("IV", "iv", "IV.", "Ⅳ", "Ⅻ", "C", "Глава XIV", "Глава ⅩⅣ", "Часть II")) {
            val parts = ForeignText.split(text)
            assertFalse("$text -> $parts", parts.any { it.foreign })
            assertTrue(parts.joinToString("") { it.text }.any { it in 'А'..'я' })
        }
    }
    @Test fun centuriesAndRulersAreExpandedBeforeRouting() {
        for (text in listOf("Пётр I", "Людовик XIV", "при Петре I", "в XVIII веке", "в ⅩⅧ веке"))
            assertFalse(text, ForeignText.split(text).any { it.foreign })
        assertEquals("в восемнадцатом веке", RussianBookNormalizer.romanNumerals("в ⅩⅧ веке"))
        assertEquals("Пётр Первый", RussianBookNormalizer.romanNumerals("Пётр Ⅰ"))
    }
    @Test fun latinWordsAndEnglishPronounsRemainForeign() {
        val text = "Он сказал: I love you. Потом вспомнил CIVIC и MIX."
        val parts = ForeignText.split(text)
        assertEquals(text, parts.joinToString("") { it.text })
        assertTrue(parts.filter { it.foreign }.joinToString("") { it.text }.contains("I love you"))
    }
    @Test fun preparedNumbersUseTheSameRomanConversion() {
        val prepared = ForeignText.prepareNumbers("Глава Ⅳ. Пётр I жил в XVIII веке.", com.brahmadeo.supertonic.tts.utils.RussianNumberNormalizer())
        assertFalse(ForeignText.split(prepared.text).any { it.foreign })
    }
    @Test fun gluedChapterNumbersRangesAndCenturiesAreRussian() {
        for (text in listOf("XI Княгиня Вера вошла.", "XI. Княгиня вошла.", "IV Генерал Аносов", "в начале XIX столетия",
                "XII—XIII", "Это был этюд номер IX."))
            assertFalse(text, ForeignText.split(text).any { it.foreign })
        assertEquals("Глава одиннадцатая. Княгиня вошла.", RussianBookNormalizer.romanNumerals("XI Княгиня вошла."))
        assertEquals("в начале девятнадцатого столетия", RussianBookNormalizer.romanNumerals("в начале XIX столетия"))
        // Foreign context and Latin words keep their letters.
        for (text in listOf("Louis XIV был королём.", "«L. van Beethoven. 2 Son.", "Потом вспомнил CIVIC и MIX.", "Размер L подошёл."))
            assertEquals(text, RussianBookNormalizer.romanNumerals(text))
    }
}
