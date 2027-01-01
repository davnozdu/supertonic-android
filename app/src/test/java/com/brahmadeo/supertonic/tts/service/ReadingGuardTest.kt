package com.brahmadeo.supertonic.tts.service

import org.junit.Assert.assertEquals
import org.junit.Test

class ReadingGuardTest {
    @Test fun readingPauseAndEnd() {
        assertEquals(GuardState.READING, GuardState.of(5_000, false))
        // A long phrase of a queueing reader is still sounding although nothing was asked for since.
        assertEquals(GuardState.READING, GuardState.of(3 * 60_000L, true))
        assertEquals(GuardState.PAUSED, GuardState.of(3 * 60_000L, false))
        assertEquals(GuardState.OVER, GuardState.of(11 * 60_000L, false))
        // A reader that died with its phrase marked as sounding does not hold the phone awake for ever.
        assertEquals(GuardState.OVER, GuardState.of(11 * 60_000L, true))
    }
}
