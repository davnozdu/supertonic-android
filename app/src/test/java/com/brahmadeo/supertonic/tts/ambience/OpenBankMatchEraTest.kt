package com.brahmadeo.supertonic.tts.ambience

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenBankMatchEraTest {
    private val parisApartment = OpenBankMatch.Scene("0080", setOf("street", "apartment"),
        setOf("apartment", "car", "traffic", "street", "closed", "window", "urban"), "Paris Apartment. Closed Window.", 241.6)
    private val room = "quiet apartment room, a chair creaking under a heavy body, fabric rustling, faint street noise through the window"

    /** 12 ноября, «Идиот»: петербургские комнаты 1860-х получали квартиру с машинами за окном. */
    @Test
    fun bookWithoutCarsSkipsModernTraffic() {
        assertEquals(listOf("0080"), OpenBankMatch.scenes(room, listOf(parisApartment)))
        assertTrue(OpenBankMatch.scenes("$room | ${OpenBankMatch.NO_CARS}", listOf(parisApartment)).isEmpty())
        assertTrue(OpenBankMatch.scenes(room, listOf(parisApartment), historical = true).isEmpty())
        assertTrue(OpenBankMatch.scenesOnline("$room | ${OpenBankMatch.NO_CARS}", listOf(parisApartment)).isEmpty())
    }
}
