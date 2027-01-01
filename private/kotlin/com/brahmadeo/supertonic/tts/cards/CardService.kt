package com.brahmadeo.supertonic.tts.cards

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.brahmadeo.supertonic.tts.utils.SilentKeepAlive
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Очередь открыток: по одной, в порядке просьб. Ход виден экрану и «Рае»; на диск пишется только начало и итог. */
object CardJobs {
    data class Live(val id: String = "", val stage: String = "", val percent: Int = 0, /** Растёт, когда список на диске изменился. */ val revision: Int = 0)
    private val mutable = MutableStateFlow(Live())
    val live = mutable.asStateFlow()
    private val queue = ArrayDeque<String>()
    private var maker: CardMaker? = null
    const val MAX_QUEUE = 5
    const val API = "cards_api"

    fun apiOn(ctx: Context) = ctx.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE).getBoolean(API, false)

    /** Есть чем читать: модель на телефоне или облачный голос. */
    fun ready(ctx: Context) = com.brahmadeo.supertonic.tts.utils.AssetManager.isReady(ctx) || FishAudio.ready(ctx)

    @Synchronized fun full() = queue.size >= MAX_QUEUE
    @Synchronized fun waiting(id: String) = id in queue
    @Synchronized fun busy() = maker != null || queue.isNotEmpty()

    /** false: Android не дал начать из фона, нужен экран Skaz (он вызовет [start]). */
    fun add(ctx: Context, id: String): Boolean {
        synchronized(this) { if (id !in queue && live.value.id != id) queue += id }
        changed()
        return start(ctx)
    }

    fun start(ctx: Context): Boolean = runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, CardService::class.java)) }
        .onFailure { Log.w("Cards", "start: ${it.javaClass.simpleName}") }.isSuccess

    /** Состояние для «Раи» и экрана: на диске «в очереди», а в очереди её нет — процесс закрывали. */
    fun state(card: Card): String = when {
        live.value.id == card.id -> "running"
        card.state == CardStore.QUEUED && !waiting(card.id) -> if (card.file.isNotEmpty()) CardStore.DONE else CardStore.ERROR
        else -> card.state
    }

    /** Переделка не удалась — прежняя готовая запись никуда не девается. */
    internal fun kept(card: Card, result: Card, audio: Boolean): Card = if (result.state == CardStore.DONE || !audio) result else card.copy(state = CardStore.DONE, error = "",
        notes = listOf(if (result.state == CardStore.CANCELLED) "Переделку остановили, осталась прежняя запись" else "Переделать не вышло: ${result.error}. Осталась прежняя запись"))

    fun cancel(ctx: Context, id: String) {
        val queued = synchronized(this) { if (live.value.id == id) maker?.cancel(); queue.remove(id) }
        if (queued) CardStore.load(ctx, id)?.let { CardStore.save(ctx, kept(it, it.copy(state = CardStore.CANCELLED), CardStore.audio(ctx, it) != null)) }
        changed()
    }

    fun cancelAll(ctx: Context) { synchronized(this) { queue.toList() }.forEach { cancel(ctx, it) }; synchronized(this) { maker?.cancel() } }

    fun changed() { synchronized(this) { mutable.value = mutable.value.copy(revision = mutable.value.revision + 1) } }

    /** Собирает очередь до конца; вызывается службой, в её потоке. */
    internal fun work(ctx: Context, onDone: (Card) -> Unit) {
        while (true) {
            val card = synchronized(this) {
                val id = queue.removeFirstOrNull() ?: return
                val card = CardStore.load(ctx, id) ?: return@synchronized null
                maker = CardMaker(ctx, card) { stage, percent -> synchronized(this) { mutable.value = mutable.value.copy(id = id, stage = stage, percent = percent) } }
                mutable.value = mutable.value.copy(id = id, stage = "Подготовка", percent = 0)
                card
            } ?: continue
            val worker = maker!!
            val result = try { worker.make() } catch (e: Throwable) {
                Log.w("Cards", "failed: ${e.javaClass.simpleName}")
                if (worker.cancelled) card.copy(state = CardStore.CANCELLED)
                else card.copy(state = CardStore.ERROR, error = if (e is CardProblem) e.message.orEmpty() else if (e is OutOfMemoryError) "Не хватило памяти" else "Не получилось собрать открытку")
            }
            // Удалена, пока собиралась: не воскрешать.
            if (CardStore.load(ctx, card.id) != null) runCatching { CardStore.save(ctx, kept(card, result, CardStore.audio(ctx, card) != null)) } else CardStore.delete(ctx, card.id)
            synchronized(this) { maker = null; mutable.value = Live(revision = mutable.value.revision + 1) }
            runCatching { CardStore.expire(ctx) }
            com.brahmadeo.supertonic.tts.bridge.BridgeEvents.card(ctx, card.id, result.state)
            if (result.state != CardStore.CANCELLED) onDone(result)
        }
    }
}

/** Служба переднего плана: сборка не зависит от экрана и от того, открыта ли «Рая». */
class CardService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var wake: PowerManager.WakeLock? = null
    private var alive = false
    private var job: Job? = null
    private var lastStart = 0
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel(CHANNEL, "Аудиооткрытки", NotificationManager.IMPORTANCE_LOW))
        // Android даёт такой службе шесть часов в сутки (сюда входит и подготовка книг): дальше начать нельзя, но и падать незачем.
        try { startForeground(NOTE, progress(CardJobs.live.value)) } catch (e: IllegalStateException) {
            Log.w("Cards", "foreground: ${e.javaClass.simpleName}"); if (job?.isActive != true) { CardJobs.cancelAll(this); stopSelf() }; return START_NOT_STICKY
        }
        if (intent?.action == STOP) CardJobs.cancelAll(this)
        if (job?.isActive == true) return START_NOT_STICKY
        if (wake?.isHeld != true) wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Skaz:Cards").apply { acquire(3 * 60 * 60_000L) }
        if (!alive) { alive = true; SilentKeepAlive.start() }
        job = scope.launch {
            val shown = launch { CardJobs.live.collect { if (it.id.isNotEmpty()) { manager.notify(NOTE, progress(it)); delay(1000) } } }
            // Просьба могла прийти между последней открыткой и остановкой службы.
            do withContext(Dispatchers.IO) { CardJobs.work(applicationContext) { ready(manager, it) } } while (CardJobs.busy())
            shown.cancel()
            stopSelf(lastStart)
        }
        return START_NOT_STICKY
    }

    private fun open() = PendingIntent.getActivity(this, 0, Intent(this, CardsActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun progress(s: CardJobs.Live): Notification = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle("Skaz собирает аудиооткрытку").setContentText(s.stage.ifEmpty { "Подготовка" }).setProgress(100, s.percent, s.percent == 0)
        .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open())
        .addAction(android.R.drawable.ic_delete, "Остановить", PendingIntent.getService(this, 0, Intent(this, CardService::class.java).setAction(STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)).build()

    private fun ready(manager: NotificationManager, card: Card) {
        val done = card.state == CardStore.DONE
        manager.notify(NOTE + 1, NotificationCompat.Builder(this, CHANNEL).setSmallIcon(if (done) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
            .setContentTitle(if (done) "Готово: ${card.request.title}" else "Не получилось: ${card.request.title}")
            .setContentText(if (done) "Послушайте перед отправкой" else card.error).setAutoCancel(true).setContentIntent(open()).build())
    }

    override fun onTimeout(startId: Int, fgsType: Int) { CardJobs.cancelAll(this); stopSelf() }
    override fun onDestroy() {
        // Система закрывает службу посреди работы: без неё сборку всё равно заморозят.
        if (job?.isActive == true) CardJobs.cancelAll(this)
        scope.cancel()
        if (wake?.isHeld == true) wake?.release()
        if (alive) { alive = false; SilentKeepAlive.stop() }
        super.onDestroy()
    }

    private companion object { const val CHANNEL = "cards"; const val NOTE = 4231; const val STOP = "stop" }
}
