package com.brahmadeo.supertonic.tts.books

import com.brahmadeo.supertonic.tts.llm.VoiceRole
import com.brahmadeo.supertonic.tts.llm.VoiceRoleProtocol
import com.brahmadeo.supertonic.tts.llm.VoiceRoleText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSpeakersTest {
    // Bundled voices with a known gender (the Silero v5.5 CIS pack these tests used was removed in 5.0.10).
    private val pool = listOf("marius", "jean", "javert", "aidar", "eugene", "dima", "ru_m1", "ru_m5",
        "alba", "eponine", "fantine", "cosette", "kseniya", "baya", "masha")

    private fun character(id: String, gender: String, speaker: Int, hint: String? = null, mentions: Int = 10) =
        BookPackage.Character(id, id, gender, speaker, mentions, listOf(id), hint)

    @Test fun narratorFirstThenCharactersThenOthersFromTheRest() {
        val cast = BookPackage.Cast(listOf("s1"), listOf(
            character("a", "m", 50, hint = "marius"),
            character("b", "m", 40),                       // no hint: must not take marius or jean
            character("c", "m", 30, hint = "jean"),
            character("d", "f", 20, hint = "aidar"),  // the narrator's voice (and male): ignored
            character("e", "m", 0, mentions = 3),          // minor: «прочие»
            character("f", "?", 90),                       // unknown gender: «прочие»
            character("g", "f", 1, mentions = 40),         // chosen by hand
        ), emptyList())
        val result = BookVoiceAssign.assign(cast, pool, author = "aidar", manual = mapOf("g" to "alba"))
        val voices = result.characters
        assertEquals("marius", voices["a"]); assertEquals("jean", voices["c"]); assertEquals("alba", voices["g"])
        assertTrue(voices["b"] !in setOf("marius", "jean") && BookVoiceAssign.gender(voices["b"]!!) == "m")
        assertEquals("f", BookVoiceAssign.gender(voices["d"]!!))
        assertNull(voices["e"]); assertNull(voices["f"])
        assertTrue("aidar" !in voices.values)
        // «прочие» take what is left: their own gender, not the narrator, not any character's voice.
        assertEquals("m", BookVoiceAssign.gender(result.male!!)); assertEquals("f", BookVoiceAssign.gender(result.female!!))
        assertTrue(result.male !in voices.values && result.female !in voices.values && result.male != "aidar")
    }

    @Test fun othersKeepOneVoiceEvenWhenCharactersWantAll() {
        val men = (1..20).map { character("m$it", "m", 100 - it) }
        val result = BookVoiceAssign.assign(BookPackage.Cast(listOf("s1"), men, emptyList()), pool, author = "aidar")
        val male = pool.count { BookVoiceAssign.gender(it) == "m" } - 1  // without the narrator
        assertEquals(male - 1, result.characters.size)                    // one left for the «прочие»
        assertTrue(result.male != null && result.male !in result.characters.values)
    }

    @Test fun aVoiceIsNeverGivenToTwoCharacters() {
        // Двое просят один и тот же голос подсказкой: второй его не получает — голос уже занят.
        val cast = BookPackage.Cast(listOf("s1"), listOf(
            character("a", "m", 50, hint = "marius"),
            character("b", "m", 40, hint = "marius"),
            character("c", "m", 30),
            character("d", "f", 20),
            character("e", "f", 10, hint = "eponine"),
            character("g", "f", 5, hint = "eponine"),
        ), emptyList())
        val result = BookVoiceAssign.assign(cast, pool, author = "aidar")
        val voices = result.characters.values.toList()
        assertEquals("marius", result.characters["a"])
        assertTrue(result.characters["b"] != "marius")
        assertEquals(voices.size, voices.distinct().size)
        assertTrue(result.male !in voices && result.female !in voices && "aidar" !in voices)
    }

    @Test fun teraAndUnknownVoiceGenders() {
        assertEquals("m", BookVoiceAssign.gender("ru_m5")); assertEquals("f", BookVoiceAssign.gender("ru_f2"))
        assertNull(BookVoiceAssign.gender("narrator_x"))
    }

    @Test fun speakerMustBeOfTheSectionAndOfTheRoleGender() {
        val cast = BookPackage.Cast(listOf("s1"), listOf(character("myshkin", "m", 9), character("aglaya", "f", 5)), emptyList())
        val book = BookContext(1, "s1", cast, mapOf("myshkin" to "ru_alexandr", "aglaya" to "ru_albina"))
        // units: 0:— 1:Да, 2:— 3:сказал 4:князь. 5:— 6:Нет! 7:— 8:Нет. 9:Ещё
        val text = "— Да, — сказал князь. — Нет! — Нет. Ещё"
        fun answer(vararg segments: String) = """{"paragraphs":[{"id":0,"segments":[${segments.joinToString(",")}]}]}"""
        val plan = VoiceRoleProtocol.parseValidated(answer(
            """{"start":0,"end":2,"role":"male","confidence":"clear","speaker":"myshkin"}""",
            """{"start":2,"end":5,"role":"author","confidence":"clear","speaker":"myshkin"}""",
            """{"start":5,"end":7,"role":"male","confidence":"clear","speaker":"aglaya"}""",
            """{"start":7,"end":9,"role":"male","confidence":"clear","speaker":"stranger"}""",
            """{"start":9,"end":10,"role":"female","confidence":"clear","speaker":"aglaya"}"""), listOf(text), book).single()!!
        assertEquals(text, plan.joinToString("") { it.text })
        assertEquals(VoiceRoleText("— Да, ", VoiceRole.MALE, "myshkin", "ru_alexandr"), plan[0])
        assertNull(plan[1].character)                       // author never has a speaker
        assertEquals(VoiceRole.MALE, plan[2].role); assertNull(plan[2].character) // aglaya is not male; stranger unknown
        assertEquals(VoiceRoleText("Ещё", VoiceRole.FEMALE, "aglaya", "ru_albina"), plan[3])
        // Without a book nothing changes: plain roles as before.
        assertTrue(VoiceRoleProtocol.parseValidated(answer(
            """{"start":0,"end":10,"role":"male","confidence":"clear","speaker":"myshkin"}"""), listOf(text)).single()!!.all { it.character == null })
    }

    @Test fun protagonistsKeepTheirVoiceAndSilentFiguresDoNot() {
        // Cast order is the LLM's order of importance: the first three are protagonists.
        val cast = BookPackage.Cast(listOf("s1"), listOf(
            character("hero", "m", 0, mentions = 300),        // protagonist without remarks: still a voice
            character("talker", "m", 5),
            character("third", "f", 2),
            character("emperor", "m", 0, mentions = 80),      // often mentioned, never speaks: «прочие»
        ), emptyList())
        val voices = BookVoiceAssign.assign(cast, pool, author = "aidar").characters
        assertTrue("hero" in voices && "talker" in voices && "third" in voices)
        assertNull(voices["emperor"])
    }

    @Test fun firstPersonFlagReachesTheRoleRequest() {
        val plain = org.json.JSONObject(VoiceRoleProtocol.prompt(listOf("— Да, — сказал я."), ""))
        val first = org.json.JSONObject(VoiceRoleProtocol.prompt(listOf("— Да, — сказал я."), "", firstPerson = true))
        assertTrue(!plain.has("first_person") && first.getBoolean("first_person"))
        assertTrue("first_person=true" in VoiceRoleProtocol.INSTRUCTION)
        val cast = BookPackage.Cast(listOf("s1"), emptyList(), emptyList())
        // The role cache must not mix answers with and without first-person narration.
        assertTrue(BookContext(1, "s1", cast, emptyMap(), firstPerson = true).key != BookContext(1, "s1", cast, emptyMap()).key)
    }
}
