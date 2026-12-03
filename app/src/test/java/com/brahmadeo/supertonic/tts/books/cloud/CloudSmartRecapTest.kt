package com.brahmadeo.supertonic.tts.books.cloud

import com.brahmadeo.supertonic.tts.books.BookFingerprint
import com.brahmadeo.supertonic.tts.books.prepare.BookPreparationPlan
import com.brahmadeo.supertonic.tts.books.prepare.EpubBook
import com.brahmadeo.supertonic.tts.books.smart.SmartText
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class CloudSmartRecapTest {
    @Test fun projectsOnlyParaphrasedRecapsAndUsesLocalParagraphsOnRestore() {
        val original = "В начале длинной главы Анна несколько раз позвала Илью в мастерскую."
        val paraphrase = "После разговора герои вместе приступили к ремонту."
        val plan = BookPreparationPlan(
            "Синтетическая книга", "", "1".repeat(64), "2".repeat(64),
            listOf(EpubBook.Section("s1", "Заголовок из оригинала")), false, emptyList(),
            mapOf("s1" to BookFingerprint.sentences(original).map(BookFingerprint::hex)),
            listOf(EpubBook.Paragraph(0, original)),
        )
        val stored = SmartText.of(plan.title, plan.author, plan.sections.map { it.title }, listOf(0 to original))
            .copy(summaries = mapOf(0 to "$original $paraphrase"))
        val raw = JSONObject(plan.export(emptyList())).put("smart", stored.toJson()).toString()
        val layer = CloudBookCodec.export(plan, raw) {}.getValue("smart")
        assertFalse(layer.toString().contains(original))
        assertFalse(layer.toString().contains(plan.sections.single().title))

        val restored = CloudBookCodec.import(plan, mapOf("smart" to layer))
        val smart = SmartText.parse(JSONObject(restored).getJSONObject("smart"))
        assertEquals(paraphrase, smart.summaries[0])
        assertEquals(listOf(original), smart.sections.single().paragraphs)
    }
}
