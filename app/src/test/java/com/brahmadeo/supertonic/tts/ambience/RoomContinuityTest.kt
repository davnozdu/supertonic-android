package com.brahmadeo.supertonic.tts.ambience

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Эхо не переносится на незнакомый текст: короткая реплика продолжает место, после трёх промахов — сухо. */
class RoomContinuityTest {
    @Test fun aShortPieceKeepsThePlaceItIsIn() {
        val c = RoomContinuity<String>(maxMisses = 3)
        assertEquals("cave", c.at("cave"))
        assertEquals("cave", c.unknown())
        assertEquals("cave", c.unknown())
        assertEquals("cave", c.unknown())
    }

    @Test fun afterThreeMissesTheVoiceIsDry() {
        val c = RoomContinuity<String>(maxMisses = 3)
        c.at("cave")
        repeat(3) { c.unknown() }
        assertNull(c.unknown())
        assertNull(c.unknown())
    }

    @Test fun anOutdoorSceneClearsTheRoomAtOnce() {
        val c = RoomContinuity<String>(maxMisses = 3)
        c.at("hall")
        assertNull(c.outside())
        assertNull(c.unknown())
    }

    @Test fun anOutdoorLocationItselfHasNoRoom() {
        val c = RoomContinuity<String>(maxMisses = 3)
        c.at("hall")
        assertNull(c.at(null))
        assertNull(c.unknown())
    }

    @Test fun aKnownPlaceResetsTheCount() {
        val c = RoomContinuity<String>(maxMisses = 3)
        c.at("cave")
        repeat(3) { c.unknown() }
        assertEquals("tunnel", c.at("tunnel"))
        assertEquals("tunnel", c.unknown())
    }

    @Test fun unknownWithoutAnyPlaceStaysDry() {
        val c = RoomContinuity<String>(maxMisses = 3)
        assertNull(c.unknown())
        assertNull(c.unknown())
    }
}
