package com.brahmadeo.supertonic.tts.ruaccent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuAccent2Test {
    private fun word(text: String, w: String, out: String, source: AccentEngine.Source, first: Boolean = false): AccentEngine.Word {
        val at = text.indexOf(w); return AccentEngine.Word(at, at + w.length, out, source, 1f, first)
    }

    @Test fun rendersMarksInTheBooksOwnCase() {
        assertEquals("Замо\u0301к", AccentEngine.render("Замок", "зам+ок", true))
        assertEquals("ЧЁРНЫЙ", AccentEngine.render("ЧЕРНЫЙ", "ч+ёрный", true))
        assertEquals("че\u0301рный", AccentEngine.render("черный", "ч+ёрный", false))
        assertEquals("трёхэта\u0301жный", AccentEngine.render("трехэтажный", "трёхэт+ажный", true))
        assertEquals("дом", AccentEngine.render("дом", "д+ом", true))
        assertEquals("чужое", AccentEngine.render("чужое", "чуж+ой", true))
    }

    @Test fun yoTakesTheStressExceptInCompounds() {
        assertFalse(AccentEngine.leavesYo("погружённые", 1, setOf(6)))
        assertTrue(AccentEngine.leavesYo("трёхэтажный", 6, setOf(2)))
        assertTrue(AccentEngine.leavesYo("дом", 1, emptySet()))
    }

    @Test fun readsHalfFloats() {
        assertEquals(1f, AccentEngine.half(0x3C00), 0f); assertEquals(-2f, AccentEngine.half(0xC000.toShort()), 0f)
        assertEquals(5.9604645e-8f, AccentEngine.half(1), 0f); assertEquals(0.5f, AccentEngine.half(0x3800), 0f)
    }

    @Test fun cleansOnlyForTheModel() {
        val c = AccentText.clean("Сайт https://ya.ru/x  за\u0301мок")
        assertEquals("Сайт замок", c.text); assertEquals(0, c.offsets[0])
        assertEquals("Все замки закрыты", AccentText.clean("ВСЕ ЗАМКИ ЗАКРЫТЫ").text)
    }

    @Test fun keepsRepliesAndInitialsWhole() {
        fun cut(t: String) = AccentText.sentences(t).map { t.substring(it.first, it.last + 1).trim() }
        assertEquals(listOf("— Где? — спросил он.", "Никто не ответил."), cut("— Где? — спросил он. Никто не ответил."))
        assertEquals(listOf("А. С. Пушкин жил в г. Москве.", "Потом уехал."), cut("А. С. Пушкин жил в г. Москве. Потом уехал."))
    }

    @Test fun commonWordsFollowTheModelAndUnknownNamesTheLlm() {
        val llm = "Там Веле\u0301хов открыл за\u0301мок"; val plain = "Там Велехов открыл замок"
        val out = AccentMerge.finish(plain, llm, true, emptySet()) { t ->
            assertEquals(plain, t)
            listOf(word(t, "Там", "там", AccentEngine.Source.DICTIONARY, true), word(t, "Велехов", "в+елехов", AccentEngine.Source.MODEL),
                word(t, "открыл", "откр+ыл", AccentEngine.Source.DICTIONARY), word(t, "замок", "зам+ок", AccentEngine.Source.HOMOGRAPH))
        }
        assertEquals("Там Веле\u0301хов откры\u0301л замо\u0301к", out)
    }

    @Test fun theBooksOwnMarkStaysAndAddedYoIsJudged() {
        val source = "за\u0301мок и телефон"
        val out = AccentMerge.finish(source, "за\u0301мок и телёфон", true, emptySet()) { t ->
            assertEquals(source, t)
            listOf(AccentEngine.Word(0, 6, "замок", AccentEngine.Source.KEPT, 0f, true), word(t, "телефон", "телеф+он", AccentEngine.Source.DICTIONARY))
        }
        assertEquals("за\u0301мок и телефо\u0301н", out)
    }

    @Test fun heroNamesKeepTheLlmStressAtTheStartToo() {
        val out = AccentMerge.finish("Базаров вошёл", "База\u0301ров вошёл", true, setOf("базаров")) { t ->
            listOf(word(t, "Базаров", "баз+аров", AccentEngine.Source.HOMOGRAPH, true), word(t, "вошёл", "вош+ёл", AccentEngine.Source.DICTIONARY)) }
        assertEquals("База\u0301ров вошёл", out)
    }
}
