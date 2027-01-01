package com.brahmadeo.supertonic.tts.service

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.health.connect.HealthConnectException
import android.health.connect.HealthConnectManager
import android.health.connect.ReadRecordsRequestUsingFilters
import android.health.connect.ReadRecordsResponse
import android.health.connect.TimeInstantRangeFilter
import android.health.connect.datatypes.HeartRateRecord
import android.health.connect.datatypes.HeartRateVariabilityRmssdRecord
import android.health.connect.datatypes.Record
import android.health.connect.datatypes.RespiratoryRateRecord
import android.health.connect.datatypes.RestingHeartRateRecord
import android.health.connect.datatypes.SleepSessionRecord
import android.health.connect.datatypes.StepsRecord
import android.os.Build
import android.os.OutcomeReceiver
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Reads sleep and biometric signals recorded by a watch or fitness band (e.g. Google Pixel Watch / Fitbit)
 * via Android 14+ platform Health Connect (no extra library, keeps minSdk 24 intact).
 *
 * Uses multi-sensor fusion when permissions are granted:
 *  - [SleepSessionRecord] (`READ_SLEEP`) — primary sleep onset (first non-awake sleep stage).
 *  - [HeartRateRecord] + [RestingHeartRateRecord] (`READ_HEART_RATE`, `READ_RESTING_HEART_RATE`) —
 *    detects sustained resting-level HR drop during unattended reading or naps before sleep stages sync.
 *  - [StepsRecord] (`READ_STEPS`) — confirms wakefulness when walking so Smart Pause won't false-trigger.
 *
 * Never polls in the background when idle: queried on demand (morning recovery, KOReader check, or
 * at most once per 15 min during a long screen-off reading session).
 */
object WatchSleep {
    const val PERMISSION_READ_SLEEP = "android.permission.health.READ_SLEEP"
    const val PERMISSION_READ_HR = "android.permission.health.READ_HEART_RATE"
    const val PERMISSION_READ_RESTING_HR = "android.permission.health.READ_RESTING_HEART_RATE"
    const val PERMISSION_READ_STEPS = "android.permission.health.READ_STEPS"
    const val PERMISSION_READ_HRV = "android.permission.health.READ_HEART_RATE_VARIABILITY"
    const val PERMISSION_READ_RESPIRATORY = "android.permission.health.READ_RESPIRATORY_RATE"
    const val PERMISSION_READ_BACKGROUND = "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"

    fun allPermissions(): Array<String> = buildList {
        add(PERMISSION_READ_SLEEP)
        add(PERMISSION_READ_HR)
        add(PERMISSION_READ_RESTING_HR)
        add(PERMISSION_READ_STEPS)
        add(PERMISSION_READ_HRV)
        add(PERMISSION_READ_RESPIRATORY)
        if (Build.VERSION.SDK_INT >= 35) add(PERMISSION_READ_BACKGROUND)
    }.toTypedArray()

    val ALL_PERMISSIONS: Array<String> get() = allPermissions()

    private const val TAG = "WatchSleep"
    private const val CACHE_TTL_MS = 60_000L

    data class SleepWindow(
        /** Exact moment the user fell asleep (first non-awake sleep stage, vitals drop, or session start). */
        val fellAsleepAt: Long,
        /** End of the sleep session (or last observed sleep-level sample). */
        val wokeUpAt: Long,
        /** Raw start of the sleep session (may include time awake in bed). */
        val sessionStartAt: Long,
        /** Human-readable data origin (e.g. «Pixel Watch / Fitbit» or «Пульс и шаги · Pixel Watch»). */
        val source: String,
        /** True when inferred from HR + steps rather than an explicit SleepSessionRecord. */
        val fromVitals: Boolean = false,
    )

    enum class LiveState { UNKNOWN, AWAKE, DROWSY, LIKELY_ASLEEP }

    data class LiveAssessment(
        val state: LiveState,
        val reason: String,
        val asleepSinceMs: Long = 0L,
        val recentSteps: Long = 0L,
        val recentAvgBpm: Int = 0,
        val baselineBpm: Int = 0,
        val recentHrvMs: Int = 0,
        val recentRespRate: Float = 0f,
    )

    /** Decoupled data points for pure JVM unit tests. */
    internal data class StagePoint(val startMs: Long, val endMs: Long, val awake: Boolean)
    internal data class HrSample(val timeMs: Long, val bpm: Int, val source: String = "")
    internal data class StepSpan(val startMs: Long, val endMs: Long, val count: Long)

    private val io = Executors.newSingleThreadExecutor { Thread(it, "WatchSleep").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    @Volatile private var cachedAt = 0L
    @Volatile private var cachedHours = 0L
    @Volatile private var cachedSessions: List<SleepWindow> = emptyList()

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= 34

    fun hasSleepPermission(ctx: Context): Boolean =
        isSupported() && ContextCompat.checkSelfPermission(ctx, PERMISSION_READ_SLEEP) == PackageManager.PERMISSION_GRANTED

    fun hasHeartRatePermission(ctx: Context): Boolean =
        isSupported() && ContextCompat.checkSelfPermission(ctx, PERMISSION_READ_HR) == PackageManager.PERMISSION_GRANTED

    fun hasRestingHrPermission(ctx: Context): Boolean =
        isSupported() && ContextCompat.checkSelfPermission(ctx, PERMISSION_READ_RESTING_HR) == PackageManager.PERMISSION_GRANTED

    fun hasStepsPermission(ctx: Context): Boolean =
        isSupported() && ContextCompat.checkSelfPermission(ctx, PERMISSION_READ_STEPS) == PackageManager.PERMISSION_GRANTED

    fun hasHrvPermission(ctx: Context): Boolean =
        isSupported() && ContextCompat.checkSelfPermission(ctx, PERMISSION_READ_HRV) == PackageManager.PERMISSION_GRANTED

    fun hasRespiratoryPermission(ctx: Context): Boolean =
        isSupported() && ContextCompat.checkSelfPermission(ctx, PERMISSION_READ_RESPIRATORY) == PackageManager.PERMISSION_GRANTED

    fun hasBackgroundPermission(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 35 || ContextCompat.checkSelfPermission(ctx, PERMISSION_READ_BACKGROUND) == PackageManager.PERMISSION_GRANTED

    /** True if at least sleep or heart-rate permission is granted. */
    fun hasPermission(ctx: Context): Boolean = hasSleepPermission(ctx) || hasHeartRatePermission(ctx)

    /** Summary of which Health Connect sensors are currently granted. */
    fun grantedSensorsLabel(ctx: Context): String {
        val parts = ArrayList<String>()
        if (hasSleepPermission(ctx)) parts += "сон"
        if (hasHeartRatePermission(ctx)) parts += "пульс"
        if (hasStepsPermission(ctx)) parts += "шаги"
        if (hasHrvPermission(ctx)) parts += "HRV"
        if (hasRespiratoryPermission(ctx)) parts += "дыхание"
        if (Build.VERSION.SDK_INT >= 35 && hasBackgroundPermission(ctx)) parts += "фон"
        return parts.joinToString(", ")
    }

    /** Opens the public Health Connect home/settings screen (ACTION_MANAGE_HEALTH_PERMISSIONS is system-only). */
    fun permissionIntent(ctx: Context): Intent =
        Intent("android.health.connect.action.HEALTH_HOME_SETTINGS")

    fun invalidateCache() {
        cachedAt = 0L
    }

    /**
     * Reads sleep sessions from the past [lookbackHours] hours synchronously (call off the main thread).
     * Combines explicit [SleepSessionRecord] with optional HR/steps inference when needed.
     */
    fun readRecentSleep(ctx: Context, lookbackHours: Long = 36L, forceRefresh: Boolean = false): List<SleepWindow> {
        if (!hasSleepPermission(ctx)) return emptyList()
        val now = System.currentTimeMillis()
        if (!forceRefresh && now - cachedAt < CACHE_TTL_MS && cachedHours >= lookbackHours && cachedSessions.isNotEmpty()) {
            return cachedSessions
        }
        if (Build.VERSION.SDK_INT < 34) return emptyList()
        val fresh = readPlatformSleep(ctx.applicationContext, lookbackHours)
        cachedSessions = fresh
        cachedHours = lookbackHours
        cachedAt = System.currentTimeMillis()
        return fresh
    }

    /** Most recent explicit sleep session recorded by the watch, or null. */
    fun latestSleep(ctx: Context, lookbackHours: Long = 36L, forceRefresh: Boolean = false): SleepWindow? =
        readRecentSleep(ctx, lookbackHours, forceRefresh).maxByOrNull { it.wokeUpAt }

    /**
     * Fallback sleep-onset inference from Health Connect heart rate + resting HR + steps
     * for a reading interval `[readStartMs .. readEndMs]` when no explicit [SleepSessionRecord]
     * matched (e.g. daytime nap or watch hasn't finalized sleep stages yet).
     */
    fun inferSleepForReading(ctx: Context, readStartMs: Long, readEndMs: Long): SleepWindow? {
        if (Build.VERSION.SDK_INT < 34 || !hasHeartRatePermission(ctx)) return null
        val app = ctx.applicationContext
        val hr = readPlatformHeartRate(app, readStartMs - 15 * 60_000L, readEndMs + 15 * 60_000L)
        if (hr.size < 4) return null
        val resting = readRestingBaselineBpm(app)
        val steps = if (hasStepsPermission(app)) readPlatformSteps(app, readStartMs - 15 * 60_000L, readEndMs + 15 * 60_000L) else emptyList()
        return inferSleepFromVitals(hr, resting, steps, readStartMs, readEndMs)
    }

    /**
     * Evaluates current wakefulness/sleepiness from Health Connect during an active screen-off
     * reading session (called off the main thread at most once per 15 min).
     *  - Explicit recent sleep session -> LIKELY_ASLEEP
     *  - Steps in last 10 min (>= 12 steps) -> AWAKE (prevents false Smart Pause while walking!)
     *  - Sustained resting-level HR for >= 15 min with 0 steps -> LIKELY_ASLEEP
     */
    fun assessLiveState(ctx: Context, readingStartedMs: Long, nowMs: Long = System.currentTimeMillis()): LiveAssessment {
        if (Build.VERSION.SDK_INT < 34 || !hasPermission(ctx)) {
            return LiveAssessment(LiveState.UNKNOWN, "Нет доступа к Health Connect")
        }
        val app = ctx.applicationContext
        // 1. Check explicit sleep session first.
        if (hasSleepPermission(app)) {
            val latest = latestSleep(app, lookbackHours = 12L, forceRefresh = true)
            if (latest != null && latest.fellAsleepAt >= readingStartedMs - 15 * 60_000L && nowMs - latest.wokeUpAt <= 15 * 60_000L) {
                return LiveAssessment(LiveState.LIKELY_ASLEEP, "Сон зафиксирован (${latest.source})", asleepSinceMs = latest.fellAsleepAt)
            }
        }
        // 2. Check recent steps (walking = definitely awake).
        val steps = if (hasStepsPermission(app)) readPlatformSteps(app, nowMs - 20 * 60_000L, nowMs) else emptyList()
        val recentSteps = steps.filter { it.endMs >= nowMs - 10 * 60_000L }.sumOf { it.count }
        if (recentSteps >= 12L) {
            return LiveAssessment(LiveState.AWAKE, "Есть шаги ($recentSteps за 10 мин)", recentSteps = recentSteps)
        }
        // 3. Check sustained calm HR + optional HRV & respiratory rate against resting baseline.
        val hrvMs = if (hasHrvPermission(app)) readLatestHrvMs(app, nowMs - 45 * 60_000L, nowMs) else 0
        val respRate = if (hasRespiratoryPermission(app)) readLatestRespRate(app, nowMs - 45 * 60_000L, nowMs) else 0f
        if (hasHeartRatePermission(app)) {
            val hr = readPlatformHeartRate(app, maxOf(readingStartedMs - 10 * 60_000L, nowMs - 60 * 60_000L), nowMs)
            val baseline = readRestingBaselineBpm(app)
            return assessVitalsLive(hr, baseline, steps, nowMs, hrvMs, respRate)
        }
        return LiveAssessment(LiveState.UNKNOWN, "Недостаточно свежих данных датчиков", recentSteps = recentSteps, recentHrvMs = hrvMs, recentRespRate = respRate)
    }

    // ── Platform Health Connect queries (API 34+) ────────────────────────

    @RequiresApi(34)
    private fun <T : Record> readRecordsSync(
        ctx: Context,
        recordType: Class<T>,
        startMs: Long,
        endMs: Long,
    ): List<T> {
        val manager = runCatching { ctx.getSystemService(HealthConnectManager::class.java) }.getOrNull() ?: return emptyList()
        if (endMs <= startMs) return emptyList()
        val filter = TimeInstantRangeFilter.Builder()
            .setStartTime(Instant.ofEpochMilli(startMs))
            .setEndTime(Instant.ofEpochMilli(endMs))
            .build()
        val request = ReadRecordsRequestUsingFilters.Builder(recordType).setTimeRangeFilter(filter).build()
        val latch = CountDownLatch(1)
        var result: List<T> = emptyList()
        try {
            manager.readRecords(request, io, object : OutcomeReceiver<ReadRecordsResponse<T>, HealthConnectException> {
                override fun onResult(response: ReadRecordsResponse<T>) {
                    result = response.records
                    latch.countDown()
                }
                override fun onError(error: HealthConnectException) {
                    Log.w(TAG, "Health Connect ${recordType.simpleName} failed: ${error.errorCode} ${error.message}")
                    latch.countDown()
                }
            })
            latch.await(4, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            Log.w(TAG, "Health Connect ${recordType.simpleName} query error", t)
        }
        return result
    }

    @RequiresApi(34)
    private fun readPlatformSleep(ctx: Context, lookbackHours: Long): List<SleepWindow> {
        val endMs = System.currentTimeMillis()
        val startMs = endMs - lookbackHours.coerceIn(1L, 168L) * 3600_000L
        return readRecordsSync(ctx, SleepSessionRecord::class.java, startMs, endMs).mapNotNull { rec ->
            val rawStart = rec.startTime.toEpochMilli()
            val rawEnd = rec.endTime.toEpochMilli()
            if (rawEnd <= rawStart) return@mapNotNull null
            val stages = rec.stages.map { st ->
                val type = st.type
                val awake = type == SleepSessionRecord.StageType.STAGE_TYPE_AWAKE ||
                    type == SleepSessionRecord.StageType.STAGE_TYPE_AWAKE_IN_BED ||
                    type == SleepSessionRecord.StageType.STAGE_TYPE_AWAKE_OUT_OF_BED
                StagePoint(st.startTime.toEpochMilli(), st.endTime.toEpochMilli(), awake)
            }
            val fellAsleep = extractFellAsleepMs(rawStart, rawEnd, stages)
            SleepWindow(
                fellAsleepAt = fellAsleep,
                wokeUpAt = rawEnd,
                sessionStartAt = rawStart,
                source = friendlySource(rec.metadata.dataOrigin.packageName),
            )
        }.sortedBy { it.fellAsleepAt }
    }

    @RequiresApi(34)
    private fun readPlatformHeartRate(ctx: Context, startMs: Long, endMs: Long): List<HrSample> {
        val records = readRecordsSync(ctx, HeartRateRecord::class.java, startMs, endMs)
        val out = ArrayList<HrSample>()
        for (rec in records) {
            val src = friendlySource(rec.metadata.dataOrigin.packageName)
            for (sample in rec.samples) {
                val bpm = sample.beatsPerMinute.toInt()
                if (bpm in 30..220) out.add(HrSample(sample.time.toEpochMilli(), bpm, src))
            }
        }
        out.sortBy { it.timeMs }
        return out
    }

    @RequiresApi(34)
    private fun readRestingBaselineBpm(ctx: Context): Int {
        val now = System.currentTimeMillis()
        if (hasRestingHrPermission(ctx)) {
            val recs = readRecordsSync(ctx, RestingHeartRateRecord::class.java, now - 7L * 24 * 3600_000L, now)
            val bpms = recs.map { it.beatsPerMinute.toInt() }.filter { it in 35..110 }.sorted()
            if (bpms.isNotEmpty()) return bpms[bpms.size / 2]
        }
        // Fallback: estimate resting HR from the 15th percentile of the last 24h HR samples.
        if (hasHeartRatePermission(ctx)) {
            val samples = readPlatformHeartRate(ctx, now - 24L * 3600_000L, now).map { it.bpm }.sorted()
            if (samples.size >= 20) return samples[(samples.size * 15 / 100).coerceIn(0, samples.lastIndex)]
        }
        return 0
    }

    @RequiresApi(34)
    private fun readPlatformSteps(ctx: Context, startMs: Long, endMs: Long): List<StepSpan> =
        readRecordsSync(ctx, StepsRecord::class.java, startMs, endMs).map { rec ->
            StepSpan(rec.startTime.toEpochMilli(), rec.endTime.toEpochMilli(), rec.count)
        }.sortedBy { it.startMs }

    @RequiresApi(34)
    private fun readLatestHrvMs(ctx: Context, startMs: Long, endMs: Long): Int =
        readRecordsSync(ctx, HeartRateVariabilityRmssdRecord::class.java, startMs, endMs)
            .maxByOrNull { it.time }
            ?.heartRateVariabilityMillis?.toInt()?.takeIf { it in 5..300 } ?: 0

    @RequiresApi(34)
    private fun readLatestRespRate(ctx: Context, startMs: Long, endMs: Long): Float =
        readRecordsSync(ctx, RespiratoryRateRecord::class.java, startMs, endMs)
            .maxByOrNull { it.time }
            ?.rate?.toFloat()?.takeIf { it in 5f..45f } ?: 0f

    // ── Pure logic (unit-testable on JVM) ────────────────────────────────

    /**
     * Pixel Watch / Fitbit sessions often start when the user lies down awake ("in bed").
     * Using the first actual sleep stage (LIGHT / DEEP / REM / SLEEPING) pinpoints the real
     * moment the listener drifted off.
     */
    internal fun extractFellAsleepMs(sessionStartMs: Long, sessionEndMs: Long, stages: List<StagePoint>): Long {
        val firstSleep = stages
            .filter { !it.awake && it.endMs > it.startMs && it.startMs >= sessionStartMs - 60_000L && it.startMs < sessionEndMs }
            .minByOrNull { it.startMs }
        return firstSleep?.startMs ?: sessionStartMs
    }

    /**
     * Matches a watch sleep session to a reading session `[readStartMs .. readEndMs]`.
     */
    internal fun matchSleepToReading(
        sessions: List<SleepWindow>,
        readStartMs: Long,
        readEndMs: Long,
        minOverlapBeforeStartMs: Long = 15 * 60_000L,
        maxAfterEndMs: Long = 15 * 60_000L,
    ): SleepWindow? {
        if (sessions.isEmpty() || readEndMs < readStartMs) return null
        return sessions
            .filter { s -> s.fellAsleepAt in (readStartMs - minOverlapBeforeStartMs)..(readEndMs + maxAfterEndMs) }
            .maxByOrNull { it.fellAsleepAt }
    }

    /**
     * Infers sleep onset during `[readStartMs .. readEndMs]` from HR + resting baseline + steps:
     * looks for a sustained window (>= 15 min, >= 4 HR samples) where HR stays at or below
     * `restingBpm + 4` (with no spikes > `restingBpm + 10`) and no steps occurred (>= 10 steps).
     */
    internal fun inferSleepFromVitals(
        hrSamples: List<HrSample>,
        restingBpm: Int,
        steps: List<StepSpan>,
        readStartMs: Long,
        readEndMs: Long,
    ): SleepWindow? {
        if (restingBpm !in 35..110 || hrSamples.size < 4 || readEndMs <= readStartMs) return null
        val threshold = restingBpm + 4
        val spikeCap = restingBpm + 10
        val sorted = hrSamples.filter { it.timeMs in (readStartMs - 10 * 60_000L)..(readEndMs + 10 * 60_000L) }
            .sortedBy { it.timeMs }
        if (sorted.size < 4) return null

        var runStartIdx = -1
        for (i in sorted.indices) {
            val s = sorted[i]
            val walked = steps.any { it.count >= 10L && it.endMs >= s.timeMs - 5 * 60_000L && it.startMs <= s.timeMs + 5 * 60_000L }
            val calm = !walked && s.bpm <= threshold
            if (calm) {
                if (runStartIdx < 0) runStartIdx = i
                val spanMs = s.timeMs - sorted[runStartIdx].timeMs
                val count = i - runStartIdx + 1
                if (spanMs >= 15 * 60_000L && count >= 4) {
                    // Extend to end of this calm run.
                    var endIdx = i
                    while (endIdx + 1 < sorted.size && sorted[endIdx + 1].bpm <= spikeCap) {
                        val nextWalk = steps.any { it.count >= 10L && it.endMs >= sorted[endIdx + 1].timeMs - 5 * 60_000L && it.startMs <= sorted[endIdx + 1].timeMs + 5 * 60_000L }
                        if (nextWalk) break
                        endIdx++
                    }
                    val origin = sorted[runStartIdx].source.ifBlank { "Health Connect" }
                    return SleepWindow(
                        fellAsleepAt = sorted[runStartIdx].timeMs,
                        wokeUpAt = sorted[endIdx].timeMs,
                        sessionStartAt = sorted[runStartIdx].timeMs,
                        source = "Пульс и шаги ($origin)",
                        fromVitals = true,
                    )
                }
            } else if (s.bpm > spikeCap || walked) {
                runStartIdx = -1
            }
        }
        return null
    }

    internal fun assessVitalsLive(
        hrSamples: List<HrSample>,
        restingBpm: Int,
        steps: List<StepSpan>,
        nowMs: Long,
        recentHrvMs: Int = 0,
        recentRespRate: Float = 0f,
    ): LiveAssessment {
        val recentSteps = steps.filter { it.endMs >= nowMs - 10 * 60_000L }.sumOf { it.count }
        if (recentSteps >= 12L) {
            return LiveAssessment(LiveState.AWAKE, "Есть шаги ($recentSteps за 10 мин)", recentSteps = recentSteps, baselineBpm = restingBpm, recentHrvMs = recentHrvMs, recentRespRate = recentRespRate)
        }
        // Fast breathing clearly indicates wakefulness / activity.
        if (recentRespRate >= 19.5f) {
            return LiveAssessment(LiveState.AWAKE, "Активное дыхание (${"%.1f".format(recentRespRate)}/мин)", recentSteps = recentSteps, baselineBpm = restingBpm, recentHrvMs = recentHrvMs, recentRespRate = recentRespRate)
        }
        val recent = hrSamples.filter { it.timeMs >= nowMs - 20 * 60_000L }
        if (recent.size < 3 || restingBpm !in 35..110) {
            return LiveAssessment(LiveState.UNKNOWN, "Ждём данные пульса", recentSteps = recentSteps, baselineBpm = restingBpm, recentHrvMs = recentHrvMs, recentRespRate = recentRespRate)
        }
        val avg = recent.map { it.bpm }.average().toInt()
        val maxBpm = recent.maxOf { it.bpm }
        val spanMs = recent.last().timeMs - recent.first().timeMs
        // Clearly active/awake if average HR is well above resting.
        if (avg >= restingBpm + 12) {
            return LiveAssessment(LiveState.AWAKE, "Пульс бодрствования ($avg уд/мин)", recentSteps = recentSteps, recentAvgBpm = avg, baselineBpm = restingBpm, recentHrvMs = recentHrvMs, recentRespRate = recentRespRate)
        }
        val calmBreathing = recentRespRate in 6f..15.5f
        val calmHrv = recentHrvMs >= 45
        // Calm resting HR with no spikes for at least 12 min (or 10 min when slow breathing/high HRV agrees) and zero steps -> likely asleep.
        val minSpanMs = if (calmBreathing || calmHrv) 10 * 60_000L else 12 * 60_000L
        if (spanMs >= minSpanMs && avg <= restingBpm + 4 && maxBpm <= restingBpm + 9 && recentSteps == 0L) {
            val extra = buildList {
                if (calmBreathing) add("дыхание ${"%.1f".format(recentRespRate)}")
                if (calmHrv) add("HRV $recentHrvMs мс")
            }.joinToString(", ")
            val note = if (extra.isNotEmpty()) "Спокойный пульс ($avg при базе $restingBpm, $extra)" else "Спокойный пульс ($avg уд/мин при норме $restingBpm)"
            return LiveAssessment(
                LiveState.LIKELY_ASLEEP,
                note,
                asleepSinceMs = recent.first().timeMs,
                recentSteps = 0L,
                recentAvgBpm = avg,
                baselineBpm = restingBpm,
                recentHrvMs = recentHrvMs,
                recentRespRate = recentRespRate,
            )
        }
        // Winding down toward sleep (resting/near-resting HR, zero steps) -> gently lower volume («Умный сон»).
        if (avg <= restingBpm + 8 && maxBpm <= restingBpm + 12 && recentSteps == 0L) {
            return LiveAssessment(
                LiveState.DROWSY,
                "Засыпание: спокойный пульс ($avg уд/мин при базе $restingBpm)",
                recentSteps = 0L,
                recentAvgBpm = avg,
                baselineBpm = restingBpm,
                recentHrvMs = recentHrvMs,
                recentRespRate = recentRespRate,
            )
        }
        return LiveAssessment(LiveState.UNKNOWN, "Пульс $avg уд/мин (база $restingBpm)", recentSteps = recentSteps, recentAvgBpm = avg, baselineBpm = restingBpm, recentHrvMs = recentHrvMs, recentRespRate = recentRespRate)
    }

    internal fun friendlySource(packageName: String): String {
        val p = packageName.lowercase()
        return when {
            p.contains("fitbit") -> "Pixel Watch / Fitbit"
            p.contains("google.android.apps.fitness") -> "Google Fit"
            p.contains("shealth") || p.contains("samsung") -> "Samsung Health"
            p.contains("heytap") || p.contains("oneplus") || p.contains("oplus") -> "OHealth"
            p.contains("garmin") -> "Garmin"
            p.contains("mi.health") || p.contains("xiaomi") -> "Mi Fitness"
            p.contains("huami") || p.contains("zepp") -> "Zepp / Amazfit"
            p.contains("huawei") -> "Huawei Health"
            p.contains("urbandroid") -> "Sleep as Android"
            p.contains("oura") -> "Oura"
            packageName.isBlank() -> "Часы"
            else -> packageName.substringAfterLast('.')
        }
    }
}
