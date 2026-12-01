package com.brahmadeo.supertonic.tts.gliner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlinerEntitiesJoinTest {
    private fun person(name: String, count: Int, vararg forms: String) = GlinerEntities.MutablePerson(name).apply {
        this.count = count
        this.forms += forms
        for (f in forms) formsCount[f] = (formsCount[f] ?: 0) + 1
    }

    /** «Идиот», 11 ноября: склейка удаляла записи из обходимой карты → ConcurrentModificationException,
     * все 10 минут GLiNER пропадали. Здесь три склейки подряд в одном проходе. */
    @Test
    fun joinsSeveralRecordsWithoutConcurrentModification() {
        val persons = linkedMapOf(
            "князь" to person("князь", 50, "Князь", "князя"),
            "лев николаевич" to person("Лев Николаевич", 20, "Лев Николаевич", "Князь"),
            "мышкин" to person("Мышкин", 30, "Мышкин", "Лев Николаевич"),
            "рогожин" to person("Рогожин", 25, "Рогожин"),
            "парфен" to person("Парфен", 5, "Парфен", "Рогожин"),
        )
        val merged = HashMap<String, String>()
        GlinerEntities.joinSharedForms(persons, merged)
        assertEquals(setOf("князь", "рогожин"), persons.keys)
        assertEquals(100, persons.getValue("князь").count)
        assertEquals(30, persons.getValue("рогожин").count)
        assertTrue("Мышкин" in persons.getValue("князь").forms)
        assertEquals("князь", merged["мышкин"])
        assertEquals("князь", merged["лев николаевич"])
        assertEquals("рогожин", merged["парфен"])
    }

    @Test
    fun keepsUnrelatedRecords() {
        val persons = linkedMapOf("аглая" to person("Аглая", 3, "Аглая"), "варя" to person("Варя", 2, "Варя"))
        GlinerEntities.joinSharedForms(persons, HashMap())
        assertEquals(setOf("аглая", "варя"), persons.keys)
        assertFalse(persons.isEmpty())
    }
}
