package com.brahmadeo.supertonic.tts.cards

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.CalendarContract.Instances
import androidx.core.app.NotificationCompat
import java.util.Calendar
import java.util.TimeZone

/** Дни рождения из календаря телефона (Google кладёт туда и контакты). Читается только на телефоне, никуда не уходит. */
object CardBirthdays {
    private const val KEY = "card_birthdays"
    data class Day(val name: String, /** 0 — сегодня. */ val inDays: Int)

    fun allowed(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
    fun on(ctx: Context) = ctx.getSharedPreferences("SupertonicPrefs", 0).getBoolean(KEY, false) && allowed(ctx)
    fun set(ctx: Context, on: Boolean) { ctx.getSharedPreferences("SupertonicPrefs", 0).edit().putBoolean(KEY, on).apply(); BirthdayJob.schedule(ctx, true) }

    fun phrase(name: String) = "Поздравь с днём рождения: $name"

    fun soon(ctx: Context, days: Int): List<Day> {
        if (!allowed(ctx)) return emptyList()
        // События на весь день хранятся в полночь UTC: сравниваются даты, а не миллисекунды.
        val now = Calendar.getInstance(); val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { clear(); set(now[Calendar.YEAR], now[Calendar.MONTH], now[Calendar.DAY_OF_MONTH]) }.timeInMillis
        val uri = Instances.CONTENT_URI.buildUpon().also { ContentUris.appendId(it, utc - DAY); ContentUris.appendId(it, utc + (days + 1) * DAY) }.build()
        val out = ArrayList<Day>()
        runCatching {
            ctx.contentResolver.query(uri, arrayOf(Instances.TITLE, Instances.BEGIN, Instances.ALL_DAY, Instances.CALENDAR_DISPLAY_NAME, Instances.OWNER_ACCOUNT), null, null, Instances.BEGIN)?.use { c ->
                while (c.moveToNext()) {
                    val name = CardBirthdayName.of(c.getString(0).orEmpty(), c.getString(3).orEmpty() + " " + c.getString(4).orEmpty()) ?: continue
                    val begin = c.getLong(1); val local = if (c.getInt(2) == 1) begin else begin + TimeZone.getDefault().getOffset(begin)
                    val day = Math.floorDiv(local, DAY) - utc / DAY
                    if (day in 0..days) out += Day(name, day.toInt())
                }
            }
        }
        return out.distinctBy { it.name.lowercase() }
    }
    private const val DAY = 86_400_000L
}

/** Раз в день, около десяти утра: сегодня или завтра день рождения — предложить открытку. */
class BirthdayJob : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        Thread {
            if (CardBirthdays.on(this)) runCatching { tell(CardBirthdays.soon(this, 1)) }
            jobFinished(params, false); schedule(this, true)
        }.start()
        return true
    }
    override fun onStopJob(params: JobParameters?) = false

    private fun tell(days: List<CardBirthdays.Day>) {
        val manager = getSystemService(NotificationManager::class.java)
        if (days.isNotEmpty() && Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel(CHANNEL, "Дни рождения", NotificationManager.IMPORTANCE_DEFAULT))
        for ((i, d) in days.take(5).withIndex()) {
            val open = PendingIntent.getActivity(this, 100 + i, Intent(this, CardsActivity::class.java).putExtra("phrase", CardBirthdays.phrase(d.name)), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            manager.notify(NOTE + i, NotificationCompat.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_menu_my_calendar)
                .setContentTitle("${if (d.inDays == 0) "Сегодня" else "Завтра"} день рождения: ${d.name}").setContentText("Нажмите, чтобы сделать аудиооткрытку").setAutoCancel(true).setContentIntent(open).build())
        }
    }

    companion object {
        private const val ID = 4233; private const val NOTE = 4240; private const val CHANNEL = "birthdays"
        fun schedule(ctx: Context, again: Boolean = false) {
            val jobs = ctx.getSystemService(JobScheduler::class.java) ?: return
            if (!CardBirthdays.on(ctx)) return jobs.cancel(ID)
            if (!again && jobs.getPendingJob(ID) != null) return
            val next = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 10); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); if (timeInMillis <= System.currentTimeMillis() + 60_000) add(Calendar.DAY_OF_YEAR, 1) }.timeInMillis - System.currentTimeMillis()
            jobs.schedule(JobInfo.Builder(ID, ComponentName(ctx, BirthdayJob::class.java)).setMinimumLatency(next).setOverrideDeadline(next + 3 * 3600_000L).setPersisted(true).build())
        }
    }
}
