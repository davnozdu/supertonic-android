package com.brahmadeo.supertonic.tts.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import com.brahmadeo.supertonic.tts.QuickReadActivity
import com.brahmadeo.supertonic.tts.R

object ReadingControls {
    /** «Умная книга» is on and has books (from the folder or prepared): its button is in the notification. */
    private fun smartBook(ctx: Context) = com.brahmadeo.supertonic.tts.books.smart.SmartMatcher.enabled(ctx) &&
        runCatching { !com.brahmadeo.supertonic.tts.books.smart.SmartLibrary.isEmpty(ctx) }.getOrDefault(false)
    private val main = Handler(Looper.getMainLooper())
    private data class Controls(val pause: () -> Unit, val stop: () -> Unit, val play: () -> Unit, val paragraph: (Int) -> Unit)
    private val listeners = LinkedHashMap<Any, Controls>()
    @Volatile private var externalReading = false
    @Volatile private var paused = false
    fun register(ctx: Context, owner: Any, pause: () -> Unit, stop: () -> Unit, play: () -> Unit = {}, paragraph: (Int) -> Unit = {}) { main.post {
        listeners[owner] = Controls(pause, stop, play, paragraph); show(ctx)
    } }
    fun unregister(owner: Any) { main.post { listeners.remove(owner) } }
    fun externalStarted(ctx: Context) { externalReading = true; paused = false; main.post { show(ctx) } }
    fun internalStarted() { externalReading = false; paused = false }
    fun play(ctx: Context) { main.post {
        SleepTimer.manualResume()
        SleepTimer.noteUserInteraction(ctx)
        paused = false
        if (externalReading) {
            val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY))
        } else listeners.values.toList().forEach { runCatching { it.play() } }
        show(ctx)
    } }
    fun paragraph(ctx: Context, direction: Int) { main.post {
        if (externalReading) android.widget.Toast.makeText(ctx, "Переходы по абзацам доступны для статей внутри Skaz.", android.widget.Toast.LENGTH_SHORT).show()
        else listeners.values.toList().forEach { runCatching { it.paragraph(direction) } }
    } }
    fun pause(ctx: Context, keepCocoon: Boolean = false) = command(ctx, false, keepCocoon)
    fun stop(ctx: Context) = command(ctx, true, false)
    private fun command(ctx: Context, stop: Boolean, keepCocoon: Boolean = false) {
        val action = Runnable {
        SleepTimer.block()
        SleepTimer.noteReadingStopped()
        paused = !stop
        if (stop) { com.brahmadeo.supertonic.tts.article.ArticleSession.cancel(); com.brahmadeo.supertonic.tts.utils.QueueManager.clear() }
        // Stop the requesting reader before flushing its queued Android audio.
        if (externalReading) {
            val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val key = if (stop) KeyEvent.KEYCODE_MEDIA_STOP else KeyEvent.KEYCODE_MEDIA_PAUSE
            runCatching {
                audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
                audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
            }
        }
        listeners.values.toList().forEach { callbacks -> runCatching { if (stop) callbacks.stop() else callbacks.pause() } }
        // keepCocoon: the sleep timer has already started the dissolving background.
        if (!keepCocoon || stop) com.brahmadeo.supertonic.tts.music.BackgroundMusic.stopTts()
        show(ctx)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action.run() else main.post(action)
    }
    fun panel(ctx: Context, paste: Boolean = false): PendingIntent = PendingIntent.getActivity(ctx, if(paste) 5412 else 5411,
        Intent(ctx, QuickReadActivity::class.java).putExtra("paste", paste), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    /** «Уведомление с управлением всегда»: a swiped-away panel notification is shown again. */
    const val ALWAYS_KEY = "reading_panel_always"
    fun dismissed(ctx: Context) {
        if (!ctx.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE).getBoolean(ALWAYS_KEY, true)) return
        // After the swipe animation, or the shade drops the new one with it.
        main.postDelayed({ show(ctx.applicationContext) }, 600)
    }
    /** Books were added or a book was recognised: the notification shows «Умная книга». */
    fun refresh(ctx: Context) { main.post { show(ctx) } }
    const val NOTIFICATION = 5411
    fun show(ctx: Context) {
        val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { manager.notify(NOTIFICATION, notification(ctx)) }
    }
    /** The panel's notification; ReadingGuardService stands on the same one while a reader reads. */
    fun notification(ctx: Context): android.app.Notification {
        val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ReadingNotificationChannels.create(manager, ReadingNotificationChannels.PANEL, "quick_read", "Быстрое чтение")
        fun command(action: String, id: Int) = PendingIntent.getBroadcast(ctx, id,
            Intent(ctx, ReadingControlReceiver::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(ctx, ReadingNotificationChannels.PANEL)
            .setSmallIcon(R.mipmap.ic_launcher).setContentTitle("Skaz · быстрое чтение")
            .setContentText(if (smartBook(ctx)) "Нажмите: умная книга · текст или ссылка · таймер сна" else "Текст или ссылка · управление чтением · таймер сна")
            .setContentIntent(panel(ctx)).setOnlyAlertOnce(true)
            // Android 14+ lets the user swipe away even an ongoing notification: it comes back (see ALWAYS_KEY).
            .setDeleteIntent(command("dismissed", 5417))
            .setOngoing(true).setAutoCancel(false).setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT).setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            // Three buttons fit: with «Умная книга» its button takes the place of «Вставить» (still in the panel). It opens
            // the panel with «Ранее в книге» / «Эта глава» / «Чем закончится» and the choice of a book on top.
            .apply { if (smartBook(ctx)) addAction(android.R.drawable.ic_menu_recent_history, "Умная книга", panel(ctx))
                else addAction(android.R.drawable.ic_menu_edit, "Вставить", panel(ctx, true)) }
            // After a pause the same slot resumes: Moon+ gets a media Play key, Skaz's own reading resumes.
            .apply { if (paused) addAction(android.R.drawable.ic_media_play, "Продолжить", command("play", 5415))
                else addAction(android.R.drawable.ic_media_pause, "Пауза", command("pause", 5413)) }
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Стоп", command("stop", 5414)).build()
    }
}
class ReadingControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "stop") ReadingControls.stop(context)
        else if (intent.action == "pause") ReadingControls.pause(context)
        else if (intent.action == "play") ReadingControls.play(context)
        else if (intent.action == "dismissed") ReadingControls.dismissed(context)
    }
}
