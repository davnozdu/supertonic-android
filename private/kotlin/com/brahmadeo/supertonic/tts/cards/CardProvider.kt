package com.brahmadeo.supertonic.tts.cards

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import com.brahmadeo.supertonic.tts.readers.RayaInstaller
import org.json.JSONArray
import org.json.JSONObject

/**
 * «Рая» отдаёт текст, Skaz делает из него один аудиофайл. ContentResolver.call(content://…cards, метод, arg), ответ в
 * Bundle «json». Протокол: private/docs/cards-api.md. Чужому приложению отказ: текст уходит в облако хозяина телефона, а
 * читать его могут голоса близких.
 */
class CardProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        val uid = Binder.getCallingUid()
        if (uid != Process.myUid() && !RayaInstaller.trusted(ctx, uid)) return null
        val token = Binder.clearCallingIdentity()
        val answer = try { handle(ctx, method, arg.orEmpty()) } catch (e: Exception) { fail("failed") } finally { Binder.restoreCallingIdentity(token) }
        return Bundle().apply { putString("json", answer.toString()) }
    }

    private fun fail(code: String) = JSONObject().put("ok", false).put("error", code)
    private fun ok() = JSONObject().put("ok", true)

    private fun handle(ctx: Context, method: String, arg: String): JSONObject {
        if (method == "info") return ok().put("version", 4).put("enabled", CardJobs.apiOn(ctx)).put("ready", CardJobs.ready(ctx)).put("cloud_voice", FishAudio.ready(ctx))
            .put("cues", JSONArray(CardCue.entries.map { it.label })).put("voices", JSONArray(CardSpeaker.Kind.entries.map { it.label }))
            .put("music", JSONObject().apply { for (t in CardTheme.entries) put(t.key, t.label) }).put("languages", JSONArray(CardLanguage.names.keys))
            .put("styles", JSONObject().apply { for (s in CardStyle.entries) put(s.key, s.title) }).put("kinds", JSONArray(CardKind.entries.map { it.key })).put("max_chars", CardText.MAX_CHARS).put("max_queue", CardJobs.MAX_QUEUE)
        if (!CardJobs.apiOn(ctx)) return fail("disabled")
        if (method == "create") {
            if (!CardJobs.ready(ctx)) return fail("no_model")
            if (CardJobs.full()) return fail("queue_full")
            val request = try { CardRequest.of(JSONObject(arg).apply { remove("recording") }) } catch (e: IllegalArgumentException) { return fail(e.message ?: "bad_request") } catch (e: org.json.JSONException) { return fail("bad_request") }
            val card = CardStore.create(ctx, request)
            return ok().put("id", card.id).put("started", CardJobs.add(ctx, card.id))
        }
        val card = CardStore.load(ctx, arg) ?: return fail("not_found")
        return when (method) {
            "status" -> status(ctx, card)
            "again" -> if (CardJobs.full()) fail("queue_full") else { CardStore.save(ctx, card.copy(state = CardStore.QUEUED, error = "")); ok().put("id", card.id).put("started", CardJobs.add(ctx, card.id)) }
            "cancel" -> { CardJobs.cancel(ctx, card.id); ok() }
            "delete" -> { CardJobs.cancel(ctx, card.id); CardStore.delete(ctx, card.id); CardJobs.changed(); ok() }
            else -> fail("unknown_method")
        }
    }

    private fun status(ctx: Context, card: Card): JSONObject {
        val live = CardJobs.live.value
        val state = CardJobs.state(card)
        val answer = ok().put("id", card.id).put("title", card.request.title).put("state", state)
        if (state == "running") answer.put("stage", live.stage).put("percent", live.percent)
        if (state == CardStore.ERROR) answer.put("message", card.error.ifEmpty { "Сборка прервалась, попросите ещё раз" })
        if (state == CardStore.DONE) {
            val uri = CardStore.uri(ctx, card) ?: return answer.put("state", CardStore.ERROR).put("message", "Файл удалён")
            ctx.grantUriPermission(RayaInstaller.PACKAGE, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            answer.put("text", card.request.text).put("uri", uri.toString()).put("mime", card.mime).put("seconds", card.seconds).put("credits", JSONArray(card.credits))
                .put("notes", JSONArray(card.notes)).put("sample_voice", card.sampleVoice)
        }
        return answer
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?) = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}
