package com.brahmadeo.supertonic.tts.spatial

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin

/** Run against the real host JNI library with -Dmytts.spatial.native=true; ordinary JVM CI has no ARM library. */
class NativeSceneTest {
    @Before fun nativeLibrary() {
        assumeTrue(System.getProperty("mytts.spatial.native") == "true")
        assertTrue(SteamAudio.loaded)
    }

    @Test fun separateSourcesNeverShareConvolutionHistory() {
        val x = FloatArray(4096) { sin(it * 0.11f) * 0.1f }
        SteamVoice(24000).use { a -> SteamVoice(24000).use { b ->
            repeat(4) {
                a.process(x, x.size, 45f, 1.2f, 0.55f)
                val silence = b.process(FloatArray(1024), 1024, 45f, 1.2f, 0.55f)
                assertTrue(silence.take(2048).all { it == 0f })
            }
        } }
    }

    /** A released renderer's places are reused (no second ray tracing): the next renderer gets the same room and
     * none of the old sound. Steam Audio's reset would have dropped the room, so its absence is checked too. */
    @Test fun reusedPlacesKeepTheirRoomAndLoseTheirHistory() {
        val x = FloatArray(9600) { sin(it * 0.11f) * 0.1f }
        val dry = SteamVoice(24000).use { it.process(x, x.size, 135f, 1.2f, 0f).copyOf() }
        fun roomOf(y: FloatArray) = Math.sqrt(y.indices.sumOf { ((y[it] - dry[it]) * (y[it] - dry[it])).toDouble() } / y.size)
        val first = SteamVoice(24000).use { v -> roomOf(v.process(x, x.size, 135f, 1.2f, 0.55f)) }
        assertTrue(first > 0.005)
        repeat(3) {
            SteamVoice(24000).use { v ->
                assertTrue(v.process(FloatArray(2048), 2048, 135f, 1.2f, 0.55f).all { it == 0f })
            }
            val again = SteamVoice(24000).use { v -> roomOf(v.process(x, x.size, 135f, 1.2f, 0.55f)) }
            assertEquals(first, again, first * 0.1)
        }
    }

    @Test fun requestEndDeliversLastSampleAndNeverReplaysIt() {
        SteamSpeech(24000, 0, false).use { r ->
            val pcm = ByteArray(2000); pcm[1999] = 32 // final sample = 8192
            val out = r.feed(pcm, 0f) + r.finish()
            assertEquals(4000, out.size)
            assertTrue(abs(sample(out, 1998)) >= 8190)
            assertEquals(0, r.finish().size)
            r.newRequest()
            assertTrue((r.feed(ByteArray(2000), 0f) + r.finish()).all { it == 0.toByte() })
        }
    }

    @Test fun arbitraryChunksPreserveLengthAndOutputAcrossRates() {
        for (rate in listOf(8000, 16000, 22050, 24000, 44100, 48000, 96000)) {
            val data = ByteArray(6002) { ((it * 17) % 67).toByte() }
            val one = SteamSpeech(rate, 0).use { it.feed(data, 40f) + it.finish() }
            val split = SteamSpeech(rate, 0).use { r ->
                var out = ByteArray(0); var at = 0
                while (at < data.size) { val end = minOf(data.size, at + 137); out += r.feed(data.copyOfRange(at, end), 40f); at = end }
                out + r.finish()
            }
            assertEquals(rate.toString(), data.size * 2, one.size)
            assertArrayEquals(rate.toString(), one, split)
        }
    }

    @Test fun referenceLevelDoesNotJumpWhenSpatializationIsEnabled() {
        val rate = 24000
        val data = ByteArray(rate * 2)
        for (i in 0 until rate) {
            val v = ((sin(i * 0.11) + 0.4 * sin(i * 0.29)) * 4000).toInt()
            data[2 * i] = v.toByte(); data[2 * i + 1] = (v shr 8).toByte()
        }
        fun energy(pcm: ByteArray) = (0 until pcm.size / 2).sumOf { sample(pcm, it).toDouble().let { v -> v * v } } / (pcm.size / 2)
        val dry = energy(data)
        for (angle in listOf(-55f, -35f, 0f, 35f, 55f)) {
            val out = SteamSpeech(rate, 0).use { it.feed(data, angle) + it.finish() }
            val db = 10 * kotlin.math.log10(energy(out) / dry)
            assertTrue("$angle: $db dB", abs(db) < 2.5)
        }
    }

    private fun sample(data: ByteArray, at: Int) = ((data[2 * at].toInt() and 255) or (data[2 * at + 1].toInt() shl 8)).toShort().toInt()
}
