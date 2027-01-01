package com.brahmadeo.supertonic.tts.local

import android.content.Context
import android.util.Log
import com.brahmadeo.supertonic.tts.llm.StressCheck
import com.brahmadeo.supertonic.tts.llm.StressJudgeDictionary

/** Android side of [StressCheck]: Silero's opinion, RUAccent's dictionary (the full .sacc of [StressJudgeDictionary])
 * and its homograph variants (assets/ruaccent_omographs.tsv.gz, tools/ruaccent/build_omographs.py). */
object RussianStressVote {
    @Volatile private var homographs: Map<String, List<Int>>? = null

    private fun homographs(ctx: Context): Map<String, List<Int>> = homographs ?: synchronized(this) {
        homographs ?: runCatching {
            LocalRussianAssets.openTable(ctx, "ruaccent_omographs.tsv").useLines { lines ->
                lines.mapNotNull { line ->
                    val tab = line.indexOf('\t')
                    if (tab <= 0) null else line.substring(0, tab) to line.substring(tab + 1).split(',').map { it.toInt() }
                }.toMap(HashMap(40_000))
            }.also { Log.i("StressVote", "RUAccent homographs: ${it.size}") }
        }.getOrElse { Log.w("StressVote", "RUAccent homographs unavailable: ${it.javaClass.simpleName}"); emptyMap() }
            .also { homographs = it }
    }

    /** RUAccent's homographs, null when its dictionary is switched off. */
    fun homographVariants(ctx: Context, word: String): List<Int>? =
        if (!com.brahmadeo.supertonic.tts.utils.StressOptions.ruaccent(ctx)) null else homographs(ctx)[word.lowercase()]

    /** Silero Stress downloaded and switched on («Ударения и буква ё»). */
    fun sileroEnabled(ctx: Context) = LocalRussianAssets.ready(ctx) && com.brahmadeo.supertonic.tts.utils.StressOptions.silero(ctx)
    private fun names(ctx: Context) = com.brahmadeo.supertonic.tts.utils.StressOptions.names(ctx)

    /** Silero Stress (with the user lexicon and the names dictionary) on [text] without the LLM's marks. Without
     * Silero the LLM's own text stands in for its opinion, so a disagreement with RUAccent still reaches the judge. */
    fun silero(ctx: Context, text: String): String = if (!sileroEnabled(ctx)) text else
        com.brahmadeo.supertonic.tts.utils.AccentDictionaryManager.apply(LocalRussianStress.apply(ctx, StressCheck.unmarked(text)), "ru").let {
            if (names(ctx)) com.brahmadeo.supertonic.tts.utils.RussianNames.overlay(ctx, it) else it
        }

    /** RUAccent's dictionary switched on and ready (downloaded once, unmetered network); false = off, or the download
     * is started. */
    fun dictionaryReady(ctx: Context) = com.brahmadeo.supertonic.tts.utils.StressOptions.ruaccent(ctx) && StressJudgeDictionary.ensure(ctx)

    /** [fragments] with the LLM's marks ([sources] give the book's own explicit marks) planned against [silero].
     * [cloud]: the LLM names people and places reliably, so unknown names and the ё it added are checked against it
     * (Gemma's own marks are weaker than the dictionaries'). */
    fun plan(ctx: Context, fragments: List<String>, silero: List<String>, sources: List<String>, cloud: Boolean = false,
             bookNames: Set<String> = emptySet()): StressCheck.Plan {
        val ready = dictionaryReady(ctx)
        val explicit = sources.map { StressCheck.explicitOccurrences(it) }
        val useNames = cloud && names(ctx)
        if (useNames) com.brahmadeo.supertonic.tts.utils.RussianNames.init(ctx)
        val added = if (cloud) fragments.indices.map { StressCheck.addedYo(sources.getOrElse(it) { "" }, fragments[it]) } else emptyList()
        return StressCheck.plan(fragments, silero, { if (ready) StressJudgeDictionary.ordinal(it) else null },
            { homographVariants(ctx, it) }, { f, w, n -> explicit.getOrNull(f)?.get(w)?.contains(n) == true }, llmAsDictionary = !ready,
            knownName = if (useNames) ({ w: String -> com.brahmadeo.supertonic.tts.utils.RussianNames.form(w) != null }) else null,
            addedYo = { f, w -> added.getOrNull(f)?.contains(w) == true },
            bookName = { w -> w.lowercase().replace('ё', 'е') in bookNames })
    }

    /** Tie-break for a judge that contradicts itself (or is unavailable): a capitalised name takes the names
     * dictionary's stress; a RUAccent homograph that Silero knows as an ordinary word (досыта, дедов, Крыму: its
     * dictionary, not its homograph model) keeps Silero's mark. Homographs for both (мука, атлас, письма) are left to
     * the LLM's own mark: on the probe runs the judge's ties there were right with the LLM and wrong with Silero. */
    fun tie(ctx: Context): (StressCheck.Dispute) -> Int? = { d ->
        val word = d.first.replace("́", "")
        val name = if (word.first().isUpperCase() && names(ctx)) com.brahmadeo.supertonic.tts.utils.RussianNames.ordinal(word) else null
        name ?: d.silero.takeIf { d.homograph && it != null && sileroEnabled(ctx) && !LocalRussianStress.isHomograph(ctx, word) }
    }

    /** No LLM: the two dictionaries alone. Words already marked in [text] (book, lexicon, names, an imported
     * dictionary) stay. */
    fun offline(ctx: Context, text: String): String {
        com.brahmadeo.supertonic.tts.ruaccent.RuAccent2.mark(ctx, text)?.let { return it }
        val silero = sileroEnabled(ctx)
        val ready = dictionaryReady(ctx)
        if (!silero && !ready) return text
        val opinion = if (silero) LocalRussianStress.apply(ctx, text) else text
        // Silero's ё (its safe dictionary, «Семёна») first: a word with ё needs no mark and is left out of the vote.
        val withYo = com.brahmadeo.supertonic.tts.llm.MissingSpeechMarks.merge(text, opinion, stress = false, yo = com.brahmadeo.supertonic.tts.utils.StressOptions.yoSilero(ctx))
        val explicit = StressCheck.explicitOccurrences(text)
        // RUAccent alone does not guess homographs: without Silero their first variant would be arbitrary.
        val plan = StressCheck.plan(listOf(withYo), listOf(opinion), { if (ready) StressJudgeDictionary.ordinal(it) else null },
            { if (silero) homographVariants(ctx, it) else null }, { _, w, n -> explicit[w]?.contains(n) == true })
        return StressCheck.resolve(plan, null, tie(ctx)).single()
    }
}
