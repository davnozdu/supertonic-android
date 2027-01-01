package com.brahmadeo.supertonic.tts.spatial

import android.content.Context

object HeadphoneScene {
    const val KEY = "voice_headphone_surround"
    const val BACKGROUND = "ambience_headphone_surround"
    const val DEPTH = "ambience_headphone_depth"
    /** «Комната вокруг слушателя», 0–100 % (по умолчанию 32): лёгкие естественные отражения без гулкого эха в диалогах. */
    const val ROOM = "voice_headphone_room"
    const val DEFAULT_ROOM = 32
    fun room(ctx: Context) = ctx.getSharedPreferences("SupertonicPrefs", 0).getInt(ROOM, DEFAULT_ROOM).coerceIn(0, 100)
    const val EARLY = "voice_headphone_early"
    const val LATE = "voice_headphone_late"
    fun early(ctx: Context) = ctx.getSharedPreferences("SupertonicPrefs", 0).getInt(EARLY, 70).coerceIn(0, 100) / 100f
    fun late(ctx: Context) = ctx.getSharedPreferences("SupertonicPrefs", 0).getInt(LATE, 18).coerceIn(0, 100) / 100f
    /** Steam Audio when available (ARM), else the built-in renderer. */
    /** One renderer per output (the TTS service, the player) that lives across requests: readers send a sentence per
     * request, and the room's tail (up to 1.4 s in a hall) must flow into the next sentence, not be cut at its end.
     * Requests of one output are sequential. Recreated when the rate or the room settings change. */
    private val shared = HashMap<String, Pair<String, SpeechRenderer>>()
    private val generation = HashMap<String, Long>()
    private val lastUse = HashMap<String, Long>()
    @Synchronized fun finished(owner: String) { lastUse[owner] = System.nanoTime() }
    /** Invalidate lazily: stop may be called while the producer still uses native memory. The renderer starts
     * fresh (no old room tail); the people of the scene keep their places unless [stage] (new text in the player):
     * readers stop the engine between sentences or on pause, and the conversation must not reshuffle then — a new
     * book, chapter or scene resets it by itself. */
    @Synchronized fun invalidate(owner: String, stage: Boolean = false) {
        generation[owner] = (generation[owner] ?: 0L) + 1L
        if (stage) com.brahmadeo.supertonic.tts.llm.VoiceEffects.Turns.reset(owner)
    }
    @Synchronized fun shared(ctx: Context, rate: Int, owner: String): SpeechRenderer {
        val signature = "$rate/${room(ctx)}/${early(ctx)}/${late(ctx)}/${SteamAudio.enabled(ctx)}/${Heads.signature(ctx)}/${authorFront(ctx)}/${asmr(ctx)}/${generation[owner]}/${com.brahmadeo.supertonic.tts.llm.VoiceEffects.scope(ctx, owner)}"
        val now = System.nanoTime()
        val fresh = lastUse[owner]?.let { now - it < 2_000_000_000L } == true
        lastUse[owner] = now
        shared[owner]?.takeIf { it.first == signature && fresh }?.let { it.second.newRequest(); return it.second }
        shared.remove(owner)?.second?.close()
        return speech(ctx, rate).also { shared[owner] = signature to it }
    }

    /** The headphone room (Steam Audio) is on: the voice reverb «Акустика помещения» then stays dry. */
    fun roomActive(ctx: Context) = enabled(ctx) && room(ctx) > 0 && SteamAudio.enabled(ctx)
    /** «Автор перед слушателем» (on by default): the narrator is the foreground — right in front, close, with a
     * breath of the room — instead of inside the head. Thoughts stay inside the head. */
    const val AUTHOR_FRONT = "voice_author_front"
    fun authorFront(ctx: Context) = ctx.getSharedPreferences("SupertonicPrefs", 0).getBoolean(AUTHOR_FRONT, true)
    /** «ASMR-близость» (on by default, audio drama): sounds right at the head get the near field ([NearField]); a whisper
     * is at the ear of its side; the quiet accompanying sounds of «Спектакль» are around the head, half a metre away. */
    const val ASMR = "voice_headphone_asmr"
    fun asmr(ctx: Context) = ctx.getSharedPreferences("SupertonicPrefs", 0).getBoolean(ASMR, true)
    fun speech(ctx: Context, rate: Int): SpeechRenderer {
        if (SteamAudio.enabled(ctx)) runCatching { SteamAudio.applyHead(ctx); SteamSpeech(rate, room(ctx), authorFront(ctx), early(ctx), late(ctx), asmr(ctx)) }.getOrNull()?.takeIf { it.ok }?.let { return it }
        return BinauralSpeech(bank(ctx), rate, room(ctx), early(ctx), late(ctx))
    }
    /** «3D только в наушниках» (on by default): binaural HRTF sounds hollow/phasey on a phone speaker and wastes CPU,
     * so 3D turns off automatically on the built-in speaker and wakes right back up when headphones connect. */
    const val HEADPHONES_ONLY = "voice_headphone_only"
    fun headphonesOnly(ctx: Context) = ctx.getSharedPreferences("SupertonicPrefs", 0).getBoolean(HEADPHONES_ONLY, true)
    fun prefEnabled(ctx: Context) = ctx.getSharedPreferences("SupertonicPrefs", 0).let { it.getBoolean(KEY, true) && it.getBoolean("voice_stereo_scene", true) }
    fun isHeadphonesConnected(ctx: Context): Boolean = runCatching {
        val am = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return false
        am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).any { d ->
            when (d.type) {
                android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
                android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
                android.media.AudioDeviceInfo.TYPE_HEARING_AID -> true
                else -> android.os.Build.VERSION.SDK_INT >= 31 && (
                    d.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    d.type == android.media.AudioDeviceInfo.TYPE_BLE_BROADCAST
                )
            }
        }
    }.getOrDefault(false)
    fun enabled(ctx: Context) = prefEnabled(ctx) && (!headphonesOnly(ctx) || isHeadphonesConnected(ctx))
    fun background(ctx: Context) = enabled(ctx) && ctx.getSharedPreferences("SupertonicPrefs", 0).getBoolean(BACKGROUND, true)
    fun depth(ctx: Context) = ctx.getSharedPreferences("SupertonicPrefs", 0).getInt(DEPTH, 60).coerceIn(0, 100)
    @Volatile private var loaded: BinauralBank? = null
    fun bank(ctx: Context): BinauralBank = loaded ?: synchronized(this) {
        loaded ?: BinauralBank(ctx.assets.open("kemar_diffuse_horizontal.bin")).also { loaded = it }
    }
}
