package com.brahmadeo.supertonic.tts.pocket

import android.content.Context
import com.brahmadeo.supertonic.tts.books.BookLibrary
import com.brahmadeo.supertonic.tts.books.BookVoices
import com.brahmadeo.supertonic.tts.utils.AssetManager
import com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache

/**
 * Every reference voice that lives in `extra-voices-v1`: the extra MP3 pack, the synthetic Russian pack
 * and packs imported from a file. One button clears all of it, so the user starts from an empty shelf and
 * imports only the voices he wants; model weights, the built-in voices and book texts are untouched.
 */
object PocketVoicePacks {
    fun installed(ctx: Context): List<String> = PocketExtraVoices.installed(ctx)

    fun removeAll(ctx: Context): Int {
        val names = installed(ctx)
        names.forEach { PocketExtraVoices.delete(ctx, it) }
        PocketLocalVoices.forget(ctx)
        // Voices that no longer exist must not stay selected: the reader would ask for a missing file.
        val left = (PocketVoices.names.map { "$it.json" } + installed(ctx) +
            PocketCustomVoices.installed(ctx)).map { it.substringBeforeLast('.') }.toSet()
        val prefs = ctx.getSharedPreferences("SupertonicPrefs", 0)
        val edit = prefs.edit()
        val selected = prefs.getString("selected_voice", "") ?: ""
        if (AssetManager.isPocket(ctx) && selected.isNotBlank() && selected.substringBeforeLast('.') !in left) {
            edit.putString("selected_voice", "alba.json")
        }
        // Only this model's roles: other engines keep their own voices.
        val rolePrefix = "multi_voice_${AssetManager.POCKET_MODEL}_"
        prefs.all.keys.filter { it.startsWith(rolePrefix) }.forEach { key ->
            val value = prefs.all[key] as? String ?: return@forEach
            if (value.isNotBlank() && value.substringBeforeLast('.') !in left) edit.remove(key)
        }
        edit.apply()
        // Books that relied on the synthetic pack must forget that choice, otherwise their plan points at
        // voices that no longer exist: redistribute with what is left.
        runCatching {
            BookLibrary.list(ctx).forEach { entry ->
                if (BookVoices.packEnabled(ctx, entry.id)) runCatching { BookVoices.setPackEnabled(ctx, entry.id, false) }
            }
        }
        ctx.getSharedPreferences("shtorm_russian_pack", 0).edit().clear().apply()
        PocketExtraVoices.invalidateCatalog()
        SpeechPreparationCache.clear()
        BookVoices.clear()
        return names.size
    }
}
