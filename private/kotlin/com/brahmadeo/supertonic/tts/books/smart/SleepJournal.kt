package com.brahmadeo.supertonic.tts.books.smart

import android.content.Context
import com.brahmadeo.supertonic.tts.service.SleepTimer
import com.brahmadeo.supertonic.tts.service.WatchSleep
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Lightweight reading breadcrumb log so Skaz and KOReader can pinpoint where the listener was
 * when their watch detected sleep (or when Smart Pause triggered).
 *
 * Recorded at most once every [MIN_INTERVAL_MS] (or on book/section change), kept in RAM and written off the
 * audio thread when the reading stops and every [SAVE_INTERVAL_MS] in between; capped at [MAX_ENTRIES] (~10 hours of reading, ~25 KB on disk).
 */
object SleepJournal {
    data class Entry(
        val at: Long,
        val key: String,
        val paragraph: Int,
        val section: Int,
        val sectionTitle: String,
        val snippet: String,
        val userActive: Boolean,
    )

    data class Recovery(
        val fellAsleepAt: Long,
        val targetAt: Long,
        val entry: Entry,
        val currentParagraph: Int,
        val skippedParagraphs: Int,
        val source: String,          // "watch" or "autopause"
        val sourceLabel: String,     // e.g. "Pixel Watch / Fitbit" or "Умная пауза"
        val wokeUpAt: Long = 0L,
        val acknowledged: Boolean = false,
    )

    private const val FILE_NAME = "smart_sleep_journal.json"
    private const val PREFS = "sleep_journal"
    private const val KEY_ACK_AT = "ack_sleep_at"
    private const val MIN_INTERVAL_MS = 2 * 60_000L
    private const val SESSION_GAP_MS = 45 * 60_000L
    private const val MAX_ENTRIES = 300
    /** What a killed process may lose: at most this much of the trail. */
    private const val SAVE_INTERVAL_MS = 10 * 60_000L
    /** How far back a night is still offered, and how much may have been read since. */
    private const val RECOVERY_LOOKBACK_MS = 36 * 3600_000L
    private const val READ_ON_LIMIT_MS = 30 * 60_000L

    private val io = Executors.newSingleThreadExecutor { Thread(it, "SleepJournal").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    private val lock = Any()
    private var loaded = false
    private var dirty = false
    private var savedAt = 0L
    private val entries = ArrayList<Entry>()
    @Volatile var lastUserActivityAt: Long = 0L; private set
    @Volatile private var lastRecordAt = 0L
    @Volatile private var lastRecordKey = ""
    @Volatile private var lastRecordSection = -1

    fun noteUserActivity(at: Long = System.currentTimeMillis()) {
        lastUserActivityAt = at
    }

    /** Records a reading breadcrumb (throttled to every 2 min or on book/section change). */
    fun record(ctx: Context, key: String, paragraph: Int, section: Int, sectionTitle: String, snippet: String, at: Long = System.currentTimeMillis()) {
        if (key.isBlank()) return
        val changed = key != lastRecordKey || section != lastRecordSection
        if (!changed && at - lastRecordAt < MIN_INTERVAL_MS) return
        lastRecordAt = at
        lastRecordKey = key
        lastRecordSection = section
        val cleanSnippet = snippet.replace(Regex("\\s+"), " ").trim().take(120)
        val active = lastUserActivityAt > 0L && (at - lastUserActivityAt) <= 3 * 60_000L
        val entry = Entry(at, key, paragraph, section, sectionTitle.take(80), cleanSnippet, active)
        val app = ctx.applicationContext
        io.execute {
            synchronized(lock) {
                ensureLoaded(app)
                // Avoid duplicate consecutive paragraphs at the same minute.
                val prev = entries.lastOrNull()
                if (prev != null && prev.key == entry.key && prev.paragraph == entry.paragraph && entry.at - prev.at < MIN_INTERVAL_MS) {
                    return@synchronized
                }
                entries.add(entry)
                while (entries.size > MAX_ENTRIES) entries.removeAt(0)
                dirty = true
                if (savedAt == 0L) savedAt = at
                if (at - savedAt >= SAVE_INTERVAL_MS) saveLocked(app)
            }
        }
    }

    /** The reading paused or stopped: the trail goes to disk (once, and only if it changed). */
    fun flush(ctx: Context) {
        val app = ctx.applicationContext
        io.execute { synchronized(lock) { if (dirty) saveLocked(app) } }
    }

    /** Entries for [key] from the most recent continuous reading session (breaks < 45 min). */
    fun recentSession(ctx: Context, key: String? = null): List<Entry> {
        val app = ctx.applicationContext
        val snapshot = synchronized(lock) { ensureLoaded(app); entries.toList() }
        val filtered = if (key.isNullOrBlank()) snapshot else snapshot.filter { it.key == key }
        return extractLastSession(filtered)
    }

    /** Finds the entry in [list] at or immediately before [targetAt] (within [maxBeforeMs]). */
    internal fun findAt(list: List<Entry>, targetAt: Long, maxBeforeMs: Long = 30 * 60_000L): Entry? {
        if (list.isEmpty()) return null
        val before = list.filter { it.at <= targetAt }.maxByOrNull { it.at }
        if (before != null && targetAt - before.at <= maxBeforeMs) return before
        // If sleep started right as reading began, accept the first entry within 10 min after targetAt.
        val after = list.filter { it.at > targetAt && it.at - targetAt <= 10 * 60_000L }.minByOrNull { it.at }
        return after ?: before
    }

    internal fun extractLastSession(list: List<Entry>): List<Entry> {
        if (list.isEmpty()) return emptyList()
        val sorted = list.sortedBy { it.at }
        var start = sorted.lastIndex
        while (start > 0 && sorted[start].at - sorted[start - 1].at <= SESSION_GAP_MS) {
            start--
        }
        return sorted.subList(start, sorted.size)
    }

    /** Reading sessions a night may be looked for in, the latest first: an earlier one still counts while little has been
     * read since (a sentence in the morning before the recovery was opened). */
    internal fun recoverySessions(list: List<Entry>): List<List<Entry>> {
        val out = ArrayList<List<Entry>>()
        var rest = list.sortedBy { it.at }
        val newest = rest.lastOrNull()?.at ?: return out
        var readSince = 0L
        while (rest.isNotEmpty()) {
            val session = extractLastSession(rest)
            if (out.isNotEmpty() && (readSince > READ_ON_LIMIT_MS || newest - session.last().at > RECOVERY_LOOKBACK_MS)) break
            out += session
            readSince += session.last().at - session.first().at
            rest = rest.subList(0, rest.size - session.size)
        }
        return out
    }

    fun acknowledge(ctx: Context, sleepAt: Long) {
        if (sleepAt <= 0L) return
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_ACK_AT, sleepAt).apply()
    }

    fun acknowledgedAt(ctx: Context): Long =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_ACK_AT, 0L)

    /**
     * Suggests a sleep recovery point for [key] (or the last read book if null), combining:
     *  1. Pixel Watch / Health Connect sleep onset minus [bufferMinutes], or
     *  2. Smart Pause auto-stop fallback (when no watch sleep matched).
     */
    fun suggestRecovery(
        ctx: Context,
        key: String? = null,
        sleepWindows: List<WatchSleep.SleepWindow>? = null,
        bufferMinutes: Int = SleepTimer.sleepBufferMinutes(ctx),
        lastAutoPauseAt: Long = SleepTimer.lastAutoPausedAt(ctx),
        inferFromVitals: Boolean = true,
    ): Recovery? {
        val targetKey = key ?: SmartMatcher.last(ctx)?.key ?: return null
        val app = ctx.applicationContext
        val trail = synchronized(lock) { ensureLoaded(app); entries.filter { it.key == targetKey } }
        val sessions = recoverySessions(trail)
        if (sessions.isEmpty()) return null
        val explicit = sleepWindows ?: WatchSleep.readRecentSleep(ctx)
        val currentParagraph = SmartMatcher.last(ctx)?.takeIf { it.key == targetKey }?.paragraph
            ?: sessions.first().last().paragraph
        for (session in sessions) {
            val from = session.first().at
            val to = session.last().at
            // A recorded sleep of another time (yesterday's nap) says nothing about this reading: ask the pulse then.
            val windows = if (!inferFromVitals || WatchSleep.matchSleepToReading(explicit, from, to) != null) explicit
                else explicit + listOfNotNull(WatchSleep.inferSleepForReading(ctx, from, to))
            computeRecovery(
                session = session,
                currentParagraph = currentParagraph,
                sleepWindows = windows,
                bufferMinutes = bufferMinutes,
                lastAutoPauseAt = lastAutoPauseAt,
                lastActivityAt = activityBefore(lastAutoPauseAt, SleepTimer.lastAutoPauseActivityAt(ctx), lastUserActivityAt),
                acknowledgedAt = acknowledgedAt(ctx),
            )?.let { return it }
        }
        return null
    }

    /** The last sign of wakefulness before the Smart Pause at [autoPauseAt]: remembered when it fired, because the start
     * of the next reading is an activity too and would hide it. */
    internal fun activityBefore(autoPauseAt: Long, rememberedAt: Long, latestAt: Long): Long =
        if (autoPauseAt > 0L && latestAt > autoPauseAt && rememberedAt in 1L..autoPauseAt) rememberedAt else latestAt

    internal fun computeRecovery(
        session: List<Entry>,
        currentParagraph: Int,
        sleepWindows: List<WatchSleep.SleepWindow>,
        bufferMinutes: Int,
        lastAutoPauseAt: Long,
        lastActivityAt: Long,
        acknowledgedAt: Long,
    ): Recovery? {
        if (session.isEmpty()) return null
        val firstAt = session.first().at
        val lastAt = session.last().at
        val bufferMs = bufferMinutes.coerceIn(0, 30) * 60_000L

        // 1. Prefer watch sleep session overlapping this reading session.
        val watch = WatchSleep.matchSleepToReading(sleepWindows, firstAt, lastAt)
        if (watch != null) {
            val targetAt = (watch.fellAsleepAt - bufferMs).coerceAtLeast(firstAt)
            val entry = findAt(session, targetAt) ?: session.first()
            val skipped = (currentParagraph - entry.paragraph).coerceAtLeast(0)
            val ack = acknowledgedAt > 0L && kotlin.math.abs(acknowledgedAt - watch.fellAsleepAt) < 15 * 60_000L
            return Recovery(
                fellAsleepAt = watch.fellAsleepAt,
                targetAt = targetAt,
                entry = entry,
                currentParagraph = currentParagraph,
                skippedParagraphs = skipped,
                source = "watch",
                sourceLabel = watch.source,
                wokeUpAt = watch.wokeUpAt,
                acknowledged = ack,
            )
        }

        // 2. Fallback: Smart Pause fired during this reading session.
        if (lastAutoPauseAt in (firstAt - 5 * 60_000L)..(lastAt + 10 * 60_000L)) {
            val guessAt = when {
                lastActivityAt in firstAt..lastAutoPauseAt -> lastActivityAt
                else -> (lastAutoPauseAt - ((lastAutoPauseAt - firstAt) / 2).coerceIn(10 * 60_000L, 30 * 60_000L))
            }
            val targetAt = (guessAt - bufferMs).coerceAtLeast(firstAt)
            val entry = findAt(session, targetAt) ?: session.first()
            val skipped = (currentParagraph - entry.paragraph).coerceAtLeast(0)
            val ack = acknowledgedAt > 0L && kotlin.math.abs(acknowledgedAt - lastAutoPauseAt) < 15 * 60_000L
            return Recovery(
                fellAsleepAt = guessAt,
                targetAt = targetAt,
                entry = entry,
                currentParagraph = currentParagraph,
                skippedParagraphs = skipped,
                source = "autopause",
                sourceLabel = "Умная пауза",
                wokeUpAt = lastAutoPauseAt,
                acknowledged = ack,
            )
        }

        return null
    }

    /**
     * JSON status payload for KOReader (`SmartBookProvider.call("sleep_status")`).
     * Includes raw watch sleep timestamps so KOReader can also match against its own xpointer trail
     * even if the book is not indexed in Skaz's SmartLibrary.
     */
    fun statusJson(ctx: Context, forceWatchRefresh: Boolean = false, trailFromMs: Long = 0L, trailToMs: Long = 0L): String {
        val explicitWindows = WatchSleep.readRecentSleep(ctx, forceRefresh = forceWatchRefresh)
        var matchedWindows = explicitWindows
        if (trailFromMs > 0L && trailToMs > trailFromMs &&
            WatchSleep.matchSleepToReading(explicitWindows, trailFromMs, trailToMs) == null) {
            WatchSleep.inferSleepForReading(ctx, trailFromMs, trailToMs)?.let { inferred ->
                matchedWindows = explicitWindows + inferred
            }
        }
        val latest = matchedWindows.maxByOrNull { it.wokeUpAt }
        val bufferMin = SleepTimer.sleepBufferMinutes(ctx)
        val autoPausedAt = SleepTimer.lastAutoPausedAt(ctx)
        val ackAt = acknowledgedAt(ctx)
        // The pulse of the reader's own trail was already looked at above.
        val recovery = suggestRecovery(ctx, null, matchedWindows, bufferMin, autoPausedAt, inferFromVitals = trailFromMs <= 0L)

        val o = JSONObject()
        o.put("watch_supported", WatchSleep.isSupported())
        o.put("watch_connected", WatchSleep.hasPermission(ctx))
        o.put("watch_sensors", WatchSleep.grantedSensorsLabel(ctx))
        o.put("buffer_minutes", bufferMin)
        o.put("smart_pause_enabled", SleepTimer.smartPauseEnabled(ctx))
        o.put("smart_pause_minutes", SleepTimer.smartPauseMinutes(ctx))
        o.put("smart_pause_remaining_s", SleepTimer.smartPauseRemainingSeconds())
        o.put("fading", SleepTimer.isFading())
        o.put("last_auto_pause", autoPausedAt)
        o.put("last_activity", activityBefore(autoPausedAt, SleepTimer.lastAutoPauseActivityAt(ctx), lastUserActivityAt))
        o.put("acknowledged_at", ackAt)

        if (latest != null) {
            o.put("watch_sleep_start", latest.fellAsleepAt)
            o.put("watch_sleep_end", latest.wokeUpAt)
            o.put("watch_source", latest.source)
        } else {
            o.put("watch_sleep_start", 0L)
            o.put("watch_sleep_end", 0L)
            o.put("watch_source", "")
        }

        val sessionsArr = JSONArray()
        for (w in matchedWindows.takeLast(5)) {
            sessionsArr.put(JSONObject()
                .put("start", w.fellAsleepAt)
                .put("end", w.wokeUpAt)
                .put("source", w.source))
        }
        o.put("watch_sessions", sessionsArr)

        if (recovery != null) {
            o.put("recovery_source", recovery.source)
            o.put("recovery_label", recovery.sourceLabel)
            o.put("recovery_sleep_at", recovery.fellAsleepAt)
            o.put("recovery_target_at", recovery.targetAt)
            o.put("recovery_paragraph", recovery.entry.paragraph)
            o.put("recovery_section", recovery.entry.sectionTitle)
            o.put("recovery_snippet", recovery.entry.snippet)
            o.put("recovery_skipped", recovery.skippedParagraphs)
            o.put("recovery_acknowledged", recovery.acknowledged)
        }
        return o.toString()
    }

    private fun ensureLoaded(ctx: Context) {
        if (loaded) return
        loaded = true
        val file = File(ctx.filesDir, FILE_NAME)
        if (!file.isFile) return
        runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            lastUserActivityAt = maxOf(lastUserActivityAt, root.optLong("lastActivity", 0L))
            val arr = root.optJSONArray("entries") ?: return@runCatching
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                entries.add(Entry(
                    at = e.optLong("at", 0L),
                    key = e.optString("key"),
                    paragraph = e.optInt("p", 0),
                    section = e.optInt("s", 0),
                    sectionTitle = e.optString("st"),
                    snippet = e.optString("sn"),
                    userActive = e.optBoolean("a", false),
                ))
            }
            while (entries.size > MAX_ENTRIES) entries.removeAt(0)
        }
    }

    private fun saveLocked(ctx: Context) {
        dirty = false
        savedAt = System.currentTimeMillis()
        runCatching {
            val arr = JSONArray()
            for (e in entries) {
                arr.put(JSONObject()
                    .put("at", e.at)
                    .put("key", e.key)
                    .put("p", e.paragraph)
                    .put("s", e.section)
                    .put("st", e.sectionTitle)
                    .put("sn", e.snippet)
                    .put("a", e.userActive))
            }
            val root = JSONObject()
                .put("version", 1)
                .put("lastActivity", lastUserActivityAt)
                .put("entries", arr)
            val target = File(ctx.filesDir, FILE_NAME)
            val tmp = File(ctx.filesDir, "$FILE_NAME.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(target)) tmp.copyTo(target, overwrite = true).also { tmp.delete() }
        }
    }
}
