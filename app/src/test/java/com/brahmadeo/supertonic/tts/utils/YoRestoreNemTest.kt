package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class YoRestoreNemTest {
    private fun yo(t: String) = YoRestore.apply(t, emptySet()) { null }

    @Test fun nemAfterPreposition() {
        assertEquals("Он думал о нём.", yo("Он думал о нем."))
        assertEquals("При нём был нож, в нём сила.", yo("При нем был нож, в нем сила."))
        assertEquals("О Нём", yo("О Нем"))
    }

    @Test fun nemOtherwiseStays() {
        assertEquals("Он нем как рыба.", yo("Он нем как рыба."))
        assertEquals("О, нем он!", yo("О, нем он!"))
    }
}
