package com.brahmadeo.supertonic.tts.spatial

import android.content.Context

/** Steam Audio (Valve, Apache-2.0, app/src/main/cpp/spatial): HRTF voices with bilinear interpolation, a ray-traced
 * room around the listener and virtual 5.1 loudspeakers for the background. ARM builds only; elsewhere, or when the
 * library fails to load, the Kotlin renderer ([BinauralSpeech], [BinauralBed]) is used. Renderers keep a fixed
 * latency of [FRAME] samples and return exactly as many samples as they get. */
object SteamAudio {
    const val KEY = "voice_headphone_steam"
    const val FRAME = 256
    val loaded: Boolean by lazy {
        try { System.loadLibrary("phonon"); System.loadLibrary("mytts_spatial"); true }
        catch (t: Throwable) { android.util.Log.i("HeadphoneScene", "Steam Audio unavailable, built-in renderer: ${t.javaClass.simpleName}"); false }
    }
    fun enabled(ctx: Context) = ctx.getSharedPreferences("SupertonicPrefs", 0).getBoolean(KEY, true) && loaded

    @JvmStatic external fun voiceCreate(rate: Int): Long
    @JvmStatic external fun voiceProcess(handle: Long, input: FloatArray, n: Int, speaker: Int, angle: Float, elevation: Float, meters: Float, room: Float, kind: Int, out: FloatArray)
    /** Spaces with their own geometry in the native renderer (spatial.c SPACES), same order. */
    val KINDS = listOf("room", "large_room", "hall", "bathroom", "vehicle", "car", "stairwell", "corridor", "cave", "tunnel")
    /** «outdoor» → open air (-1), unknown → an ordinary room (0). */
    fun kind(space: String?): Int = if (space == "outdoor") -1 else KINDS.indexOf(space).coerceAtLeast(0)
    @JvmStatic external fun voiceRelease(handle: Long)
    @JvmStatic external fun voiceRestart(handle: Long)
    @JvmStatic external fun bedCreate(rate: Int, music: Boolean, depth: Int): Long
    @JvmStatic external fun bedProcess(handle: Long, input: FloatArray, n: Int, out: FloatArray)
    @JvmStatic external fun bedRelease(handle: Long)
    @JvmStatic external fun bedRestart(handle: Long)
    @JvmStatic external fun setHrtf(path: String?)
    @Volatile private var appliedHead: String? = null
    /** Make the chosen head current for renderers created from now on. */
    fun applyHead(ctx: Context) {
        val path = Heads.path(ctx) ?: ""
        if (path != appliedHead) { setHrtf(path); appliedHead = path }
    }

    /** Bed level matched to the original (partly correlated noise, like real beds); a farther bed up to 1 dB quieter. */
    private val gains = java.util.concurrent.ConcurrentHashMap<String, Float>()
    fun bedGain(rate: Int, music: Boolean, depth: Int): Float = gains.getOrPut("$rate/$music/$depth/$appliedHead") {
        val probe = SteamBed(rate, music, depth, 1f)
        if (!probe.ok) return@getOrPut 1f
        val rnd = java.util.Random(7); val n = rate / 3
        val input = FloatArray(n * 2)
        for (i in 0 until n) {
            val c = rnd.nextGaussian().toFloat()
            input[2 * i] = 0.1f * (0.7f * c + 0.3f * rnd.nextGaussian().toFloat())
            input[2 * i + 1] = 0.1f * (0.7f * c + 0.3f * rnd.nextGaussian().toFloat())
        }
        val out = probe.process(input, n)
        probe.close()
        var ein = 0.0; var eout = 0.0
        for (i in FRAME * 2 until n * 2) { ein += input[i - FRAME * 2] * input[i - FRAME * 2]; eout += out[i] * out[i] }
        (Math.sqrt(ein / eout.coerceAtLeast(1e-12)) * Math.pow(10.0, -depth / 2000.0)).toFloat()
    }
}

/** A voice (or one action sound) placed on the stage. Not thread-safe: one producer thread. */
class SteamVoice(rate: Int) : AutoCloseable {
    private val handle = java.util.concurrent.atomic.AtomicLong(SteamAudio.voiceCreate(rate))
    val ok get() = handle.get() != 0L
    private var input = FloatArray(0)
    private var output = FloatArray(0)
    /** [samples] mono → interleaved stereo of the same length. */
    fun process(samples: FloatArray, n: Int, angle: Float, meters: Float, room: Float, kind: Int = 0, elevation: Float = 0f, speaker: Int = 1): FloatArray {
        if (output.size < n * 2) output = FloatArray(n * 2)
        val h = handle.get()
        if (h != 0L) SteamAudio.voiceProcess(h, samples, n, speaker, angle, elevation, meters, room, kind, output)
        return output
    }
    fun buffer(n: Int): FloatArray { if (input.size < n) input = FloatArray(n); return input }
    fun restart() { val h = handle.get(); if (h != 0L) SteamAudio.voiceRestart(h) }
    override fun close() { val h = handle.getAndSet(0L); if (h != 0L) SteamAudio.voiceRelease(h) }
    protected fun finalize() = close()
}

/** A background layer (location ambience or music) as virtual 5.1 in the room, [gain] for level matching. */
class SteamBed(rate: Int, music: Boolean, depth: Int, private val gain: Float = SteamAudio.bedGain(rate, music, depth)) : AutoCloseable {
    private val handle = java.util.concurrent.atomic.AtomicLong(SteamAudio.bedCreate(rate, music, depth))
    val ok get() = handle.get() != 0L
    private var output = FloatArray(0)
    /** [stereo] interleaved, [n] frames → interleaved output (scaled by the level match). */
    fun process(stereo: FloatArray, n: Int): FloatArray {
        if (output.size < n * 2) output = FloatArray(n * 2)
        val h = handle.get()
        if (h != 0L) SteamAudio.bedProcess(h, stereo, n, output)
        if (gain != 1f) for (i in 0 until n * 2) output[i] *= gain
        return output
    }
    fun restart() { val h = handle.get(); if (h != 0L) SteamAudio.bedRestart(h) }
    override fun close() { val h = handle.getAndSet(0L); if (h != 0L) SteamAudio.bedRelease(h) }
    protected fun finalize() = close()
}

/** [SpeechRenderer] on Steam Audio: characters at their places in the ray-traced room, the author dry in the head.
 * [room] 0–100 (the «Комната вокруг слушателя» slider) scales the reflections; the delivery's distance too. */
class SteamSpeech(private val rate: Int, private val room: Int, private val authorFront: Boolean = true,
                  private val early: Float = 1f, private val late: Float = 0.5f,
                  private val asmr: Boolean = false) : SpeechRenderer {
    private val voice = SteamVoice(rate)
    private val nearField = if (asmr) NearField(rate) else null
    val ok get() = voice.ok
    private var odd: Byte? = null
    private var skip = SteamAudio.FRAME
    private var received = false
    private data class Pose(val angle: Float, val distance: Float, val space: String?, val elevation: Float, val near: Float, val who: Int)
    private var pose = Pose(0f, 1f, null, 0f, 1f, 1)
    private var diffuse: VoiceRoomRender? = null
    private var fadingDiffuse: VoiceRoomRender? = null
    private var diffuseFadeTotal = 0
    private var diffuseFadeLeft = 0
    private var diffuseSpace: String? = "~unset"
    private val delayed = FloatArray(SteamAudio.FRAME)
    private var delayAt = 0
    override fun newRequest() { odd = null; skip = SteamAudio.FRAME; received = false; voice.restart(); delayed.fill(0f); delayAt = 0 }
    override fun feed(bytes: ByteArray, angle: Float, distance: Float, space: String?, elevation: Float, near: Float, who: Int): ByteArray {
        val data = odd?.let { byteArrayOf(it) + bytes } ?: bytes
        odd = if (data.size % 2 != 0) data.last() else null
        val n = data.size / 2
        if (n == 0) return ByteArray(0)
        received = true
        pose = Pose(angle, distance, space, elevation, near, who)
        val x = voice.buffer(n)
        for (i in 0 until n) x[i] = ((data[2 * i].toInt() and 255) or (data[2 * i + 1].toInt() shl 8)).toShort() / 32768f
        // The author in front (foreground): just ahead, about a metre, a breath of the room; a thought (distance 0)
        // and the author with the switch off stay dry inside the head.
        val front = angle == 0f && authorFront && distance > 0f
        // «ASMR-близость»: a character's whisper is at the ear of their side (30 cm), not across the room.
        val whisper = asmr && !front && angle != 0f && kotlin.math.abs(distance - com.brahmadeo.supertonic.tts.llm.VoiceEffects.WHISPER) < 0.01f
        val a = if (front) 0.5f else if (whisper) Math.signum(angle) * 75f else angle
        val meters = if (front) 0.9f else if (whisper) 0.3f else 1.2f * near
        // Right at the head the room is barely heard (ASMR is dry and intimate).
        val dry = 1f - NearField.amount(meters).let { if (asmr) it * 0.85f else 0f }
        // Farther away (walked off): relatively more room; nearer: less. Characters stand at 1.2 m — close, clear,
        // with restrained dialogue reverb (0.65× early, 0.6× late) so conversations stay crisp without echo.
        val gain = room.coerceIn(0, 100) / 100f * distance * near * (if (front) 0.18f else 0.65f) * dry
        val y = voice.process(x, n, a, meters, gain * early, SteamAudio.kind(space), elevation, if (front) 1 else who)
        nearField?.process(y, n, a, meters)
        if (space != diffuseSpace) {
            diffuseSpace = space
            val prevDiffuse = diffuse
            val decay = when (space) { "hall", "cave", "tunnel" -> 0.65f; "stairwell" -> 0.55f; "car", "vehicle" -> 0.12f; else -> 0.25f }
            diffuse = if (space == "outdoor" || room == 0 || late == 0f) null else VoiceRoomRender(rate, room, 0f, late * 0.6f, decay)
            if (prevDiffuse != null) {
                fadingDiffuse = prevDiffuse
                diffuseFadeTotal = (rate / 5).coerceAtLeast(1) // 200 ms smooth reverb tail crossfade
                diffuseFadeLeft = diffuseFadeTotal
            }
        }
        diffuse?.place(a, near)
        for (i in 0 until n) {
            val prev = delayed[delayAt]; delayed[delayAt] = if (distance > 0f) x[i] * distance * (if (front) 0.2f else 1f) * dry else 0f
            delayAt = (delayAt + 1) % delayed.size
            if (diffuseFadeLeft > 0) {
                val t = diffuseFadeLeft.toFloat() / diffuseFadeTotal
                fadingDiffuse?.let { it.push(0f); y[2 * i] += it.left * t; y[2 * i + 1] += it.right * t }
                diffuse?.let { it.push(prev); val w = 1f - t; y[2 * i] += it.left * w; y[2 * i + 1] += it.right * w }
                diffuseFadeLeft--
                if (diffuseFadeLeft == 0) fadingDiffuse = null
            } else {
                diffuse?.let { it.push(prev); y[2 * i] += it.left; y[2 * i + 1] += it.right }
            }
        }
        val drop = minOf(skip, n); skip -= drop
        val out = ByteArray((n - drop) * 4)
        for (i in drop until n) { pcm16(out, (i - drop) * 4, y[2 * i]); pcm16(out, (i - drop) * 4 + 2, y[2 * i + 1]) }
        return out
    }
    override fun finish(): ByteArray {
        if (!received) return ByteArray(0)
        val p = pose
        val tail = feed(ByteArray(SteamAudio.FRAME * 2), p.angle, p.distance, p.space, p.elevation, p.near, p.who)
        newRequest()
        return tail
    }
    override fun close() = voice.close()
}
