package com.brahmadeo.supertonic.tts.ambience

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Онлайн-поиск места: своей базы комнат нет, поэтому сеть может дать комнатный тон, но только если сама запись
 * говорит «комната/интерьер» и не говорит «улица/машины/лес». */
class OpenBankMatchOnlineTest {
    private fun scene(id: String, title: String, tags: String, seconds: Double = 60.0) =
        OpenBankMatch.Scene(id, OpenBankMatch.concepts("$title $tags"), BankText.tokens(tags), title, seconds)

    private val bedroom = "quiet bedroom room tone, a distant car passing outside, no voices"

    @Test fun anOnlineRoomToneIsAcceptedForARoom() {
        val ids = OpenBankMatch.scenesOnline(bedroom, listOf(
            scene("a", "Quiet room tone interior", "room,tone,interior,quiet,indoor"),
            scene("b", "Street corner traffic", "street,traffic,cars,urban")))
        assertEquals(listOf("a"), ids)
    }

    @Test fun aStreetRecordingIsNeverARoom() {
        val ids = OpenBankMatch.scenesOnline(bedroom, listOf(
            scene("b", "City street at night", "street,traffic,urban,cars"),
            scene("c", "Forest birds", "forest,birds,field")))
        assertTrue(ids.isEmpty())
    }

    @Test fun theStrictBaseRulesGoFirst() {
        // Для улицы строгие правила и так находят запись — послабление не подменяет выбор.
        val street = "night street under open sky, steady cold wind, distant traffic"
        val ids = OpenBankMatch.scenesOnline(street, listOf(
            scene("s", "Downtown of Maintenon, France", "street,traffic,urban,night"),
            scene("r", "Quiet room tone", "room,tone,interior")))
        assertEquals(listOf("s"), ids)
    }

    @Test fun anOpenPlaceIsNotFilledWithAnIndoorRoomTone() {
        val field = "open field at dusk, wind in the grass, distant birds"
        val ids = OpenBankMatch.scenesOnline(field, listOf(scene("r", "Quiet room tone", "room,tone,interior")))
        assertTrue(ids.isEmpty())
    }

    @Test fun aRecordingShorterThanTheWorkingMinimumIsSkipped() {
        // Правило пользователя: запись короче восьми секунд отбрасывается и поиск идёт дальше.
        val short = OpenBankMatch.scenesOnline(bedroom, listOf(
            scene("a", "Quiet room tone", "room,tone,interior", seconds = 5.0)))
        assertTrue(short.isEmpty())
        val usable = OpenBankMatch.scenesOnline(bedroom, listOf(
            scene("b", "Quiet room tone", "room,tone,interior", seconds = 12.0)))
        assertEquals(listOf("b"), usable)
    }

    @Test fun aBedroomToneIsNotAStairwell() {
        val stairs = "wooden staircase underfoot, banister creaking, wind at the front door"
        val ids = OpenBankMatch.scenesOnline(stairs, listOf(
            scene("b", "Roomtone Bedroom Yew", "room,tone,bedroom,interior"),
            scene("g", "Quiet room tone interior", "room,tone,interior")))
        // Чужая спальня для лестницы не годится, обезличенный комнатный тон — годится.
        assertEquals(listOf("g"), ids)
    }

    @Test fun aBedroomToneStaysInTheBedroom() {
        val ids = OpenBankMatch.scenesOnline(bedroom, listOf(
            scene("b", "Roomtone Bedroom Yew", "room,tone,bedroom")))
        assertEquals(listOf("b"), ids)
    }

    @Test fun primaryFollowsPromptOrderAndCompoundNegationRejectsMusic() {
        assertEquals("kitchen", OpenBankMatch.habitat("Kitchen ambience warm"))
        assertEquals("cave", OpenBankMatch.habitat("Deep cave dripping water"))
        val streetIds = OpenBankMatch.scenes(
            "empty night street, distant car passing, without voices or music",
            listOf(
                scene("s", "City street at night", "street,night,urban"),
                scene("m", "City street music", "street,night,music")))
        assertEquals(listOf("s"), streetIds)
    }
}
