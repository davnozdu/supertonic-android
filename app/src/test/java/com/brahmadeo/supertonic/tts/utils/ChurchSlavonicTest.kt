package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class ChurchSlavonicTest {
    private fun s(x: String) = Regex("\\+(.)").replace(x) { it.groupValues[1] + "́" }

    @Test fun gospelQuotesGetTheirStressAndLoseAWrongYo() {
        assertEquals(s("+Аще кт+о х+ощет п+о Мн+е идт+и, д+а отв+ержется себ+е."),
            ChurchSlavonic.apply(s("+Аще кт+о х+ощет п+о Мн+е идт+и, д+а отверж+ется себ+е.")))
        assertEquals(s("Гряд+ет ч+ас, +и н+ыне +есть, егд+а м+ертвии усл+ышат."),
            ChurchSlavonic.apply(s("Гряд+ёт ч+ас, +и н+ыне +есть, егд+а м+ертвии усл+ышат.")))
    }
    @Test fun modernTextIsLeftAlone() {
        for (x in listOf("Он сказ+ал: «Буд+и его!» и уш+ёл.", "Гряд+ёт гроз+а, держ+атся крепк+о."))
            assertEquals(s(x), ChurchSlavonic.apply(s(x)))
    }
}
