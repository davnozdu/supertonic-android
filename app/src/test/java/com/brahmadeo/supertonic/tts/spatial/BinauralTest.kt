package com.brahmadeo.supertonic.tts.spatial

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import kotlin.math.*

class BinauralTest {
    @Test fun earlyAndLateRoomControlsAreIndependent() {
        fun render(early: Float, late: Float): FloatArray {
            val room = VoiceRoomRender(24000, 55, early, late)
            room.place(35f, 1f)
            return FloatArray(24000) { i -> room.push(if (i == 0) 0.5f else 0f); room.left }
        }
        val early = render(1f, 0f); val late = render(0f, 1f); val neither = render(0f, 0f)
        assertTrue(neither.all { it == 0f })
        assertTrue(early.take(1500).any { abs(it) > 1e-4f })
        assertTrue(early.drop(5000).all { abs(it) < 1e-8f })
        assertTrue(late.drop(5000).any { abs(it) > 1e-8f })
    }
    private fun bank(): BinauralBank {
        val file = listOf("src/main/assets/kemar_diffuse_horizontal.bin", "app/src/main/assets/kemar_diffuse_horizontal.bin")
            .map(::File).first { it.isFile }
        return BinauralBank(file.inputStream())
    }
    private fun input(n: Int) = ByteArray(n * 2).also { out ->
        for (i in 0 until n) {
            val s = (9000 * sin(i * 0.31) + 2000 * sin(i * 1.7)).toInt()
            out[2 * i] = s.toByte(); out[2 * i + 1] = (s shr 8).toByte()
        }
    }
    @Test fun centredAuthorIsBitExact() {
        val data = input(4096); val out = BinauralSpeech(bank(), 24000).feed(data, 0f)
        for (i in 0 until data.size / 2) for (ch in 0..1) {
            assertEquals(data[2 * i], out[4 * i + 2 * ch]); assertEquals(data[2 * i + 1], out[4 * i + 2 * ch + 1])
        }
    }
    @Test fun chunkBoundariesIncludingOddBytesAreTransparent() {
        val b = bank(); val data = input(5000)
        val expected = BinauralSpeech(b, 24000).feed(data, -115f)
        val stream = BinauralSpeech(b, 24000)
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < data.size) { val end = minOf(data.size, i + 317); out.write(stream.feed(data.copyOfRange(i, end), -115f)); i = end }
        assertArrayEquals(expected, out.toByteArray())
    }
    @Test fun leftAndRightPositionsSwapEars() {
        val b = bank(); val data = input(2000)
        val l = BinauralSpeech(b, 44100).feed(data, -75f)
        val r = BinauralSpeech(b, 44100).feed(data, 75f)
        for (i in 0 until data.size / 2) {
            assertEquals(l[4 * i], r[4 * i + 2]); assertEquals(l[4 * i + 1], r[4 * i + 3])
            assertEquals(l[4 * i + 2], r[4 * i]); assertEquals(l[4 * i + 3], r[4 * i + 1])
        }
    }
    @Test fun rearHasDifferentSpectralCuesFromFront() {
        val b = bank(); val data = input(2000)
        assertFalse(BinauralSpeech(b, 24000).feed(data, 40f).contentEquals(BinauralSpeech(b, 24000).feed(data, 140f)))
    }
    @Test fun resampledKernelsAreFiniteAndRetainEarDifference() {
        val b = bank()
        for (rate in listOf(8000, 16000, 22050, 24000, 44100, 48000, 96000)) {
            val (l, r) = b.kernels(rate, 75f)
            assertEquals(ceil(128 * rate / 44100.0).toInt(), l.size)
            assertTrue(l.all { it.isFinite() } && r.all { it.isFinite() })
            assertTrue(r.sumOf { (it * it).toDouble() } > l.sumOf { (it * it).toDouble() })
        }
    }
    @Test fun monoBackgroundGetsDiffuseStereoWithoutInvertingBass() {
        val bed = BinauralBed(bank(), 24000, false, 65)
        var difference = 0.0; var monoEnergy = 0.0
        for (i in 0 until 24000) {
            val x = (sin(i * 0.071) * 0.15).toFloat(); bed.push(x, x)
            assertTrue(bed.left.isFinite() && bed.right.isFinite())
            difference += abs(bed.left - bed.right)
            monoEnergy += (bed.left + bed.right).toDouble().pow(2)
        }
        assertTrue(difference > 1.0); assertTrue(monoEnergy > 100)
    }
    @Test fun zeroDepthPreservesOriginalStereoExactly() {
        val b = BinauralBed(bank(), 24000, true, 0)
        for (i in 0 until 2000) {
            val l = sin(i * 0.31).toFloat() * 0.2f; val r = cos(i * 0.51).toFloat() * 0.2f
            b.push(l, r); assertEquals(l, b.left, 0f); assertEquals(r, b.right, 0f)
        }
    }
    @Test fun bassIsPreservedInsteadOfCancelledByRearReflections() {
        for (music in listOf(false, true)) {
            val b = BinauralBed(bank(), 24000, music, 100)
            repeat(24000) { b.push(0.2f, 0.1f) }
            assertEquals(0.2f, b.left, 0.00001f); assertEquals(0.1f, b.right, 0.00001f)
        }
    }
    @Test fun overloadProtectionIsBoundedAndContinuous() {
        for (i in -10000..10000) assertTrue(abs(safeSample(i / 1000f)) <= 1f)
        assertEquals(0.5f, safeSample(0.5f), 0f)
        assertEquals(0f, safeSample(Float.NaN), 0f)
        assertEquals(safeSample(0.89f), safeSample(0.890001f), 0.00001f)
    }
    @Test fun positionsAreRepeatableFrontFirstAndIncludeRearSpeakers() {
        assertEquals(-65f, StagePlaces.angle(0, 70), 0f)
        assertEquals(65f, StagePlaces.angle(1, 70), 0f)
        assertTrue((0..1).all { abs(StagePlaces.angle(it, 70)) < 90f })
        assertTrue((0 until StagePlaces.size).any { abs(StagePlaces.angle(it, 70)) > 140f })
        assertEquals(StagePlaces.size, (0 until StagePlaces.size).map { StagePlaces.angle(it, 70) }.distinct().size)
        for (i in 0 until StagePlaces.size - 1) assertTrue(sign(StagePlaces.angle(i, 60)) != sign(StagePlaces.angle(i + 1, 60)))
        for (i in 0..30) {
            assertEquals(StagePlaces.angle(i, 60), StagePlaces.angle(i, 60), 0f); assertEquals(0f, StagePlaces.angle(i, 0), 0f)
            assertTrue(abs(StagePlaces.angle(i, 100)) <= 180f)
        }
    }
    @Test fun roomZeroIsTheAnechoicRenderer() {
        val b = bank(); val data = input(3000)
        assertArrayEquals(BinauralSpeech(b, 24000).feed(data, 75f), BinauralSpeech(b, 24000, 0).feed(data, 75f))
    }
    private fun energy(pcm: ByteArray, from: Int, to: Int): Double {
        var e = 0.0
        for (i in from until to) { val s = ((pcm[2 * i].toInt() and 255) or (pcm[2 * i + 1].toInt() shl 8)).toShort().toDouble(); e += s * s }
        return e
    }
    @Test fun roomAddsReflectionsThatDecayAndAuthorStaysExactAfterwards() {
        val b = bank(); val voice = input(4800); val silence = ByteArray(24000 * 2)
        val dry = BinauralSpeech(b, 24000).feed(voice + silence, 75f)
        val roomy = BinauralSpeech(b, 24000, 100).feed(voice + silence, 75f)
        // The room adds sound after the voice ends, and it decays.
        val afterDry = energy(dry, 2 * 4800 + 200, 2 * 4800 + 4000)
        val early = energy(roomy, 2 * 4800 + 200, 2 * 4800 + 4000)
        val late = energy(roomy, 2 * 4800 + 2 * 20000, 2 * (4800 + 24000))
        assertTrue(early > afterDry * 10 + 1e6); assertTrue(late < early / 100)
        // After a character the author (centre) is exact again once the tail has died away.
        val sp = BinauralSpeech(b, 24000, 100)
        sp.feed(voice, 75f); sp.feed(ByteArray(2 * 24000), 0f)
        val author = input(1000); val out = sp.feed(author, 0f)
        for (i in 0 until author.size / 2) for (ch in 0..1) assertEquals(author[2 * i], out[4 * i + 2 * ch])
    }
    @Test fun changingPlaceFadesTheOldTailInsteadOfCuttingIt() {
        val b = bank(); val sp = BinauralSpeech(b, 24000)
        sp.feed(input(2000), -75f)
        val next = sp.feed(ByteArray(200), 0f)  // silence from the author: the old HRIR tail is still heard briefly
        assertTrue(energy(next, 0, 20) > 0.0)
        assertEquals(0.0, energy(next, 150, 200), 0.0)
    }
    @Test fun roomIsStableAndBoundedForEveryPlaceAndDistance() {
        val b = bank()
        for (rate in listOf(16000, 24000, 48000)) for (i in 0 until StagePlaces.size) for (d in listOf(0.55f, 1f, 1.45f)) {
            val r = VoiceRoomRender(rate, 100); r.place(StagePlaces.angle(i, 100), d)
            var peak = 0f
            for (n in 0 until rate) { r.push(if (n < rate / 2) sin(n * 0.2f) * 0.9f else 0f); peak = maxOf(peak, abs(r.left), abs(r.right)) }
            assertTrue(peak.isFinite() && peak < 3f); repeat(rate * 2) { r.push(0f) }; assertFalse(r.ringing)
        }
    }
}
