package com.brahmadeo.supertonic.tts.bridge

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import com.brahmadeo.supertonic.tts.books.BookVoiceCatalog
import com.brahmadeo.supertonic.tts.books.VoiceGenderSettings
import com.brahmadeo.supertonic.tts.pocket.PocketCustomVoices
import com.brahmadeo.supertonic.tts.readers.RayaInstaller
import com.brahmadeo.supertonic.tts.utils.AssetManager
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Skaz как мост: другая программа берёт голоса, отдаёт образец и помнит место чтения, не открывая Skaz и не меняя его настроек.
 * Сама речь идёт через обычный Android TextToSpeech с именем голоса отсюда. Протокол: private/docs/bridge-api.md. */
class BridgeProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        val uid = Binder.getCallingUid(); val name = callingPackage.orEmpty()
        val answer = if (uid != Process.myUid() && !RayaInstaller.trusted(ctx, uid) && !BridgeAccess.allowed(ctx, name)) {
            BridgeAccess.refused(name); fail("not_allowed")
        } else {
            val token = Binder.clearCallingIdentity()
            try { handle(ctx, method, JSONObject(arg.orEmpty().ifBlank { "{}" }), extras, name) }
            catch (_: JSONException) { fail("bad_request") }
            catch (e: PocketCustomVoices.Failure) { fail("bad_recording").put("message", e.message) }
            catch (e: Exception) { android.util.Log.w("Bridge", "$method: ${e.javaClass.simpleName}"); fail("failed") }
            finally { Binder.restoreCallingIdentity(token) }
        }
        return Bundle().apply { putString("json", answer.toString()) }
    }

    private fun fail(code: String) = JSONObject().put("ok", false).put("error", code)
    private fun ok() = JSONObject().put("ok", true)

    private fun handle(ctx: Context, method: String, o: JSONObject, extras: Bundle?, caller: String): JSONObject = when (method) {
        "info" -> ok().put("version", 1).put("ready", AssetManager.isReady(ctx)).put("sample_ready", BookVoiceCatalog.ready(ctx, AssetManager.POCKET_MODEL))
        "voices" -> ok().put("voices", JSONArray().apply {
            val model = AssetManager.getModelType(ctx); val own = PocketCustomVoices.installed(ctx)
            for (v in (if (AssetManager.isRussianModel(ctx)) AssetManager.russianVoices(ctx) else emptyList()) + own.filter { AssetManager.ownRecording(ctx, it) != null }) {
                val key = (if (v in own) AssetManager.POCKET_MODEL else model) + "::" + v
                put(JSONObject().put("voice", "ru-supertonic-$v").put("title", BookVoiceCatalog.label(ctx, key)).put("gender", VoiceGenderSettings.gender(ctx, key).orEmpty()).put("sample", v in own))
            }
        })
        // Запись, которую человек только что сам сделал в той программе: чистится, берутся лучшие 6–10 секунд.
        "voice_import" -> {
            val uri = o.optString("uri").takeIf { it.startsWith("content://") }?.let(Uri::parse)
            if (uri == null) fail("bad_request") else if (!BookVoiceCatalog.ready(ctx, AssetManager.POCKET_MODEL)) fail("no_model") else {
                val heard = PocketCustomVoices.analyse(ctx, uri); val title = o.optString("title").trim().take(40)
                val draft = if (title.isEmpty()) heard else PocketCustomVoices.Draft(title, heard.x, heard.report)
                val clip = PocketCustomVoices.piece(draft, com.brahmadeo.supertonic.tts.pocket.PocketVoicePrep.PART_AUTO); val v = PocketCustomVoices.save(ctx, draft, clip)
                o.optString("gender").takeIf { it == "m" || it == "f" }?.let { VoiceGenderSettings.save(ctx, "${AssetManager.POCKET_MODEL}::$v", it) }
                ok().put("voice", "ru-supertonic-$v").put("notes", JSONArray(PocketCustomVoices.notes(draft, clip)))
            }
        }
        "reading_save" -> ReadingJournal.save(ctx, o, caller)?.let { BridgeEvents.reading(ctx, it, caller); ok() } ?: fail("bad_request")
        "reading" -> ReadingJournal.find(ReadingJournal.all(ctx), o)?.let { ok().put("reading", it) } ?: fail("not_found")
        "history" -> ok().put("history", JSONArray(ReadingJournal.all(ctx).map { r -> JSONObject(r.toString()).apply { remove("text"); remove("place") } }))
        "reading_forget" -> if (ReadingJournal.forget(ctx, o)) ok() else fail("not_found")
        else -> fail("unknown_method")
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?) = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}
