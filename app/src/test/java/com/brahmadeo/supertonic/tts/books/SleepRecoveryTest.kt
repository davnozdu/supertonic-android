package com.brahmadeo.supertonic.tts.books

import com.brahmadeo.supertonic.tts.books.smart.SleepJournal
import com.brahmadeo.supertonic.tts.books.smart.SmartPrompts
import com.brahmadeo.supertonic.tts.books.smart.SmartText
import com.brahmadeo.supertonic.tts.service.ExternalAudioSleep
import com.brahmadeo.supertonic.tts.service.SleepPcm
import com.brahmadeo.supertonic.tts.service.SleepTimer
import com.brahmadeo.supertonic.tts.service.WatchSleep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SleepRecoveryTest {
    private val min = 60_000L

    @Test fun watchSleepSkipsInitialAwakeInBedStage() {
        val t0 = 1_700_000_000_000L
        val stages = listOf(
            WatchSleep.StagePoint(t0, t0 + 18 * min, awake = true),
            WatchSleep.StagePoint(t0 + 18 * min, t0 + 90 * min, awake = false),
            WatchSleep.StagePoint(t0 + 90 * min, t0 + 95 * min, awake = true),
        )
        assertEquals(t0 + 18 * min, WatchSleep.extractFellAsleepMs(t0, t0 + 420 * min, stages))
        // Empty stages fall back to session start.
        assertEquals(t0, WatchSleep.extractFellAsleepMs(t0, t0 + 420 * min, emptyList()))
    }

    @Test fun watchSleepMatchesReadingSessionAndIgnoresOtherNights() {
        val t0 = 1_700_000_000_000L
        val oldNight = WatchSleep.SleepWindow(t0 - 24 * 60 * min, t0 - 16 * 60 * min, t0 - 24 * 60 * min, "Pixel Watch / Fitbit")
        val tonight = WatchSleep.SleepWindow(t0 + 22 * min, t0 + 450 * min, t0 + 10 * min, "Pixel Watch / Fitbit")
        val matched = WatchSleep.matchSleepToReading(listOf(oldNight, tonight), t0, t0 + 60 * min)
        assertEquals(tonight, matched)
        assertNull(WatchSleep.matchSleepToReading(listOf(oldNight), t0, t0 + 60 * min))
    }

    @Test fun vitalsInferenceDetectsCalmHrDropAndRejectsWalking() {
        val t0 = 1_700_000_000_000L
        val hr = listOf(
            WatchSleep.HrSample(t0, 74, "Pixel Watch / Fitbit"),
            WatchSleep.HrSample(t0 + 5 * min, 70, "Pixel Watch / Fitbit"),
            WatchSleep.HrSample(t0 + 10 * min, 59, "Pixel Watch / Fitbit"),
            WatchSleep.HrSample(t0 + 15 * min, 58, "Pixel Watch / Fitbit"),
            WatchSleep.HrSample(t0 + 20 * min, 57, "Pixel Watch / Fitbit"),
            WatchSleep.HrSample(t0 + 26 * min, 56, "Pixel Watch / Fitbit"),
        )
        val inferred = WatchSleep.inferSleepFromVitals(hr, restingBpm = 58, steps = emptyList(), readStartMs = t0, readEndMs = t0 + 40 * min)
        assertNotNull(inferred)
        assertEquals(t0 + 10 * min, inferred!!.fellAsleepAt)
        assertTrue(inferred.fromVitals)

        // Walking during the calm window invalidates sleep inference.
        val walking = listOf(WatchSleep.StepSpan(t0 + 14 * min, t0 + 16 * min, 45L))
        assertNull(WatchSleep.inferSleepFromVitals(hr, restingBpm = 58, steps = walking, readStartMs = t0, readEndMs = t0 + 40 * min))
    }

    @Test fun liveVitalsDistinguishesWalkingFromSleep() {
        val now = 1_700_000_000_000L
        val walking = WatchSleep.assessVitalsLive(
            hrSamples = listOf(WatchSleep.HrSample(now - 5 * min, 60)),
            restingBpm = 58,
            steps = listOf(WatchSleep.StepSpan(now - 3 * min, now - 1 * min, 30L)),
            nowMs = now,
        )
        assertEquals(WatchSleep.LiveState.AWAKE, walking.state)

        val sleeping = WatchSleep.assessVitalsLive(
            hrSamples = listOf(
                WatchSleep.HrSample(now - 18 * min, 58),
                WatchSleep.HrSample(now - 12 * min, 57),
                WatchSleep.HrSample(now - 6 * min, 56),
                WatchSleep.HrSample(now - 1 * min, 57),
            ),
            restingBpm = 58,
            steps = emptyList(),
            nowMs = now,
        )
        assertEquals(WatchSleep.LiveState.LIKELY_ASLEEP, sleeping.state)

        val drowsy = WatchSleep.assessVitalsLive(
            hrSamples = listOf(
                WatchSleep.HrSample(now - 8 * min, 64),
                WatchSleep.HrSample(now - 4 * min, 63),
                WatchSleep.HrSample(now - 1 * min, 62),
            ),
            restingBpm = 58,
            steps = emptyList(),
            nowMs = now,
        )
        assertEquals(WatchSleep.LiveState.DROWSY, drowsy.state)

        // Smart Sleep wind-down gently lowers volume by time and drowsiness steps.
        assertEquals(1.0f, SleepTimer.computeWindDownGain(40 * min, 60 * min, 0), 0.001f)
        val halfWind = SleepTimer.computeWindDownGain(5 * min, 60 * min, 0)
        assertTrue(halfWind in 0.75f..0.85f)
        val drowsy1 = SleepTimer.computeWindDownGain(40 * min, 60 * min, 1)
        val drowsy3 = SleepTimer.computeWindDownGain(40 * min, 60 * min, 3)
        assertTrue(drowsy1 < 0.9f && drowsy3 < drowsy1 && drowsy3 >= 0.55f)

        // Rapid breathing marks awake; slow breathing + HRV accelerates calm sleep detection to 10 min.
        val fastBreath = WatchSleep.assessVitalsLive(emptyList(), restingBpm = 58, steps = emptyList(), nowMs = now, recentRespRate = 21.0f)
        assertEquals(WatchSleep.LiveState.AWAKE, fastBreath.state)
        val calmWithHrv = WatchSleep.assessVitalsLive(
            hrSamples = listOf(
                WatchSleep.HrSample(now - 11 * min, 58),
                WatchSleep.HrSample(now - 6 * min, 57),
                WatchSleep.HrSample(now - 1 * min, 57),
            ),
            restingBpm = 58,
            steps = emptyList(),
            nowMs = now,
            recentHrvMs = 60,
            recentRespRate = 13.5f,
        )
        assertEquals(WatchSleep.LiveState.LIKELY_ASLEEP, calmWithHrv.state)

        // Lulling speed slowdown during Smart Sleep wind-down (1.0 -> 0.92).
        assertEquals(1.0f, SleepTimer.computeSpeedFactor(1.0f), 0.001f)
        assertTrue(SleepTimer.computeSpeedFactor(0.75f) in 0.94f..0.97f)
        assertEquals(0.92f, SleepTimer.computeSpeedFactor(0.55f), 0.001f)
    }

    @Test fun journalComputesWatchRecoveryWithBufferAndAutoPauseFallback() {
        val t0 = 1_700_000_000_000L
        val session = listOf(
            SleepJournal.Entry(t0, "book1", 100, 1, "Глава 2", "Начало сцены", true),
            SleepJournal.Entry(t0 + 10 * min, "book1", 112, 1, "Глава 2", "Они вошли в дом", true),
            SleepJournal.Entry(t0 + 15 * min, "book1", 120, 1, "Глава 2", "Завязался разговор", false),
            SleepJournal.Entry(t0 + 25 * min, "book1", 138, 2, "Глава 3", "Прошло полчаса", false),
            SleepJournal.Entry(t0 + 50 * min, "book1", 180, 2, "Глава 3", "Остановка", false),
        )
        val watch = WatchSleep.SleepWindow(t0 + 20 * min, t0 + 420 * min, t0 + 12 * min, "Pixel Watch / Fitbit")
        val rec = SleepJournal.computeRecovery(
            session = session,
            currentParagraph = 180,
            sleepWindows = listOf(watch),
            bufferMinutes = 5,
            lastAutoPauseAt = 0L,
            lastActivityAt = t0 + 10 * min,
            acknowledgedAt = 0L,
        )
        assertNotNull(rec)
        assertEquals("watch", rec!!.source)
        assertEquals(t0 + 15 * min, rec.targetAt)
        assertEquals(120, rec.entry.paragraph)
        assertEquals(60, rec.skippedParagraphs)
        assertFalse(rec.acknowledged)

        // When no watch data exists, Smart Pause triggers fallback using lastActivityAt.
        val fallback = SleepJournal.computeRecovery(
            session = session,
            currentParagraph = 180,
            sleepWindows = emptyList(),
            bufferMinutes = 5,
            lastAutoPauseAt = t0 + 50 * min,
            lastActivityAt = t0 + 15 * min,
            acknowledgedAt = 0L,
        )
        assertNotNull(fallback)
        assertEquals("autopause", fallback!!.source)
        assertEquals(112, fallback.entry.paragraph)
    }

    @Test fun rangeTextSpansChaptersAndPromptsAreWellFormed() {
        val book = SmartText.of("Книга", "Автор", listOf("Глава 1", "Глава 2"), listOf(
            0 to "Первый абзац.",
            0 to "Второй абзац.",
            1 to "Третий абзац.",
            1 to "Четвёртый абзац.",
        ))
        val span = book.rangeText(1, 2)
        assertTrue(span.contains("Второй абзац."))
        assertTrue(span.contains("Глава 2"))
        assertTrue(span.contains("Третий абзац."))
        assertFalse(span.contains("Первый абзац."))
        assertFalse(span.contains("Четвёртый абзац."))

        assertTrue(SmartPrompts.beforeSleep("Глава 2", span).contains("Второй абзац."))
        assertTrue(SmartPrompts.missedWhileAsleep(span).contains("Третий абзац."))
    }

    @Test fun pcmScalingAndNightHoursWorkCorrectly() {
        val sample = byteArrayOf(0x00, 0x10, 0x00, 0xF0.toByte()) // +4096, -4096
        assertSame(sample, SleepTimer.scalePcm16(sample, 1.0f, cozy = false))
        val half = SleepTimer.scalePcm16(sample, 0.5f, cozy = false)
        val s0 = ((half[0].toInt() and 0xFF) or (half[1].toInt() shl 8)).toShort().toInt()
        val s1 = ((half[2].toInt() and 0xFF) or (half[3].toInt() shl 8)).toShort().toInt()
        assertEquals(2048, s0)
        assertEquals(-2048, s1)
        // Cozy warm filter softens rapid high-frequency sign flips.
        val cozy = SleepTimer.scalePcm16(sample, 1.0f, cozy = true)
        val c1 = ((cozy[2].toInt() and 0xFF) or (cozy[3].toInt() shl 8)).toShort().toInt()
        assertTrue(kotlin.math.abs(c1) < 4096)

        assertTrue(SleepTimer.isNightHour(23))
        assertTrue(SleepTimer.isNightHour(3))
        assertFalse(SleepTimer.isNightHour(14))
        assertEquals("Pixel Watch / Fitbit", WatchSleep.friendlySource("com.fitbit.FitbitMobile"))
        // External media volume stepping keeps >= 1 during wind-down and reaches 0 only at final fade end.
        assertEquals(10, ExternalAudioSleep.computeStreamVolume(10, 15, 1.0f, fading = false))
        assertEquals(6, ExternalAudioSleep.computeStreamVolume(10, 15, 0.6f, fading = false))
        assertEquals(1, ExternalAudioSleep.computeStreamVolume(10, 15, 0.05f, fading = false))
        assertEquals(0, ExternalAudioSleep.computeStreamVolume(10, 15, 0.04f, fading = true))
    }

    private fun pcm(vararg v: Int) = ByteArray(v.size * 2) { i -> (if (i % 2 == 0) v[i / 2] else v[i / 2] shr 8).toByte() }
    private fun samples(b: ByteArray) = IntArray(b.size / 2) { ((b[it * 2].toInt() and 0xFF) or (b[it * 2 + 1].toInt() shl 8)).toShort().toInt() }

    @Test fun cozyFilterKeepsStereoChannelsApartAndJoinsBlocks() {
        // Left only: the right channel stays silent.
        val left = pcm(*IntArray(400) { i -> if (i % 2 == 0) (10_000 * kotlin.math.sin(i / 2 * 0.3)).toInt() else 0 })
        val out = samples(SleepPcm().process(left, 1f, true, 2)!!)
        assertTrue(out.filterIndexed { i, _ -> i % 2 == 1 }.all { it == 0 })
        // In blocks of any size the sound is the same as in one piece.
        val whole = SleepPcm().process(left, 0.7f, true, 2)!!
        val stream = SleepPcm()
        var joined = ByteArray(0)
        var at = 0
        for (n in listOf(4, 12, 64, 256, 464)) { joined += stream.process(left, 0.7f, true, 2, at, n)!!; at += n }
        assertEquals(left.size, at)
        assertTrue(whole.contentEquals(joined))
        // Starts at the level of the sound, and daytime reading is not touched at all.
        assertEquals(9000, samples(SleepPcm().process(pcm(9000, 9000), 1f, true, 1)!!)[0])
        assertNull(SleepPcm().process(left, 1f, false, 2))
    }

    @Test fun sleepTempoHasTwoStepsOnly() {
        val tempos = (55..100).map { SleepTimer.computeSpeedFactor(it / 100f) }
        assertEquals(listOf(0.92f, 0.96f, 1f), tempos.distinct())
    }

    @Test fun silentReaderIsOverAfterTwentySeconds() {
        val now = 1_000_000L
        assertEquals(0L, SleepTimer.idleLeftMs(now, now - 25_000, now - 20_000, tracked = true))
        assertEquals(15_000L, SleepTimer.idleLeftMs(now, now - 5_000, now - 60_000, tracked = true))
        // Playback not observable: only ten minutes without a request end the reading.
        assertTrue(SleepTimer.idleLeftMs(now, now - 60_000, 0L, tracked = false) > 0L)
    }

    @Test fun cocoonOnlyGetsQuieter() {
        val levels = (0..120).map { com.brahmadeo.supertonic.tts.music.cocoonLevel(120_000L - it * 1000L, 120_000L, 0.35f) }
        assertEquals(0.35f, levels.first(), 0.001f)
        assertEquals(0f, levels.last(), 0.001f)
        assertTrue(levels.zipWithNext().all { (a, b) -> b <= a })
    }

    @Test fun nightIsStillFoundAfterFirstMorningSentences() {
        val t0 = 1_700_000_000_000L
        fun entry(at: Long, p: Int) = SleepJournal.Entry(at, "b", p, 0, "", "", false)
        val night = (0..30).map { entry(t0 + it * 2 * min, it) }
        val morning = listOf(entry(t0 + 480 * min, 31), entry(t0 + 484 * min, 32))
        val sessions = SleepJournal.recoverySessions(night + morning)
        assertEquals(listOf(2, 31), sessions.map { it.size })
        // An hour read on in the morning: the listener knows where they are.
        val longMorning = (0..30).map { entry(t0 + (480 + it * 2) * min, 31 + it) }
        assertEquals(1, SleepJournal.recoverySessions(night + longMorning).size)
        assertTrue(SleepJournal.recoverySessions(emptyList()).isEmpty())
    }

    @Test fun morningStartDoesNotHideLastActivityBeforeAutoPause() {
        assertEquals(500L, SleepJournal.activityBefore(1000L, 500L, 9000L))
        assertEquals(800L, SleepJournal.activityBefore(1000L, 500L, 800L))
        assertEquals(9000L, SleepJournal.activityBefore(0L, 0L, 9000L))
    }

    @Test fun ownKeepAliveTrackIsNotAPlayer() {
        val media = android.media.AudioAttributes.USAGE_MEDIA
        assertTrue(ExternalAudioSleep.countsAsMedia(media, android.media.AudioAttributes.CONTENT_TYPE_MUSIC))
        assertFalse(ExternalAudioSleep.countsAsMedia(media, com.brahmadeo.supertonic.tts.utils.SilentKeepAlive.CONTENT_TYPE))
    }
}
