package com.brahmadeo.supertonic.tts.ambience

import android.content.Context
import com.brahmadeo.supertonic.tts.books.BookLibrary
import com.brahmadeo.supertonic.tts.books.BookMatcher
import com.brahmadeo.supertonic.tts.books.SceneIndex

/** «Акустика помещения для голоса»: a light reverb on the synthesized speech by the kind of place of the scene (the LLM
 * names it with the setting): dry outdoors, a short small room, a long hall or cave. Freeverb (8 combs + 4 all-passes)
 * on 16-bit mono at the output rate, a few operations per sample; mixed very low (7–14 %), so it colours, never blurs.
 * Conservative on purpose: a piece whose place is unknown is dry after three misses, never echoing a place the
 * character has already left.
 * Off by default (own switch); the room is part of the audio cache key. No tail is added: pauses stay as they are. */
object VoiceRoom {
    const val KEY = "ambience_room"
    /** [size]: comb feedback (decay); [damp]: high-frequency loss; [wet]: share of the reverb in the mix. */
    data class Room(val name: String, val size: Float, val damp: Float, val wet: Float,
                    /** Приглушение самого голоса (0 — нет, 1 — как из-за закрытого окна): низкие частоты проходят,
                     * высокие гаснут. В салоне машины, за стеной, в вагоне голос звучит именно так. */
                    val muffle: Float = 0f,
                    /** A distinct echo (tunnel, gorge): delay, feedback and level of a repeating reflection; 0 — none. */
                    val echoMs: Int = 0, val echoFeedback: Float = 0f, val echoLevel: Float = 0f)
    /** «Сила эха и реверберации», 0–200 % (100 — as tuned); part of the audio cache key. */
    const val STRENGTH = "ambience_room_strength"
    fun strength(context: Context) = context.getSharedPreferences("SupertonicPrefs", 0).getInt(STRENGTH, 100).coerceIn(0, 200)

    val ROOMS = mapOf(
        "room" to Room("room", 0.70f, 0.47f, 0.07f),
        "large_room" to Room("large_room", 0.80f, 0.42f, 0.09f),
        "hall" to Room("hall", 0.88f, 0.32f, 0.12f),
        "bathroom" to Room("bathroom", 0.68f, 0.12f, 0.10f),   // small, hard tiles: short and bright
        // Салон машины, вагон, карета: короткий отклик и сильное приглушение верха — голос «из-за стекла».
        "vehicle" to Room("vehicle", 0.55f, 0.70f, 0.05f, muffle = 0.70f),
        "car" to Room("car", 0.55f, 0.70f, 0.05f, muffle = 0.70f),
        // Подъезд, лестничная клетка, узкий коридор: камень и эхо, но без гула собора.
        "stairwell" to Room("stairwell", 0.86f, 0.32f, 0.11f, echoMs = 120, echoFeedback = 0.24f, echoLevel = 0.09f),
        "corridor" to Room("corridor", 0.78f, 0.40f, 0.10f),
        "cave" to Room("cave", 0.92f, 0.22f, 0.14f, echoMs = 140, echoFeedback = 0.22f, echoLevel = 0.10f),
        "tunnel" to Room("tunnel", 0.90f, 0.27f, 0.13f, echoMs = 210, echoFeedback = 0.30f, echoLevel = 0.14f),
    )

    fun enabled(context: Context) = context.getSharedPreferences("SupertonicPrefs", 0).getBoolean(KEY, false)

    private val continuity = RoomContinuity<Room>(maxMisses = 3)

    /** The room of [text] in the book being read (its scene's acoustics), the previous one for a piece without a hit,
     * null outdoors, outside scenes or with the switch off. */
    fun forText(context: Context, text: String, dialogue: Boolean = true): Room? {
        if (!enabled(context)) return null
        val book = BookMatcher.recognised.value?.book ?: return null.also { continuity.reset() }
        val scenes = runCatching { BookLibrary.scenes(context, book) }.getOrNull() ?: return null
        // Консервативно: эхо только у известного места. Неизвестный кусок продолжает предыдущее место не больше
        // трёх раз подряд — если система потеряла место (герой вышел на улицу, а разметки нет), голос звучит сухо.
        val room = when (val found = scenes.find(text, emptyList())) {
            is SceneIndex.At -> continuity.at(ROOMS[acoustics(found.location)])
            SceneIndex.Outside -> continuity.outside()
            SceneIndex.Unknown -> continuity.unknown()
        }
        // The verbose trace shows which room the voice gets (logged when it changes).
        AmbienceScenes.trace(context, "voice room ${room?.name ?: "dry"}${if (dialogue) " (line)" else " (author: dry)"}")
        // The headphone scene (Steam Audio) builds the room itself, with real geometry: no second reverb on top,
        // only the «through the glass» muffling of a car stays (its own cache key).
        if (room != null && com.brahmadeo.supertonic.tts.spatial.HeadphoneScene.roomActive(context))
            return room.takeIf { dialogue && it.muffle > 0f }?.copy(name = room.name + "~hp", wet = 0f, echoMs = 0, echoLevel = 0f)
        return room.takeIf { dialogue }
    }

    private val spaceContinuity = RoomContinuity<String>(maxMisses = 3)
    /** The space of [text] for the headphone scene, independent of the reverb switch: «outdoor», a key of [ROOMS], or
     * null when no book / no scene is known (an ordinary room). Only [live] pieces move the continuity. */
    fun spaceOf(context: Context, text: String, live: Boolean): String? {
        val book = BookMatcher.recognised.value?.book ?: return null
        val scenes = runCatching { BookLibrary.scenes(context, book) }.getOrNull() ?: return null
        val found = scenes.find(text, emptyList())
        if (!live) return (found as? SceneIndex.At)?.let { acoustics(it.location) }
        return when (found) {
            is SceneIndex.At -> spaceContinuity.at(acoustics(found.location))
            SceneIndex.Outside -> spaceContinuity.outside()
            SceneIndex.Unknown -> spaceContinuity.unknown()
        }
    }

    /** Акустика места из книги; если разметка её не дала или написала незнакомое слово, она определяется по самому
     * названию места обычными словами (улица, комната, коридор, подвал…), а не молчаливой сухостью комнаты. */
    fun acoustics(location: SceneIndex.Location) = RoomAcoustics.ofLocation(location.acoustics, location.name, location.sound, ROOMS.keys)

    /** Streaming reverb of 16-bit little-endian mono PCM at [rate]. */
    class Stream(rate: Int, private val room: Room, strength: Int = 100) {
        private val scale = rate / 44100f
        private val amount = strength / 100f
        private val wetMix = (room.wet * amount).coerceAtMost(0.4f)
        private val echo = FloatArray(if (room.echoMs > 0) maxOf(1, room.echoMs * rate / 1000) else 0)
        private var echoAt = 0
        private val combs = intArrayOf(1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617).map { Comb((it * scale).toInt().coerceAtLeast(8)) }
        private val passes = intArrayOf(556, 441, 341, 225).map { AllPass((it * scale).toInt().coerceAtLeast(4)) }
        private var odd: Byte? = null
        // Приглушение: два однополюсных фильтра подряд — верх гаснет плавно, без «бульканья».
        private var low1 = 0f
        private var low2 = 0f

        private inner class Comb(n: Int) {
            val buf = FloatArray(n); var i = 0; var store = 0f
            fun run(x: Float): Float {
                val y = buf[i]
                store = y * (1 - room.damp) + store * room.damp
                buf[i] = x + store * room.size
                if (++i == buf.size) i = 0
                return y
            }
        }
        private class AllPass(n: Int) {
            val buf = FloatArray(n); var i = 0
            fun run(x: Float): Float {
                val b = buf[i]; val y = -x + b
                buf[i] = x + b * 0.5f
                if (++i == buf.size) i = 0
                return y
            }
        }

        fun feed(bytes: ByteArray): ByteArray {
            val data = odd?.let { byteArrayOf(it) + bytes } ?: bytes
            val n = data.size / 2
            odd = if (data.size % 2 == 1) data.last() else null
            val out = ByteArray(n * 2)
            for (k in 0 until n) {
                val raw = ((data[2 * k].toInt() and 255) or (data[2 * k + 1].toInt() shl 8)).toShort() / 32768f
                val x = if (room.muffle > 0f) {
                    val a = (1f - room.muffle * 0.85f).coerceIn(0.02f, 1f)
                    low1 += a * (raw - low1); low2 += a * (low1 - low2); low2
                } else raw
                var wet = 0f
                for (c in combs) wet += c.run(x * 0.015f)
                for (a in passes) wet = a.run(wet)
                var y = x * (1 - wetMix) + wet * 3f * wetMix
                if (echo.isNotEmpty()) {
                    // A repeating reflection off far walls: the delayed sound, fed back a little each time.
                    val e = echo[echoAt]
                    echo[echoAt] = x + e * room.echoFeedback
                    if (++echoAt == echo.size) echoAt = 0
                    y += e * room.echoLevel * amount
                }
                y = y.coerceIn(-1f, 1f)
                val s = (y * 32767f).toInt()
                out[2 * k] = s.toByte(); out[2 * k + 1] = (s shr 8).toByte()
            }
            return out
        }
    }
}
