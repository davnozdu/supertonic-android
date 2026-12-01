package com.brahmadeo.supertonic.tts.spatial

import com.brahmadeo.supertonic.tts.books.BookPackage
import com.brahmadeo.supertonic.tts.llm.StagePositions
import com.brahmadeo.supertonic.tts.llm.StagePositions.Where
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StagePositionsTest {
    private fun c(id: String, vararg forms: String) = BookPackage.Character(id, forms.first(), "f", 0, 5, forms.toList(), null)
    private val cast = listOf(c("anna", "Анна", "Анны", "Анной", "Анне", "Анну"), c("petr", "Пётр", "Петра", "Петром", "Петру"))

    private fun one(text: String, who: String? = null) = StagePositions.find(text, cast, who).single()

    @Test fun relativeToTheListener() {
        assertEquals(StagePositions.Spec("anna", Where.FRONT, StagePositions.Anchor.Me), one("Анна сидела напротив меня."))
        assertEquals(Where.FRONT, one("Напротив сидела Анна.").where)
        assertEquals(Where.BEHIND, one("За моей спиной стоял Пётр.").where)
        assertEquals(Where.LEFT, one("Слева от меня сидела Анна.").where)
        assertEquals(Where.RIGHT, one("Пётр стоял справа.").where)
        assertEquals(Where.BEHIND, one("Сзади стоял Пётр.").where)
        assertEquals(Where.DOOR, one("Пётр остановился в дверях.").where)
        assertEquals(Where.SPOT, one("Анна стояла у окна.").where)
        assertEquals(Where.SPOT, one("Анна сидела возле окна.").where)
    }

    @Test fun theNarratorPlacesTheOtherPerson() {
        val s = one("Я сел напротив Анны.")
        assertEquals("anna", s.key); assertTrue(s.narrator)
        val left = one("Я стоял слева от Петра.")
        assertEquals("petr", left.key)
        // I am on his left: he is on my right.
        assertEquals(90f, StagePositions.resolve(left, emptyMap())!!.angle, 0f)
    }

    @Test fun relativeToAnotherSeatedPerson() {
        val s = one("Анна села напротив Петра.")
        assertEquals(StagePositions.Anchor.Person("petr"), s.anchor)
        assertEquals(-135f, StagePositions.resolve(s, mapOf("petr" to 45f))!!.angle, 0.01f)
        val beside = one("Анна села рядом с Петром.")
        assertEquals(75f, StagePositions.resolve(beside, mapOf("petr" to 45f))!!.angle, 0.01f)
    }

    @Test fun theSpeakerOfTheNeighbouringLine() {
        assertEquals("petr", one("— сказал он, садясь напротив.", who = "petr").key)
    }

    @Test fun notAPlace() {
        for (t in listOf("Напротив, он сидел молча и думал.", "Анна не сидела напротив меня.", "Если Пётр встанет за спиной, я уйду.",
                "Перед сном Анна сидела долго.", "Напротив дома был сад.", "Слева от окна стоял шкаф.", "Пётр сидел у стола напротив дома.", "Он вспомнил, как Анна сидела напротив него."))
            assertTrue(t, StagePositions.find(t, cast, "petr").isEmpty())
    }

    @Test fun behindAndDoorAreBehindTheListener() {
        val behind = StagePositions.resolve(one("За моей спиной стоял Пётр."), emptyMap())!!
        assertTrue(Math.abs(behind.angle) > 150f)
        val door = StagePositions.resolve(one("Пётр остановился в дверях."), emptyMap())!!
        assertTrue(Math.abs(door.angle) >= 150f); assertEquals(2f, door.near, 0f)
        val front = StagePositions.resolve(one("Анна сидела напротив меня."), emptyMap())!!
        assertTrue(Math.abs(front.angle) < 20f)
    }

    @Test fun twoPeopleNeverShareADirection() {
        val a = StagePositions.resolve(one("Анна сидела напротив меня."), mapOf("petr" to 12f))!!
        assertTrue(Math.abs(a.angle - 12f) >= 15f)
    }
}
