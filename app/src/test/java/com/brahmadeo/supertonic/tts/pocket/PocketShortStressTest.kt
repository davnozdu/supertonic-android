package com.brahmadeo.supertonic.tts.pocket

import org.junit.Assert.assertEquals
import org.junit.Test

/** Ударение на односложных словах короткой реплики для Shtorm (замер: «Так дашь?» без него звучало «Тогда же»). */
class PocketShortStressTest {
    @Test fun shortReplyGetsStress() {
        assertEquals("— Та́к да́шь?", PocketText.shortStress("— Так дашь?"))
        assertEquals("— Не́т, не да́м.", PocketText.shortStress("— Нет, не дам."))
    }

    @Test fun pronounsFunctionWordsAndMarkedStay() {
        assertEquals("— Я, — бы́л ответ.", PocketText.shortStress("— Я, — был ответ."))
        assertEquals("— Ещё раз.", PocketText.shortStress("— Ещё раз.").replace("ра́з", "раз"))
        assertEquals("— Да́шь?", PocketText.shortStress("— Да́шь?"))
    }

    @Test fun longPhraseUntouched() {
        val t = "Вот так и жил он с ней весь год."
        assertEquals(t, PocketText.shortStress(t))
    }

    @Test fun plusMarksBecomeAcuteToo() {
        assertEquals("— Та́к да́шь?", PocketText.prepare("— Так дашь?"))
    }
}
