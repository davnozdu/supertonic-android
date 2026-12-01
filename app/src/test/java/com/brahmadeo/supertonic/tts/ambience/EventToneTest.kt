package com.brahmadeo.supertonic.tts.ambience

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class EventToneTest {
    private val rate = 44100
    private fun tone(hz: Double) = FloatArray(rate * 4) { (0.3 * sin(2 * PI * hz * it / rate)).toFloat() }
    private fun noise() = java.util.Random(7).let { r -> FloatArray(rate * 4) { (r.nextGaussian() * 0.2).toFloat() } }
    private fun stereo(m: FloatArray) = FloatArray(m.size * 2) { m[it / 2] }

    @Test fun aHeldToneIsSustainedNoiseIsNot() {
        assertTrue(EventTone.sustainedTone(tone(880.0), rate) > 0.9)
        assertTrue(EventTone.sustainedTone(noise(), rate) < 0.05)
    }
    @Test fun aMelodyInsteadOfAKissIsADefectButABellIsNot() {
        assertTrue(EventTone.brokenPcm(stereo(tone(660.0)), rate, "kiss_cheek", "a soft kiss on the cheek"))
        assertFalse(EventTone.brokenPcm(stereo(tone(660.0)), rate, "bell_tower", "a bell tower bell swinging"))
        assertFalse(EventTone.brokenPcm(stereo(noise()), rate, "kiss", "a soft kiss"))
    }
    @Test fun qualifiedKindsFallBackToTheGeneralRecording() {
        assertEquals("kiss", OpenEventMatch.base("kiss_cheek"))
        assertEquals("knock", OpenEventMatch.base("knock_soft"))
        assertNull(OpenEventMatch.base("cry_woman"))       // a voice is not a neutral qualifier
        assertNull(OpenEventMatch.base("footsteps_wood"))  // nor a material
        assertEquals(listOf("kiss"), OpenEventMatch.eventsFor("kiss_cheek", "a soft kiss on the cheek", setOf("kiss")))
    }
}
