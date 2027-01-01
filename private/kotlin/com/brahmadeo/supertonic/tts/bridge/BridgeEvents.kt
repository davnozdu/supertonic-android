package com.brahmadeo.supertonic.tts.bridge

import android.content.Context
import android.content.Intent
import com.brahmadeo.supertonic.tts.readers.RayaInstaller
import org.json.JSONObject

/** Обратная сторона моста: Skaz сам говорит «Рае», что случилось, ей не надо спрашивать по кругу. Только коды и номера,
 * без текста: подробности она берёт из [BridgeProvider] и CardProvider. Чужая программа с её именем ничего не получит. */
object BridgeEvents {
    const val ACTION = "com.davnozdu.skaz.EVENT"
    private fun send(ctx: Context, event: String, fill: Intent.() -> Unit) = runCatching {
        val uid = ctx.packageManager.getApplicationInfo(RayaInstaller.PACKAGE, 0).uid
        if (RayaInstaller.trusted(ctx, uid)) ctx.sendBroadcast(Intent(ACTION).setPackage(RayaInstaller.PACKAGE).putExtra("event", event).apply(fill))
    }
    /** Открытка собрана или не вышла: state = done / error / cancelled. */
    fun card(ctx: Context, id: String, state: String) = send(ctx, "card") { putExtra("id", id).putExtra("state", state) }
    /** Место чтения изменилось: state = reading / paused / ended. Тому, кто сам его прислал, не повторяется. */
    fun reading(ctx: Context, r: JSONObject, from: String) { if (from != RayaInstaller.PACKAGE) send(ctx, "reading") { putExtra("id", r.optString("id")).putExtra("title", r.optString("title")).putExtra("state", r.optString("state")).putExtra("percent", r.optInt("percent")) } }
}
