package com.brahmadeo.supertonic.tts.books

import org.junit.Assert.*
import org.junit.Test

/** An imported narrator pack (pack_sr_) carries the age word after the transliterated name. */
class NarratorPackAgeTest {
    private fun v(name: String) = "shtorm_pocket_ru::$name"
    private val adult = v("pack_sr_m0401_ivan-litvinov_male-voice_adult-man_31-50-years")
    private val young = v("pack_sr_f0301_polina-avdeenko_female-voice_young-woman_18-30-years")
    private val elderly = v("pack_sr_m0601_tamerlan-anferov_male-voice_grandfather-elderly-man_66-85-years")
    private val mature = v("pack_sr_f0504_yuliya-bochanova_female-voice_mature-woman_51-65-years")

    @Test fun importedNarratorNamesExposeTheirAge() {
        assertEquals("adult", VoiceAge.age(adult))
        assertEquals("young", VoiceAge.age(young))
        assertEquals("elderly", VoiceAge.age(elderly))
        assertEquals("mature", VoiceAge.age(mature))
    }

    /** The GitHub pack keeps the age right after the number: both forms must still parse. */
    @Test fun designedPackFormatIsUnchanged() {
        assertEquals("child", VoiceAge.age(v("pack_qvd_m0103_child_Adam_male-voice_8-11-years")))
        assertEquals("narrator", VoiceAge.age(v("pack_qvd_f0701_narrator_Olga_female-voice_40-60-years")))
    }

    @Test fun namesWithoutAnAgeWordMakeNoClaim() {
        assertNull(VoiceAge.age(v("pack_sr_m0401_ivan-litvinov")))
        assertNull(VoiceAge.age("alba"))
        assertNull(VoiceAge.age("pack_anton"))
    }

    /** A character of another age group must never get an imported voice: rank() is the gate. */
    @Test fun castingRanksImportedAgeLikeDesignedAge() {
        assertEquals(0, VoiceAge.rank("adult", adult))
        assertNull(VoiceAge.rank("child", adult))
        assertNull(VoiceAge.rank("elderly", adult))
        assertEquals(0, VoiceAge.rank("elderly", elderly))
        assertEquals(0, VoiceAge.rank("young", young))
    }

    @Test fun importedPrefixIsRecognised() {
        assertTrue(VoiceAge.imported(adult))
        assertFalse(VoiceAge.designed(adult))
        assertTrue(VoiceAge.designed(v("pack_qvd_m0103_child_Adam_male-voice_8-11-years")))
    }
}
