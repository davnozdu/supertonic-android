package com.brahmadeo.supertonic.tts.books

import android.content.Context
import com.brahmadeo.supertonic.tts.utils.AssetManager

object VoiceFavorites {
    private fun key(ctx: Context, voice: String) = BookVoiceBundle.originalKey(ctx, voice) ?: BookVoiceRef.parse(voice)?.key ?: BookVoiceRef(AssetManager.getModelType(ctx), voice).key
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("voice_favorites", Context.MODE_PRIVATE)
    fun contains(ctx: Context, voice: String) = key(ctx, voice) in prefs(ctx).getStringSet("voices", emptySet()).orEmpty()
    fun toggle(ctx: Context, voice: String) {
        val all = prefs(ctx).getStringSet("voices", emptySet()).orEmpty().toMutableSet(); val k = key(ctx, voice)
        if (!all.remove(k)) all.add(k)
        prefs(ctx).edit().putStringSet("voices", all).apply(); BookVoices.clear()
    }
}
