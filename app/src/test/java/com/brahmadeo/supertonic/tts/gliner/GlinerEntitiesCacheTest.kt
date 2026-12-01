package com.brahmadeo.supertonic.tts.gliner

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GlinerEntitiesCacheTest {
    private val sample = GlinerEntities.Result(
        persons = listOf(GlinerEntities.Person("Князь", 839, listOf("Князь", "князя", "Мышкин")), GlinerEntities.Person("Аглая", 177, listOf("Аглая"))),
        places = listOf(GlinerEntities.Place("петербург", 40), GlinerEntities.Place("павловск", 12)),
        paragraphs = listOf(GlinerEntities.Result.Para(0, listOf("князь"), "петербург"), GlinerEntities.Result.Para(5, emptyList(), null),
            GlinerEntities.Result.Para(9, listOf("князь", "аглая"), null)),
        ms = 636775, chunks = 5590,
        personForms = mapOf("князь" to 500, "генерал" to 3),
        placeTypes = mapOf(0 to ("room" to 0.75f), 9 to ("street" to 0.5f)),
    )

    /** Повторная подготовка берёт GLiNER из кэша: всё, что нужно составу и сценам, восстанавливается без потерь. */
    @Test
    fun roundTripKeepsEverything() {
        val back = GlinerEntities.fromCacheJson(JSONObject(GlinerEntities.cacheJson(sample).toString()))
        assertEquals(sample, back)
    }

    @Test
    fun otherVersionIsIgnored() {
        val json = GlinerEntities.cacheJson(sample).put("version", GlinerEntities.CACHE_VERSION + 1)
        assertNull(GlinerEntities.fromCacheJson(json))
        assertNull(GlinerEntities.fromCacheJson(JSONObject("{}")))
    }

    /** Блок сырых ответов модели: после прерывания подготовки читается вместо повторного расчёта. */
    @Test
    fun rawBlockRoundTrip() {
        val raws = listOf(
            GlinerEntities.Raw(listOf(GlinerExtractor.Entity("персона", "Мышкин", 0.93f, 10, 16)), 2, floatArrayOf(0.1f, 0.7f, 0.2f)),
            GlinerEntities.Raw(emptyList(), 1, null),
        )
        val back = GlinerEntities.rawFromJson(JSONArray(GlinerEntities.rawJson(raws).toString()))!!
        assertEquals(2, back.size)
        assertEquals(raws[0].entities, back[0].entities)
        assertEquals(2, back[0].chunks)
        assertEquals(raws[0].probs!!.toList(), back[0].probs!!.toList())
        assertNull(back[1].probs)
        assertNull(GlinerEntities.rawFromJson(JSONArray("[[1]]")))
    }
}
