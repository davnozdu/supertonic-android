package com.brahmadeo.supertonic.tts.cards

/** Язык текста по частым словам и буквам: без сети и на любом Android. Открытка целиком на одном языке. */
object CardLanguage {
    /** Код и название в том порядке, в каком их показывает экран. */
    val names = linkedMapOf("ru" to "русский", "uk" to "украинский", "en" to "английский", "de" to "немецкий", "nl" to "нидерландский", "fr" to "французский",
        "es" to "испанский", "it" to "итальянский", "pl" to "польский", "cs" to "чешский", "tr" to "турецкий", "pt" to "португальский")
    private val words = mapOf(
        "ru" to "и в не на что я ты с как это мы вас тебя тебе вам все пусть желаю поздравляю днем рождения за от для был с новым годом",
        "uk" to "і й в не на що я ти з як це ми вас тебе тобі вам усі хай нехай бажаю вітаю днем народження за від для був та новим роком є",
        "en" to "the and of to in is you your for we that with are on all this have be happy birthday from it my wish dear best",
        "de" to "der die das und ist du dich dir sie wir ich ein eine zu zum mit für von auf alles gute geburtstag herzlichen nicht wünschen dein auch liebe lieber",
        "nl" to "de het een en is van je jij jou jouw wij we ik voor met op dat gefeliciteerd verjaardag niet wensen zijn aan ook lieve allemaal gelukkig jaar fijne",
        "fr" to "le la les et est de du des un une tu te toi vous nous je pour avec dans que bon anniversaire pas joyeux ton tout chère cher ne",
        "es" to "el la los las y es de del un una tú te ti nosotros yo para con en que feliz cumpleaños no tu todo querida querido por muy",
        "it" to "il la le gli e è di del della un una tu te ti noi io per con in che buon compleanno non tuo tutto cara caro auguri tanti",
        "pl" to "i w nie na że ja ty z jak to my was ciebie ci wam wszystkiego najlepszego życzę urodzin za od dla był jest się",
        "cs" to "a v ne na že já ty s jak to my vás tebe ti vám všechno nejlepší přeji narozeninám za od pro byl je se k",
        "tr" to "ve bir bu için ile çok sen sana seni biz ben doğum günün kutlu olsun mutlu yıllar da de ne gibi her en",
        "pt" to "o a os as e é de do da um uma você te nós eu para com em que feliz aniversário não seu tudo querida querido por muito"
    ).mapValues { it.value.split(' ').toSet() }
    private val letters = mapOf("uk" to "іїєґ", "ru" to "ыэъё", "de" to "ß", "pl" to "łąęśżźćń", "cs" to "řůěťďň", "tr" to "ğışİ", "es" to "ñ¿¡", "pt" to "ãõ", "fr" to "œçêèù")
    private val word = Regex("\\p{L}+")

    fun of(text: String): String {
        val all = word.findAll(text.take(6000).lowercase()).map { it.value }.toList()
        val cyrillic = all.count { w -> w.any { it in 'Ѐ'..'ӿ' } }
        // Имя или марка латиницей русского поздравления не меняет.
        val pool = if (cyrillic * 2 >= all.size) listOf("ru", "uk") else words.keys - setOf("ru", "uk")
        val lower = text.take(6000).lowercase()
        val best = pool.map { l -> l to all.count { it in words.getValue(l) } * 2 + letters[l].orEmpty().sumOf { c -> lower.count { it == c } } * 2 }.maxByOrNull { it.second }
        return best?.takeIf { it.second > 0 }?.first ?: if (cyrillic * 2 >= all.size) "ru" else "en"
    }
}
