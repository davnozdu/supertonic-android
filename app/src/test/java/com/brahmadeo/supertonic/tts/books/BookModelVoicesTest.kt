package com.brahmadeo.supertonic.tts.books

import org.junit.Assert.*
import org.junit.Test

class BookModelVoicesTest {
    @Test fun everyBundledModelVoiceHasAnExplicitGender() {
        val models = mapOf(
            "teratts_v2" to listOf("ru_f1","ru_f2","ru_m1","ru_m5"),
            "silero_v5_5_ru" to listOf("aidar","baya","kseniya","eugene","xenia"),
            "kokoro_ru_v2" to listOf("sveta","masha","dima"),
            "shtorm_pocket_ru" to listOf("alba","marius","javert","jean","fantine","cosette","eponine"))
        for ((model, names) in models) for (name in names) assertTrue(BookVoiceAssign.gender(BookVoiceRef(model, name).key) in listOf("m", "f"))
        assertEquals(19, models.values.sumOf { it.size })
    }
    @Test fun voiceIdentityIncludesModelAndRejectsPaths() {
        assertEquals("sveta", BookVoiceRef.parse("kokoro_ru_v2::sveta")!!.voice)
        // The user's own voice is named after the recording, often in Russian.
        assertEquals("my_Папа_a52493", BookVoiceRef.parse("shtorm_pocket_ru::my_Папа_a52493")!!.voice)
        assertEquals("alba.wav", BookVoiceBundle.archiveName("alba.wav", "0123456789abcdef00"))
        assertEquals("own_0123456789abcdef.wav", BookVoiceBundle.archiveName("my_Папа_a52493.wav", "0123456789abcdef00"))
        for (bad in listOf("sveta", "no_engine::sveta", "kokoro_ru_v2::../sveta", "kokoro_ru_v2::sveta::dima")) assertNull(BookVoiceRef.parse(bad))
        assertEquals("f", BookVoiceAssign.gender("kokoro_ru_v2::sveta"))
        assertEquals("m", BookVoiceAssign.gender("shtorm_pocket_ru::jean"))
        // Removed Silero v5.5 packs are no longer a valid engine.
        assertNull(BookVoiceRef.parse("silero_cis_ru::ru_roman"))
    }
    @Test fun redistributionUsesSeveralModelsAndKeepsNarratorAndOthersSeparate() {
        val groups = listOf(listOf("teratts_v2::ru_m1", "teratts_v2::ru_f1", "teratts_v2::ru_m5", "teratts_v2::ru_f2"),
            listOf("silero_v5_5_ru::aidar", "silero_v5_5_ru::baya", "silero_v5_5_ru::eugene", "silero_v5_5_ru::kseniya"),
            listOf("shtorm_pocket_ru::jean", "shtorm_pocket_ru::alba", "shtorm_pocket_ru::marius", "shtorm_pocket_ru::cosette"))
        val voices = BookVoiceRef.interleave(groups)
        val chars = List(4) { i -> BookPackage.Character("c$i", "c$i", "m", 20-i, 50, listOf("c$i"), null) }
        val out = BookVoiceAssign.assign(BookPackage.Cast(listOf("s1"), chars, emptyList()), voices, "teratts_v2::ru_m1")
        assertEquals(3, out.characters.values.map { BookVoiceRef.parse(it)!!.model }.toSet().size)
        assertTrue("teratts_v2::ru_m1" !in out.characters.values)
        assertTrue(out.male != null && out.male !in out.characters.values)
        assertEquals("f", BookVoiceAssign.gender(out.female!!))
    }
    @Test fun manualModelChoiceWinsWithoutStealingItsVoice() {
        val voices = listOf("teratts_v2::ru_m1", "silero_v5_5_ru::aidar", "shtorm_pocket_ru::jean", "shtorm_pocket_ru::marius")
        val chars = List(2) { i -> BookPackage.Character("c$i", "c$i", "m", 20, 50, emptyList(), null) }
        val out = BookVoiceAssign.assign(BookPackage.Cast(listOf("s1"), chars, emptyList()), voices, "teratts_v2::ru_m1", mapOf("c0" to "shtorm_pocket_ru::jean"))
        assertEquals("shtorm_pocket_ru::jean", out.characters["c0"])
        assertTrue(out.characters["c1"] != out.characters["c0"])
    }
    @Test fun manualGenderOverridesDefaultsAndUnknownIsNotAssigned() {
        val voices = listOf("teratts_v2::ru_m1", "teratts_v2::ru_f1", "silero_v5_5_ru::baya", "kokoro_ru_v2::masha", "shtorm_pocket_ru::jean")
        val cast = BookPackage.Cast(listOf("s1"), listOf(BookPackage.Character("a", "a", "m", 20, 50, emptyList(), null)), emptyList())
        val out = BookVoiceAssign.assign(cast, voices, "teratts_v2::ru_m1", genders = mapOf(
            "teratts_v2::ru_f1" to "m", "silero_v5_5_ru::baya" to null, "shtorm_pocket_ru::jean" to "f"))
        // The only male voice is kept for others, so no mismatched/default/unknown voice is used.
        assertTrue(out.characters.isEmpty())
        assertEquals("teratts_v2::ru_f1", out.male)
        assertTrue(out.female in listOf("kokoro_ru_v2::masha", "shtorm_pocket_ru::jean"))
    }
    @Test fun bookContextCarriesQualifiedRolesAndDistinctCacheKeys() {
        val cast = BookPackage.Cast(listOf("s1"), emptyList(), emptyList())
        val a = BookContext(1, "s1", cast, mapOf("x" to "teratts_v2::ru_m1"))
        val b = BookContext(1, "s1", cast, mapOf("x" to "shtorm_pocket_ru::jean"))
        assertTrue(a.key != b.key)
        assertEquals("shtorm_pocket_ru::jean", b.voiceOf(com.brahmadeo.supertonic.tts.llm.VoiceRole.MALE, "x"))
    }
}
