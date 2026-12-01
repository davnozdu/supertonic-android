package com.brahmadeo.supertonic.tts.llm

import org.junit.Assert.assertEquals
import org.junit.Test

class LocalSpeakersTest {
    @Test fun asciiHyphensSeparateTheRemarkFromSpeech() {
        val text = "- Смелее, - повторил Кресснер. - Продолжайте."
        val cast = listOf(LocalSpeakers.Person("kressner", "m", listOf("Кресснер")))
        val parts = LocalSpeakers().plan(text, cast, firstPerson = true)
        assertEquals(text, parts.joinToString("") { it.text })
        assertEquals(listOf(VoiceRole.MALE, VoiceRole.AUTHOR, VoiceRole.MALE), parts.map { it.role })
        assertEquals("kressner", parts.first().character)
    }

    @Test fun narratorSpeechIsNotStolenByAWomansNameLaterInTheRemark() {
        val text = "- Я согласен, - сказал я и отвернулся. Анна молчала у окна."
        val parts = LocalSpeakers().plan(text, listOf(LocalSpeakers.Person("anna", "f", listOf("Анна"))), true)
        assertEquals(text, parts.joinToString("") { it.text })
        assertEquals(listOf(VoiceRole.AUTHOR), parts.map { it.role })
    }

    @Test fun narratorParticipatesInDialogueTurns() {
        val speakers = LocalSpeakers()
        val cast = listOf(LocalSpeakers.Person("kressner", "m", listOf("Кресснер")))
        speakers.plan("- Согласны? - спросил Кресснер.", cast, true)
        speakers.plan("- Пока нет, - ответил я.", cast, true)
        assertEquals(VoiceRole.MALE, speakers.plan("- Подумайте.", cast, true).first().role)
        assertEquals(VoiceRole.AUTHOR, speakers.plan("- Хорошо.", cast, true).single().role)
    }

    @Test fun pronounInTheSpeechTagWinsOverANameInLaterNarration() {
        val parts = LocalSpeakers().plan("- Я согласен, - сказал он. Анна отошла к двери.",
            listOf(LocalSpeakers.Person("anna", "f", listOf("Анна"))))
        assertEquals(VoiceRole.MALE, parts.first().role)
        assertEquals(VoiceRole.AUTHOR, parts.last().role)
    }
    private fun show(parts: List<VoiceRoleText>) = parts.joinToString(" | ") { "${it.role.name.first()}${it.character?.let { c -> ":$c" } ?: ""}=${it.text.trim()}" }

    @Test fun dialogueWithRemarksAndAlternation() {
        val s = LocalSpeakers()
        // A remark names the gender; the remark itself is the author's.
        assertEquals("M=— Очень, | A=— ответил сосед с чрезвычайною готовностью, | M=— и заметьте, это еще оттепель.",
            show(s.plan("— Очень, — ответил сосед с чрезвычайною готовностью, — и заметьте, это еще оттепель.")))
        assertEquals("F=— Да, из Швейцарии. | A=— сказала она.", show(s.plan("— Да, из Швейцарии. — сказала она.")))
        // No remark: the other participant.
        assertEquals("M=— Фью!", show(s.plan("— Фью!")))
        // Continuation of the same line (exclamation, addressing «вас»).
        assertEquals("M=Эк ведь вас!..", show(s.plan("Эк ведь вас!..")))
        // Narration ends the speech.
        assertEquals("A=Черноволосый присвистнул и захохотал.", show(s.plan("Черноволосый присвистнул и захохотал.")))
        assertEquals("A=Черноволосый присвистнул.", show(s.plan("Черноволосый присвистнул.")))
    }

    @Test fun charactersOfThePreparedBookAndFirstPerson() {
        val cast = listOf(LocalSpeakers.Person("rogozhin", "m", listOf("Рогожин", "Рогожина", "Парфен")),
            LocalSpeakers.Person("nastasya", "f", listOf("Настасья Филипповна", "Настасья")))
        val s = LocalSpeakers()
        assertEquals("M:rogozhin=— Тьфу тебя! | A=— сплюнул Рогожин.", show(s.plan("— Тьфу тебя! — сплюнул Рогожин.", cast)))
        assertEquals("F:nastasya=— Ну что ж! | A=— воскликнула Настасья.", show(s.plan("— Ну что ж! — воскликнула Настасья.", cast)))
        assertEquals("F:nastasya=— Нет! | A=— сказала Настасья Филипповна.", show(LocalSpeakers().plan("— Нет! — сказала Настасья Филипповна.",
            listOf(LocalSpeakers.Person("nastasya", "f", listOf("Настасья Филипповна"))))))
        // Next line without a remark: the other one of the two.
        assertEquals("M:rogozhin=— Не дам.", show(s.plan("— Не дам.", cast)))
        // First-person narration: «— сказал я» is the narrator, read by the author's voice.
        assertEquals("A=— Иду, — сказал я.", show(LocalSpeakers().plan("— Иду, — сказал я.", firstPerson = true)))
    }

    /** Длинный абзац — повествование, даже если в нём есть «вы» или восклицание: реплики внутри него размечаются по
     * тире и кавычкам, а весь текст голосом персонажа раньше читался целиком (авторский текст голосом женщины). */
    @Test fun aLongParagraphIsNeverOneReply() {
        val narration = "Джордж стоял в дверях и смотрел на мать, которая всё ещё держала руки опущенными, " +
            "и думал о том, что вы никогда не знаете, что скажет старый человек, и что лучше было бы " +
            "остаться в машине на дороге и не выходить из неё вовсе, пока она не позовёт его сама, " +
            "и что тогда уже ничего нельзя будет исправить."
        assertEquals("A=${narration.trim()}", show(LocalSpeakers().plan(narration)))
        val dashedLong = "— Я не хочу туда идти, — сказала она, и потом долго молчала, глядя в окно, " +
            "где ветер гнул деревья и где дорога уходила вниз к реке, а он всё стоял и не двигался с места."
        val plan = LocalSpeakers().plan(dashedLong)

        assertEquals(VoiceRole.FEMALE, plan.first().role)
        assertEquals(VoiceRole.AUTHOR, plan.last().role)
    }

    @Test fun aLongReplySentByTheSentenceStaysWithItsSpeaker() {
        val s = LocalSpeakers()
        assertEquals("M=— Даром деньги на франкировку письма истратили.", show(s.plan("— Даром деньги на франкировку письма истратили.")))
        assertEquals("M=Гм… по крайней мере, простодушны и искренны, а сие похвально!", show(s.plan("Гм… по крайней мере, простодушны и искренны, а сие похвально!")))
        assertEquals("M=Гм… генерала же Епанчина знаем-с, собственно потому, что человек общеизвестный.",
            show(s.plan("Гм… генерала же Епанчина знаем-с, собственно потому, что человек общеизвестный.")))
        assertEquals("M=Другой доселе в Крыму, а Николай Андреевич, покойник, был человек почтенный и четыре тысячи душ имели-с…",
            show(s.plan("Другой доселе в Крыму, а Николай Андреевич, покойник, был человек почтенный и четыре тысячи душ имели-с…")))
        // Narration: past tense, nothing spoken.
        assertEquals("A=Оказалось, что и это было так: белокурый молодой человек тотчас же объявил.",
            show(s.plan("Оказалось, что и это было так: белокурый молодой человек тотчас же объявил.")))
    }

    @Test fun readestSendsRepliesWithoutTheirLeadingDash() {
        val s = LocalSpeakers()
        assertEquals("A=В конце ноября, в оттепель, часов в девять утра, поезд подходил к Петербургу.",
            show(s.plan("В конце ноября, в оттепель, часов в девять утра, поезд подходил к Петербургу.")))
        // A remark inside the sentence marks its start as a reply.
        assertEquals("M=А позвольте, с кем имею честь… | A=— обратился вдруг угреватый господин.",
            show(s.plan("А\u00a0позвольте, с кем имею честь… — обратился вдруг угреватый господин.").map { it.copy(text = it.text.replace('\u00a0', ' ')) }))
        assertEquals("F=Да, из Швейцарии, | A=— ответила она.", show(s.plan("Да, из Швейцарии, — ответила она.")))
        assertEquals("M=Точно так, его звали Николай Андреевич Павлищев, | A=— и, ответив, молодой человек оглядел господина.",
            show(s.plan("Точно так, его звали Николай Андреевич Павлищев, — и, ответив, молодой человек оглядел господина.")))
        // Spoken language without a remark: the current speaker keeps it.
        assertEquals("M=Зябко?", show(s.plan("Зябко?")))
        assertEquals("M=Да… учился…", show(s.plan("Да… учился…")))
        // Narration is the author's.
        assertEquals("A=Черноволосый присвистнул и захохотал.", show(s.plan("Черноволосый присвистнул и захохотал.")))
        // First-person narration: «я» alone is the narrator, not a reply.
        assertEquals("A=Я шёл домой и думал о ней.", show(LocalSpeakers().plan("Я шёл домой и думал о ней.", firstPerson = true)))
    }

    @Test fun narrationSentByTheSentenceStaysWithTheAuthor() {
        // KOReader: first-person narration, one sentence at a time, the first-person switch off.
        val s = LocalSpeakers()
        assertEquals("A=Я вышел из комнаты и спустился во двор.", show(s.plan("Я вышел из комнаты и спустился во двор.")))
        assertEquals("A=Мне было холодно, и мой плащ промок…", show(s.plan("Мне было холодно, и мой плащ промок…")))
        assertEquals("M=— Ну, здравствуй, | A=— сказал он.", show(s.plan("— Ну, здравствуй, — сказал он.")))
        // After the reply: a plain sentence without a past-tense verb is narration, not the reply going on.
        assertEquals("A=Ночь стоит тёмная, над рекой туман.", show(s.plan("Ночь стоит тёмная, над рекой туман.")))
        assertEquals("A=Я молчу и смотрю на него.", show(s.plan("Я молчу и смотрю на него.")))
    }

    @Test fun aDashInsideAReplyIsNoRemark() {
        // «Идиот»: the reply goes on after «, — не знаю»; only a dash followed by a remark is the author's.
        val s = LocalSpeakers()
        assertEquals("M=— Почему именно вам хотел я всё это рассказать, и вам одной, — не знаю; может быть, потому что любил.",
            show(s.plan("— Почему именно вам хотел я всё это рассказать, и вам одной, — не знаю; может быть, потому что любил.")))
        assertEquals("M=— О, нет, | A=— задумчиво продолжал князь, | M=— я почти всё молчал.",
            show(LocalSpeakers().plan("— О, нет, — задумчиво продолжал князь, — я почти всё молчал.")))
    }

    @Test fun quotesAndPlainTextKeepTheTextIntact() {
        val s = LocalSpeakers()
        assertEquals("M=«Иду!» | A=— крикнул он.", show(s.plan("«Иду!» — крикнул он.")))
        // The same speech in „…“ and "…".
        assertEquals("F=„Иду!“ | A=— крикнула она.", show(LocalSpeakers().plan("„Иду!“ — крикнула она.")))
        assertEquals("M=\"Иду!\" | A=— крикнул он.", show(LocalSpeakers().plan("\"Иду!\" — крикнул он.")))
        val text = "В конце ноября, в оттепель, поезд подходил к Петербургу."
        assertEquals(text, s.plan(text).joinToString("") { it.text })
        assertEquals("A=" + text, show(s.plan(text)))
    }

    /** Читалка присылает по одному предложению: реплика без ремарки в том же предложении — всё равно реплика,
     * а не авторский текст. Правило общее, без имён конкретной книги. */
    @Test fun aSentenceThatIsOnlyAQuoteIsSpeech() {
        val cast = listOf(LocalSpeakers.Person("billy", "m", listOf("Билли")))
        val s = LocalSpeakers()
        // Без предыдущей ремарки имя неизвестно — мужской голос, но всё равно реплика, а не автор.
        assertEquals("M=«У старушки не все дома»", show(s.plan("«У старушки не все дома»", cast)))
        // …и дальше реплика остаётся за ним, пока её не перебьют.
        assertEquals("A=— подумал он.", show(s.plan("— подумал он.", cast)))
    }

    /** Мысль: «…», подумал Билли — говорит тот, кто думает; вариант с тире тоже. */
    @Test fun aThoughtBelongsToTheOneWhoThinksIt() {
        val cast = listOf(LocalSpeakers.Person("billy", "m", listOf("Билли")),
            LocalSpeakers.Person("perkins", "m", listOf("Перкинс")))
        for (text in listOf("«У старушки не все дома», — подумал Билли.",
                "— У старушки не все дома, — подумал Билли.",
                "«У старушки не все дома», подумал Билли.",
                "У старушки не все дома, подумал Билли.")) {
            val parts = LocalSpeakers().plan(text, cast)
            assertEquals(text, parts.joinToString("") { it.text })
            assertEquals(text, "M:billy", parts.first().let { "${it.role.name.first()}:${it.character}" })
        }
    }

    /** Предложение-ремарка само по себе — авторский текст, но задаёт, кто говорит дальше. */
    @Test fun aSoleRemarkIsTheAuthorAndSetsTheSpeaker() {
        val cast = listOf(LocalSpeakers.Person("billy", "m", listOf("Билли")))
        val s = LocalSpeakers()
        assertEquals("A=— подумал Билли.", show(s.plan("— подумал Билли.", cast)))
        assertEquals("M:billy=«Ну и ну»", show(s.plan("«Ну и ну»", cast)))
    }

    /** Без подготовленной книги мысль «…», подумала она / подумал Андрей всё равно берёт голос по роду глагола. */
    @Test fun thoughtWithoutCastUsesVerbGender() {
        assertEquals("F=«Надо уходить» | A=, подумала она.", show(LocalSpeakers().plan("«Надо уходить», подумала она.")))
        assertEquals("M=«Странно» | A=, подумал Андрей.", show(LocalSpeakers().plan("«Странно», подумал Андрей.")))
    }

    /** Когда в книге есть тире диалогов, одиночный авторский вопрос без тире не уходит в голос персонажа. */
    @Test fun authorQuestionStaysAuthorAfterDashedDialogue() {
        val s = LocalSpeakers()
        s.plan("— Идём, — сказал он.")
        assertEquals("A=Но почему это произошло?", show(s.plan("Но почему это произошло?")))
    }
}
