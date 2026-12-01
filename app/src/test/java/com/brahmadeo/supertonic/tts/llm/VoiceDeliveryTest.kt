package com.brahmadeo.supertonic.tts.llm

import com.brahmadeo.supertonic.tts.llm.VoiceEffects.Delivery
import org.junit.Assert.assertEquals
import org.junit.Test

/** Подача реплики по ремарке автора: громче/тише и оттенок, только по словам, относящимся к речи. */
class VoiceDeliveryTest {
    private fun d(remark: String) = VoiceEffects.ofRemark(remark, inner = true, remarks = true)

    @Test fun byRemark() {
        assertEquals(Delivery.WHISPER, d("прошептала она"))
        assertEquals(Delivery.SHOUT, d("крикнул он"))
        assertEquals(Delivery.QUIET, d("тихо сказала Анна"))
        assertEquals(Delivery.QUIET, d("ответил он вполголоса"))
        assertEquals(Delivery.LOUD, d("громко сказал Иван"))
        assertEquals(Delivery.SAD, d("всхлипнула она"))
        assertEquals(Delivery.SAD, d("сказала она сквозь слёзы"))
        assertEquals(Delivery.ANGRY, d("процедил он"))
        assertEquals(Delivery.ANGRY, d("сердито сказал отец"))
        assertEquals(Delivery.JOY, d("рассмеялся Петя"))
        assertEquals(Delivery.JOY, d("весело ответила она"))
    }

    /** Наречие не о речи не меняет подачу. */
    @Test fun adverbAwayFromSpeechIsIgnored() {
        assertEquals(Delivery.NORMAL, d("сказал он. В комнате было тихо"))
        assertEquals(Delivery.NORMAL, d("сказал он и громко хлопнул дверью"))
        assertEquals(Delivery.NORMAL, d("сказал он"))
    }

    @Test fun expressivenessScales() {
        assertEquals(1f, VoiceEffects.gainOf(Delivery.SHOUT, 0f), 0.001f)
        assertEquals(1.5f, VoiceEffects.gainOf(Delivery.SHOUT, 1f), 0.001f)
        assertEquals(2f, VoiceEffects.gainOf(Delivery.SHOUT, 2f), 0.001f)
        assertEquals(0.92f, VoiceEffects.speedOf(Delivery.WHISPER, 1f), 0.001f)
    }
}
