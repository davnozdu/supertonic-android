package com.brahmadeo.supertonic.tts.spatial

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer

/** Runs on the decoder audio thread, not the UI. No whole-file buffers, derived WAVs or preparation wait.
 * Each background layer/player owns its own history; seeking/stop flush it, pause preserves it. */
@androidx.media3.common.util.UnstableApi
/** [toAngle]: a moving action (footsteps of a character walking away): starts at [angle], walks to [toAngle]. */
internal class SceneAudioProcessor(private val ctx: Context, private val music: Boolean, private val angle: Float?,
                                   private val toAngle: Float? = null, private val fromNear: Float = 1f,
                                   private val toNear: Float = fromNear) : BaseAudioProcessor() {
    private var started = false
    private var bed: BinauralBed? = null
    private var point: BinauralPoint? = null
    private var room: VoiceRoomRender? = null
    // Steam Audio (ARM): the bed as virtual 5.1 in the ray-traced room, an action as a placed source in it.
    private var steamBed: SteamBed? = null
    private var steamPoint: SteamVoice? = null
    private var nearField: NearField? = null
    private var scratch = FloatArray(0)
    // «Голос поверх фона», как в кино: while speech sounds, the speech band (~2.5 kHz, wide) of a location bed or the
    // music dips by up to [CARVE_DB] — the bed keeps its body and air but leaves room for the voice; between phrases
    // it comes back whole. Smooth both ways (≈300 ms in, ≈800 ms out). Not for action sounds.
    private var carve = 0f
    private val bandL = Peak(); private val bandR = Peak()
    private class Peak {
        var b0 = 1f; var b1 = 0f; var b2 = 0f; var a1 = 0f; var a2 = 0f; var z1 = 0f; var z2 = 0f
        fun set(rate: Int, hz: Double, q: Double, db: Float) {
            val a = Math.pow(10.0, db / 40.0); val w = 2 * Math.PI * hz / rate; val al = Math.sin(w) / (2 * q); val c = Math.cos(w)
            val n = 1 + al / a
            b0 = ((1 + al * a) / n).toFloat(); b1 = (-2 * c / n).toFloat(); b2 = ((1 - al * a) / n).toFloat()
            a1 = (-2 * c / n).toFloat(); a2 = ((1 - al / a) / n).toFloat()
        }
        fun run(x: Float): Float { val y = b0 * x + z1; z1 = b1 * x - a1 * y + z2; z2 = b2 * x - a2 * y; return y }
    }
    private fun carveBuffer(y: FloatArray, n: Int) {
        if (angle != null) return
        val want = if (com.brahmadeo.supertonic.tts.ambience.AmbiencePlayer.speechNow) 1f else 0f
        val ms = n * 1000f / inputAudioFormat.sampleRate
        carve = if (want > carve) minOf(want, carve + ms / 300f) else maxOf(want, carve - ms / 800f)
        if (carve < 0.01f) return
        bandL.set(inputAudioFormat.sampleRate, 2500.0, 0.6, -CARVE_DB * carve); bandR.set(inputAudioFormat.sampleRate, 2500.0, 0.6, -CARVE_DB * carve)
        for (i in 0 until n) { y[2 * i] = bandL.run(y[2 * i]); y[2 * i + 1] = bandR.run(y[2 * i + 1]) }
    }
    private companion object { const val CARVE_DB = 6f }
    private var space: String? = null
    private var channels = 2
    private var depth = -1
    private var head = ""
    private var active = false
    private var steam = false
    private var skip = SteamAudio.FRAME
    private var received = false
    private var renderedFrames = 0L
    @Volatile var leftGain = 1f
    @Volatile var rightGain = 1f
    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.channelCount !in 1..2)
            throw UnhandledAudioFormatException(inputAudioFormat)
        channels = inputAudioFormat.channelCount
        return AudioFormat(inputAudioFormat.sampleRate, 2, C.ENCODING_PCM_16BIT)
    }
    private var transitionFadeTotal = 0
    private var transitionFadeLeft = 0
    private fun drop(midStream: Boolean = false) {
        bed = null; point = null; room = null; depth = -1
        steamBed?.close(); steamBed = null; steamPoint?.close(); steamPoint = null; started = false; nearField = null
        // На смене схемы посреди потока пропускаем 256 стартовых нулей FIFO нового рендерера (иначе будет
        // 5.8 мс мёртвой тишины) и мягко поднимаем громкость за 15 мс на реальном звуке.
        skip = SteamAudio.FRAME
        if (midStream) {
            transitionFadeTotal = (inputAudioFormat.sampleRate / 66).coerceAtLeast(1)
            transitionFadeLeft = transitionFadeTotal
        } else {
            received = false; renderedFrames = 0L
            transitionFadeLeft = 0
        }
        carve = 0f; bandL.z1 = 0f; bandL.z2 = 0f; bandR.z1 = 0f; bandR.z2 = 0f
    }
    override fun onFlush() {
        // При flush/seek перезапускаем уже созданный рендерер без повторного simulate() под глобальным lock.
        steamBed?.restart(); steamPoint?.restart(); started = false; nearField = null
        skip = SteamAudio.FRAME; received = false; renderedFrames = 0L; transitionFadeLeft = 0
        carve = 0f; bandL.z1 = 0f; bandL.z2 = 0f; bandR.z1 = 0f; bandR.z2 = 0f
    }
    override fun onReset() = drop(midStream = false)
    override fun queueInput(inputBuffer: ByteBuffer) {
        val use = HeadphoneScene.background(ctx)
        val wantDepth = HeadphoneScene.depth(ctx)
        val wantHead = Heads.signature(ctx)
        val wantSteam = use && SteamAudio.enabled(ctx)
        if (depth != wantDepth || active != use || head != wantHead || steam != wantSteam) {
            drop(midStream = received)
            active = use; depth = wantDepth; head = wantHead; steam = wantSteam
            if (use && SteamAudio.enabled(ctx)) {
                SteamAudio.applyHead(ctx)
                val rate = inputAudioFormat.sampleRate
                if (angle == null && depth > 0) steamBed = runCatching { SteamBed(rate, music, depth) }.getOrNull()?.takeIf { it.ok }
                if (angle != null) steamPoint = runCatching { SteamVoice(rate) }.getOrNull()?.takeIf { it.ok }
                space = com.brahmadeo.supertonic.tts.llm.VoiceEffects.lastSpace   // the action happens where the scene is
            }
        }
        if (steamBed != null || steamPoint != null) { queueSteam(inputBuffer); return }
        if (bed == null && point == null && active) {
            bed = if (use && angle == null) BinauralBed(HeadphoneScene.bank(ctx), inputAudioFormat.sampleRate, music, depth) else null
            point = if (use && angle != null) BinauralPoint(HeadphoneScene.bank(ctx), inputAudioFormat.sampleRate, angle) else null
            // An action happens in the same virtual room, a little farther than the voices (2.1 m): reflections
            // take it out of the head and give the scene depth. The background depth sets how much room.
            room = if (use && angle != null && depth > 0) VoiceRoomRender(inputAudioFormat.sampleRate, depth).also { it.place(angle, 1.4f) } else null
        }
        val out = replaceOutputBuffer(inputBuffer.remaining() / (2 * channels) * 4)
        val count = inputBuffer.remaining() / (2 * channels)
        if (scratch.size < count * 2) scratch = FloatArray(count * 2)
        var frame = 0
        while (inputBuffer.remaining() >= 2 * channels) {
            val l = inputBuffer.short / 32768f
            val r = if (channels == 2) inputBuffer.short / 32768f else l
            val p = point; val b = bed
            val a: Float; val c: Float
            if (p != null) {
                val seconds = renderedFrames.toFloat() / inputAudioFormat.sampleRate
                val travel = maxOf(kotlin.math.abs((toAngle ?: angle ?: 0f) - (angle ?: 0f)) / 90f,
                    kotlin.math.abs(toNear - fromNear), 0.01f)
                val progress = (seconds / travel).coerceIn(0f, 1f)
                val at = (angle ?: 0f) + ((toAngle ?: angle ?: 0f) - (angle ?: 0f)) * progress
                if (renderedFrames % SteamAudio.FRAME == 0L) p.place(at)
                val m = (l + r) * 0.5f; p.push(m); val rm = room
                val near = fromNear + (toNear - fromNear) * progress
                if (rm != null) { if (renderedFrames % SteamAudio.FRAME == 0L) rm.place(at, near); rm.push(m)
                    a = p.left + rm.left; c = p.right + rm.right } else { a = p.left; c = p.right }
            }
            else if (b != null) { b.push(l, r); a = b.left; c = b.right }
            else { a = l; c = r }
            // Point sources already carry the direction in their HRIR, never pan them a second time.
            val gl = if (p != null) maxOf(leftGain, rightGain) else leftGain
            val gr = if (p != null) maxOf(leftGain, rightGain) else rightGain
            val near = fromNear + (toNear - fromNear) * walked()
            val distanceGain = if (p != null) Math.pow(1.0 / near.coerceAtLeast(0.3f), 0.6).toFloat().coerceIn(0.6f, 1.4f) else 1f
            scratch[2 * frame] = a * gl * distanceGain; scratch[2 * frame + 1] = c * gr * distanceGain
            frame++; renderedFrames++
        }
        carveBuffer(scratch, count)
        for (i in 0 until count * 2) out.putShort((safeSample(scratch[i]) * 32767f).toInt().toShort())
        out.flip()
    }

    /** 0…1: how far a walking sound got (its walk takes 1 s per 90° or per unit of distance, at least 10 ms). */
    private fun walked(): Float {
        val travel = maxOf(kotlin.math.abs((toAngle ?: angle ?: 0f) - (angle ?: 0f)) / 90f, kotlin.math.abs(toNear - fromNear), 0.01f)
        return (renderedFrames.toFloat() / inputAudioFormat.sampleRate / travel).coerceIn(0f, 1f)
    }

    private fun queueSteam(inputBuffer: ByteBuffer) {
        val n = inputBuffer.remaining() / (2 * channels)
        received = received || n > 0
        val drop = minOf(skip, n); skip -= drop
        val out = replaceOutputBuffer((n - drop) * 4)
        val sb = steamBed; val sp = steamPoint
        val y: FloatArray
        if (sb != null) {
            if (scratch.size < n * 2) scratch = FloatArray(n * 2)
            for (i in 0 until n) {
                val l = inputBuffer.short / 32768f
                scratch[2 * i] = l; scratch[2 * i + 1] = if (channels == 2) inputBuffer.short / 32768f else l
            }
            y = sb.process(scratch, n)
        } else {
            val x = sp!!.buffer(n)
            for (i in 0 until n) {
                val l = inputBuffer.short / 32768f
                x[i] = if (channels == 2) (l + inputBuffer.short / 32768f) * 0.5f else l
            }
            // An action in the same room as the voices, a little farther (2.1 m); the background depth sets the room.
            // Steam Audio walks the source from its first place to the target at walking pace (same speaker id).
            // An action in the middle sounds in front of the listener (the front plane), not inside the head.
            val at = (if (started && toAngle != null) toAngle else angle ?: 0f).let { if (it == 0f) 0.5f else it }
            // Footsteps walk with their character (the voices' 1.2 m, nearer/farther as the character goes);
            // a static action stays a little behind the voices (2.1 m).
            val near = fromNear + (toNear - fromNear) * walked()
            started = true
            // A static sound with fromNear < 1 is a close one («ASMR-близость»): fromNear × 2.1 m, near field, little room.
            val meters = if (toAngle != null) 1.2f * near else 2.1f * fromNear
            val close = if (toAngle == null && fromNear < 1f) NearField.amount(meters) else 0f
            y = sp.process(x, n, at, meters, depth / 100f * (1f - 0.85f * close), SteamAudio.kind(space))
            if (close > 0f) (nearField ?: NearField(inputAudioFormat.sampleRate).also { nearField = it }).process(y, n, at, meters)
            renderedFrames += n
        }
        if (sb != null) carveBuffer(y, n)
        val gl = if (sp != null) maxOf(leftGain, rightGain) else leftGain
        val gr = if (sp != null) maxOf(leftGain, rightGain) else rightGain
        for (i in drop until n) {
            val fade = if (transitionFadeLeft > 0) {
                val f = 1f - transitionFadeLeft.toFloat() / transitionFadeTotal
                transitionFadeLeft--
                f
            } else 1f
            out.putShort((safeSample(y[2 * i] * gl * fade) * 32767f).toInt().toShort())
            out.putShort((safeSample(y[2 * i + 1] * gr * fade) * 32767f).toInt().toShort())
        }
        out.flip()
    }
    override fun onQueueEndOfStream() {
        // Compensate the latency removed at the beginning; keep exactly the original number of PCM frames.
        if (received && (steamBed != null || steamPoint != null)) {
            // EOS may arrive before the sink retrieves the final output buffer. Do not replace that PCM.
            val pending = output.let { b -> ByteArray(b.remaining()).also { b.get(it) } }
            queueSteam(ByteBuffer.allocateDirect(SteamAudio.FRAME * channels * 2).order(java.nio.ByteOrder.nativeOrder()))
            if (pending.isNotEmpty()) {
                val tail = output.let { b -> ByteArray(b.remaining()).also { b.get(it) } }
                replaceOutputBuffer(pending.size + tail.size).put(pending).put(tail).flip()
            }
        }
    }
}
