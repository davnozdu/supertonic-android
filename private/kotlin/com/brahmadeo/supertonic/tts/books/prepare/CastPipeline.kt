package com.brahmadeo.supertonic.tts.books.prepare

import org.json.JSONObject

/** The LLM part of preparation, as in tools/characters/book_characters.py: three independent main answers
 * (majority vote; the third only when the first two disagree), «who is this» passages for titles and bare surnames (without thinking: a choice from a list),
 * then verification of every merge. Incomplete verification degrades (unverified merges → «прочие») instead of
 * failing the book. Pure JVM: [ask] performs one cached request with retries and returns a valid answer or throws.
 * [ask]: (cache name, prompt, kind, thinking, accept) → answer. */
class CastPipeline(
    private val plan: BookPreparationPlan,
    private val thinking: Boolean,
    private val ask: (String, String, CastCheck.Kind, Boolean, (JSONObject) -> Boolean) -> JSONObject,
    private val stage: (String, Int, Int) -> Unit = { _, _, _ -> },
    private val check: () -> Unit = {},
    private val votes: Int = VOTES,
    /** «Сначала на телефоне»: состав части книги без облака ([LocalCast]) — первый голос; null — только облако. */
    private val local: ((BookPreparationPlan.Request) -> JSONObject)? = null,
) {
    /** Problems that did not stop the book (shown in the result message). */
    val notes = mutableListOf<String>()
    /** Облачных ответов о составе (для отчёта: сколько запросов сэкономил локальный голос). */
    var cloudAnswers = 0
        private set
    /** Спорных склеек (одно облако склеило, голосование отвергло) и сколько из них облако подтвердило. */
    var disputed = 0
        private set
    var disputesJoined = 0
        private set

    fun run(): List<List<CastCheck.Cast>> = plan.requests.mapIndexed { i, r ->
        check()
        val label = "${i + 1}/${plan.requests.size} · ${r.title}"
        // Several independent answers: a merge stays only if the majority made it.
        val answers = mutableListOf<JSONObject>()
        // The phone's own cast is the first vote: when the cloud groups the same way, one cloud answer decides.
        val localAnswer = local?.let { propose ->
            stage("Состав на телефоне $label", i, plan.requests.size)
            runCatching { propose(r) }.getOrNull()
        }
        if (localAnswer != null) answers += localAnswer
        val need = votes / 2 + 1
        // A failed answer is asked again (two extra runs at most) so that the majority still exists.
        for (n in 1..votes + 2) {
            if (answers.size >= votes || (n > votes && answers.size >= need)) break
            // Two answers that agree on every merge decide the vote already: no third request.
            if (votes == 3 && answers.size == 2 && CastCheck.sameMerges(answers[0], answers[1], r)) break
            check()
            stage("LLM $label · ответ облака $n", i, plan.requests.size)
            try { answers += ask("${r.name}.run$n", r.prompt, CastCheck.Kind.MAIN, thinking) { true }; cloudAnswers++ }
            catch (e: java.util.concurrent.CancellationException) { throw e }
            catch (e: Exception) {
                if (isCancellation(e)) throw e
                // No network or the service refuses: stop here; answers already received are cached for a retry.
                if (unavailable(e)) throw e
            }
        }
        if (localAnswer != null && answers.size == 1) notes += "${r.title}: облако не дало ответа о составе — состав собран на телефоне"
        if (answers.isEmpty()) {
            // The model never produced a valid answer for this part: its candidates stay in «прочие», the rest
            // of the book is still prepared.
            notes += "${r.title}: LLM не дала ответа, все имена в «прочих»"
            stage("Готово $label", i + 1, plan.requests.size)
            return@mapIndexed listOf(CastCheck.build(r, null, emptyMap(), if (plan.collection) "${r.name}." else ""))
        }
        if (answers.size < need) notes += "${r.title}: получен один ответ LLM из $votes"
        var answer = CastCheck.combine(answers, r)
        // A merge one cloud answer made and the vote rejected is asked directly, not dropped by the count.
        val cloud = if (localAnswer != null) answers.drop(1) else answers
        val disputes = if (answers.size < 2) emptyList() else CastCheck.disputes(cloud, answer, r)
        CastCheck.disputePrompt(r, answer, disputes, plan.collection)?.let { prompt ->
            check()
            stage("Спорные склейки $label", i, plan.requests.size)
            val checked = try { ask("${r.name}.disputes", prompt, CastCheck.Kind.VERIFY, thinking) { true } }
                catch (e: java.util.concurrent.CancellationException) { throw e }
                catch (e: Exception) { if (isCancellation(e)) throw e; null }
            val (joined, pairs) = CastCheck.joinDisputes(r, answer, disputes, checked)
            answer = joined
            disputed += disputes.size; disputesJoined += pairs.size
            if (checked == null) notes += "${r.title}: спорные склейки не проверены — остались раздельно"
        }
        val whos = linkedMapOf<Pair<String, String>, List<String>>()
        val targets = CastCheck.labelTargets(r, answer)
        for ((t, target) in targets.withIndex()) {
            val (_, ref) = target
            val portions = CastCheck.labelRequests(r, answer, ref, plan.collection)
            val all = mutableListOf<String>()
            for (portion in portions) {
                check()
                stage("Проверка обращений $label · ${t + 1}/${targets.size}", i, plan.requests.size)
                val votesOf = { a: JSONObject -> CastCheck.labelVotes(a, portion.hi - portion.lo) }
                val result = try { votesOf(ask(r.name + portion.suffix, portion.prompt, CastCheck.Kind.LABELS, LABEL_THINK) { votesOf(it) != null }) }
                    catch (e: java.util.concurrent.CancellationException) { throw e }
                    catch (e: Exception) { if (isCancellation(e)) throw e; null }
                if (result == null) { all.clear(); break }
                all += result
            }
            // No answer for the passages: the strict rules apply to this title or surname.
            if (all.size == r.byId.getValue(ref).contexts.size && all.isNotEmpty()) whos[target] = all
        }
        val prompt = CastCheck.verifyPrompt(r, answer, plan.collection)
        val checked = if (prompt == null) null else {
            stage("Проверка склеек $label", i, plan.requests.size)
            val name = "${r.name}.verify"
            try { ask(name, prompt, CastCheck.Kind.VERIFY, thinking) { CastCheck.verificationComplete(it, answer, r) } }
            catch (e: java.util.concurrent.CancellationException) { throw e }
            catch (e: Exception) {
                if (isCancellation(e)) throw e
                // Still incomplete after retries: take the answer as it is; unverified merges are not accepted.
                notes += "${r.title}: проверка склеек неполна"
                try { ask("$name.partial", prompt, CastCheck.Kind.VERIFY, thinking) { true } }
                catch (e2: java.util.concurrent.CancellationException) { throw e2 }
                catch (e2: Exception) { if (isCancellation(e2)) throw e2; null }
            }
        }
        val verdicts = CastCheck.verdicts(checked, answer, r)
        stage("Готово $label", i + 1, plan.requests.size)
        CastCheck.casts(r, answer, verdicts, whos, plan.collection)
    }

    private fun unavailable(e: Throwable): Boolean = e is java.io.IOException || e.message.orEmpty().startsWith("API HTTP") ||
        e.cause?.let(::unavailable) == true

    private fun isCancellation(e: Throwable): Boolean = e is java.util.concurrent.CancellationException ||
        e.javaClass.name.endsWith("CancellationException") || e.cause?.let(::isCancellation) == true

    companion object {
        const val VOTES = 3
        /** «Who is this in the passage» is a choice from a list: faster without thinking and never loops. */
        const val LABEL_THINK = false
    }
}
