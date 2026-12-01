package com.brahmadeo.supertonic.tts.books

import org.junit.Assert.*
import org.junit.Test

class DesignedVoicesTest {
    private fun voice(n: Int, age: String, sex: String = "m") = "shtorm_pocket_ru::pack_qvd_${sex}01${n}_${age}_Name_${if (sex == "m") "male" else "female"}-voice_${age}_8-11-years"
    private fun person(id: String, age: String, sex: String = "m") = BookPackage.Character(id, id, sex, 5, 40, emptyList(), null, age)
    private fun assign(chars: List<BookPackage.Character>, options: List<String>, favorites: Set<String> = emptySet(), manual: Map<String, String> = emptyMap()) =
        BookVoiceAssign.assign(BookPackage.Cast(emptyList(), chars, emptyList()), options, "author", manual = manual,
            ownMale = "others_m", ownFemale = "others_f", favorites = favorites, ageAware = true)

    @Test fun descriptiveEnglishNamesRemainSafeQualifiedIdentities() {
        val v = voice(1, "child"); assertEquals(v, BookVoiceRef.parse(v)!!.key)
        for (v in listOf("shtorm_pocket_ru::../bad", "shtorm_pocket_ru::a/b", "shtorm_pocket_ru::a::b")) assertNull(BookVoiceRef.parse(v))
    }
    @Test fun favoriteAdultCannotDisplaceChildVoice() {
        val adult = voice(1, "adult"); val child = voice(2, "child")
        assertEquals(child, assign(listOf(person("boy", "child")), listOf(adult, child), setOf(adult)).characters["boy"])
    }
    @Test fun favoritesWinWithinSameAgeWithoutRepeatingVoice() {
        val a = voice(1, "young"); val b = voice(2, "young")
        val out = assign(listOf(person("a", "young"), person("b", "young")), listOf(a, b), setOf(b))
        assertEquals(b, out.characters["a"]); assertEquals(a, out.characters["b"])
    }
    @Test fun childrenTeenagersAndElderlyNeverSwapGroups() {
        for (age in listOf("child", "teen", "elderly")) {
            val exact = voice(3, age); val wrong = listOf("child", "teen", "elderly", "adult").filter { it != age }.mapIndexed { i, x -> voice(i, x) }
            assertEquals(exact, assign(listOf(person("a", age)), wrong + exact, wrong.toSet()).characters["a"])
        }
    }
    @Test fun othersVoicePrefersAdult() {
        val young = voice(1, "young"); val adult = voice(2, "adult"); val child = voice(3, "child")
        val out = BookVoiceAssign.assign(BookPackage.Cast(emptyList(), emptyList(), emptyList()), listOf(child, young, adult), "author", ageAware = true)
        assertEquals(adult, out.male)
    }
    @Test fun unknownAgeAvoidsChildrenAndNarrators() {
        val adult = voice(1, "adult")
        val out = assign(listOf(person("a", "?")), listOf(voice(2, "child"), voice(3, "teen"), voice(4, "narrator"), voice(5, "elderly"), voice(6, "young"), voice(7, "mature"), adult))
        assertEquals(adult, out.characters["a"])
    }
    @Test fun archivedProfilesKeepAgeSafetyWhenPackToggleIsOff() {
        val child = voice(1, "child"); val adult = voice(2, "adult"); val narrator = voice(3, "narrator")
        val cast = BookPackage.Cast(emptyList(), listOf(person("a", "?")), emptyList())
        val out = BookVoiceAssign.assign(cast, listOf(child, narrator, adult), "author", ownMale = "other", ownFemale = "other_f", favorites = setOf(child))
        assertEquals(adult, out.characters["a"])
    }
    @Test fun explicitManualSelectionWinsAndGenderStillRoutesAutomatic() {
        val m = voice(1, "adult"); val f = voice(1, "adult", "f")
        assertEquals(f, assign(listOf(person("a", "adult", "f")), listOf(m, f), setOf(m)).characters["a"])
        assertEquals(m, assign(listOf(person("a", "child")), listOf(m), manual = mapOf("a" to m)).characters["a"])
    }
}
