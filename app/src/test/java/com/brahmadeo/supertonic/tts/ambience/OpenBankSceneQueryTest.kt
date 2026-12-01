package com.brahmadeo.supertonic.tts.ambience

import org.junit.Assert.assertEquals
import org.junit.Test

/** Запрос в сеть по месту: погода (ветер, дождь) местом не считается, а «street … tall house fronts» — улица,
 * а не дом: место определяется первым существительным описания. */
class OpenBankSceneQueryTest {
    @Test fun aRoomIsAskedForAsARoomTone() {
        assertEquals("room tone interior quiet",
            OpenBankMatch.sceneQuery("warm sitting room, fire crackling in the hearth, wind at the window"))
        assertEquals("bedroom room tone interior quiet",
            OpenBankMatch.sceneQuery("small quiet bedroom, fresh linen rustling, wind at the glass"))
        assertEquals("stairwell ambience",
            OpenBankMatch.sceneQuery("wooden staircase underfoot, banister creaking, wind at the front door"))
        assertEquals("church interior ambience",
            OpenBankMatch.sceneQuery("old stone church, long reverb, a distant door"))
        assertEquals("cellar ambience dripping",
            OpenBankMatch.sceneQuery("damp cellar, dripping water, low stone vault"))
    }

    @Test fun theStreetIsNotTurnedIntoAHouse() {
        assertEquals("quiet street ambience night",
            OpenBankMatch.sceneQuery("empty night street under open sky, wind between tall house fronts, dry leaves"))
    }

    @Test fun aDoorwayIsItsOwnPlace() {
        assertEquals("doorway ambience",
            OpenBankMatch.sceneQuery("cold air at an open doorway, wind slipping past the frame"))
    }

    @Test fun anOpenSquareGoesToTheStation() {
        assertEquals("railway station ambience",
            OpenBankMatch.sceneQuery("open station square at dusk, distant city traffic, wind against stone walls"))
    }

    @Test fun streetTimeEraRainAndInteriorNounsAreRespected() {
        assertEquals("city street ambience",
            OpenBankMatch.sceneQuery("busy daytime street, footsteps on pavement, distant chatter"))
        assertEquals("cobblestone street horses carriage ambience",
            OpenBankMatch.sceneQuery("empty night street, footsteps on cobblestones | ${OpenBankMatch.NO_CARS}"))
        assertEquals("forest ambience rain",
            OpenBankMatch.sceneQuery("dense pine forest in steady rain, wet leaves rustling"))
        assertEquals("bathroom room tone",
            OpenBankMatch.sceneQuery("bathroom, dripping water on tile, faint echo"))
        assertEquals("church interior ambience",
            OpenBankMatch.sceneQuery("vast cathedral interior, distant footsteps on stone"))
        assertEquals("room tone interior quiet",
            OpenBankMatch.sceneQuery("murmur of indistinct voices, clink of glasses | ${OpenBankMatch.ACOUSTICS_PREFIX}large_room"))
    }
}
