package com.brahmadeo.supertonic.tts.books

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SceneIndexEraTest {
    private fun index(): SceneIndex {
        val b = SceneIndex.Companion.Builder(listOf(SceneIndex.Location("l1", "гостиная", "quiet drawing room", 3)))
        b.add("Князь вошёл в гостиную и сел у окна", 0)
        return b.build()
    }

    /** Эпоха книги хранится вместе со сценами: «Создать фоновые звуки» позже знает, что машин в книге нет. */
    @Test
    fun motorVehiclesSurviveJson() {
        assertEquals(false, SceneIndex.parse(index().withMotorVehicles(false).toJson()).motorVehicles)
        assertEquals(true, SceneIndex.parse(index().withMotorVehicles(true).toJson()).motorVehicles)
        assertNull(SceneIndex.parse(index().toJson()).motorVehicles)
    }
}
