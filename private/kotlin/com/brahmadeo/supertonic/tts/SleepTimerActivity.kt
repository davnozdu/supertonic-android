package com.brahmadeo.supertonic.tts

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.brahmadeo.supertonic.tts.books.smart.SleepJournal
import com.brahmadeo.supertonic.tts.books.smart.SmartMatcher
import com.brahmadeo.supertonic.tts.books.smart.SmartRecap
import com.brahmadeo.supertonic.tts.books.smart.SmartRecapService
import com.brahmadeo.supertonic.tts.service.ExternalAudioSleep
import com.brahmadeo.supertonic.tts.service.ReadingControls
import com.brahmadeo.supertonic.tts.service.SleepTimer
import com.brahmadeo.supertonic.tts.service.WatchSleep
import com.brahmadeo.supertonic.tts.ui.theme.SupertonicTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SleepTimerActivity : ComponentActivity() {
    private val refreshNonce = mutableIntStateOf(0)

    override fun onResume() {
        super.onResume()
        WatchSleep.invalidateCache()
        refreshNonce.intValue++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        SleepTimer.initialize(this)
        setContent { SupertonicTheme {
            val status by SleepTimer.status.collectAsState()
            var minutes by remember { mutableStateOf("30") }
            var smartOn by remember { mutableStateOf(SleepTimer.smartPauseEnabled(this)) }
            var smartMinutes by remember { mutableIntStateOf(SleepTimer.smartPauseMinutes(this)) }
            var nightOnly by remember { mutableStateOf(SleepTimer.smartPauseNightOnly(this)) }
            var smartSleepOn by remember { mutableStateOf(SleepTimer.smartSleepEnabled(this)) }
            var cozyOn by remember { mutableStateOf(SleepTimer.cozyModeEnabled(this)) }
            var externalMediaOn by remember { mutableStateOf(ExternalAudioSleep.isEnabled(this)) }
            var fadeOn by remember { mutableStateOf(SleepTimer.fadeEnabled(this)) }
            var shakeOn by remember { mutableStateOf(SleepTimer.shakeExtendEnabled(this)) }
            var bufferMin by remember { mutableIntStateOf(SleepTimer.sleepBufferMinutes(this)) }

            val watchSupported = remember { WatchSleep.isSupported() }
            var watchGranted by remember { mutableStateOf(WatchSleep.hasPermission(this)) }
            var bgGranted by remember { mutableStateOf(WatchSleep.hasBackgroundPermission(this)) }
            var latestSleep by remember { mutableStateOf<WatchSleep.SleepWindow?>(null) }
            var liveWatch by remember { mutableStateOf<WatchSleep.LiveAssessment?>(null) }
            var recovery by remember { mutableStateOf<SleepJournal.Recovery?>(null) }
            var checkingWatch by remember { mutableStateOf(false) }
            val scope = rememberCoroutineScope()
            val timeFmt = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }

            fun reloadWatch(force: Boolean) {
                watchGranted = WatchSleep.hasPermission(this@SleepTimerActivity)
                bgGranted = WatchSleep.hasBackgroundPermission(this@SleepTimerActivity)
                scope.launch {
                    checkingWatch = true
                    val triple = withContext(Dispatchers.IO) {
                        val sessions = WatchSleep.readRecentSleep(this@SleepTimerActivity, forceRefresh = force)
                        val latest = sessions.maxByOrNull { it.wokeUpAt }
                        val rec = SleepJournal.suggestRecovery(this@SleepTimerActivity, sleepWindows = sessions)
                        val live = if (watchGranted) WatchSleep.assessLiveState(
                            this@SleepTimerActivity, System.currentTimeMillis() - 30 * 60_000L
                        ) else null
                        Triple(latest, rec, live)
                    }
                    latestSleep = triple.first
                    recovery = triple.second
                    liveWatch = triple.third
                    checkingWatch = false
                }
            }

            fun openHealthConnectHome() {
                runCatching { startActivity(WatchSleep.permissionIntent(this@SleepTimerActivity)) }
                    .onFailure {
                        Toast.makeText(this@SleepTimerActivity, "Не удалось открыть Health Connect", Toast.LENGTH_SHORT).show()
                    }
            }

            val healthPermLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions()
            ) { results ->
                WatchSleep.invalidateCache()
                val grantedAny = results.values.any { it } || WatchSleep.hasPermission(this@SleepTimerActivity)
                if (!grantedAny) {
                    // Android suppresses the runtime dialog after repeated denials: open Health Connect settings directly.
                    openHealthConnectHome()
                }
                reloadWatch(force = true)
            }

            LaunchedEffect(refreshNonce.intValue) { reloadWatch(force = false) }

            Scaffold(topBar = { TopAppBar(title = { Text("Таймер сна и часы") }, navigationIcon = {
                TextButton(onClick = { finish() }) { Text("Назад") }
            }) }) { padding ->
                Column(
                    Modifier.padding(padding).padding(horizontal = 20.dp, vertical = 12.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Text(status, style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Таймер плавно приглушает речь, музыку и звуки сцены, затем ставит чтение на паузу. Доступен из уведомления во время чтения.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (time in listOf(15, 30, 60)) Button(onClick = {
                            SleepTimer.setMinutes(this@SleepTimerActivity, time); finish()
                        }) { Text("$time мин.") }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = minutes,
                            onValueChange = { minutes = it.filter(Char::isDigit).take(3) },
                            label = { Text("Своё время, 1–720 мин.") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(enabled = (minutes.toIntOrNull() ?: 0) in 1..720, onClick = {
                            SleepTimer.setMinutes(this@SleepTimerActivity, minutes.toInt()); finish()
                        }) { Text("Задать") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { SleepTimer.setAtEnd(this@SleepTimerActivity); finish() }) { Text("До конца статьи") }
                        TextButton(onClick = { SleepTimer.cancel(this@SleepTimerActivity) }) { Text("Выключить") }
                    }

                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Умный сон (вечерний уют)", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "Читает датчики часов (сон, пульс, шаги из Health Connect), понимает, когда вы засыпаете, и мягко убаюкивает плавным снижением громкости.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Switch(smartSleepOn, { smartSleepOn = it; SleepTimer.setSmartSleepEnabled(this@SleepTimerActivity, it) })
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Домашний уют", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "Режим спокойного отдыха: убирает резкие крики и громкие звуковые эффекты, мягко выравнивает шёпот и делает голос теплее.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Switch(cozyOn, { cozyOn = it; SleepTimer.setCozyModeEnabled(this@SleepTimerActivity, it) })
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("YouTube и другие плееры", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "Отслеживает фоновый звук других приложений, плавно убавляет громкость при засыпании, ставит их на паузу и возвращает исходную громкость.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Switch(externalMediaOn, { externalMediaOn = it; ExternalAudioSleep.setEnabled(this@SleepTimerActivity, it) })
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Плавное затухание перед паузой (30 с)")
                            Text("Звук уходит мягко вместо резкого обрыва.", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(fadeOn, { fadeOn = it; SleepTimer.setFadeEnabled(this@SleepTimerActivity, it) })
                    }
                    if (fadeOn) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Продлить встряхиванием")
                            Text("Если качнуть телефон во время затухания, чтение продолжится (+15 мин).", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(shakeOn, { shakeOn = it; SleepTimer.setShakeExtendEnabled(this@SleepTimerActivity, it) })
                    }

                    ElevatedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                                    Text("Умная пауза", style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        "Если забыли поставить таймер и уснули: при погашенном экране и без движения телефона чтение плавно встанет на паузу.",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                Switch(smartOn, { smartOn = it; SleepTimer.setSmartPauseEnabled(this@SleepTimerActivity, it) })
                            }
                            if (smartOn) {
                                Text("Через сколько ставить паузу", style = MaterialTheme.typography.labelLarge)
                                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    for (m in listOf(30, 45, 60, 90, 120)) FilterChip(
                                        selected = smartMinutes == m,
                                        onClick = { smartMinutes = m; SleepTimer.setSmartPauseMinutes(this@SleepTimerActivity, m) },
                                        label = { Text("$m мин") }
                                    )
                                }
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                                        Text("Только ночью (22:00–07:00)")
                                        Text("Днём умная пауза не срабатывает.", style = MaterialTheme.typography.bodySmall)
                                    }
                                    Switch(nightOnly, { nightOnly = it; SleepTimer.setSmartPauseNightOnly(this@SleepTimerActivity, it) })
                                }
                            }
                        }
                    }

                    ElevatedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Часы и Google Здоровье (Health Connect)", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Skaz читает данные сна, пульса и шагов с часов (Google Pixel Watch / Fitbit и других) через Android Health Connect: " +
                                    "во время ходьбы умная пауза не мешает, а если уснули — утром KOReader и «Умная книга» вернут вас к месту сна и расскажут, что вы пропустили.",
                                style = MaterialTheme.typography.bodySmall
                            )
                            if (!watchSupported) {
                                Text("Health Connect доступен на Android 14 и новее.", style = MaterialTheme.typography.bodySmall)
                            } else {
                                val sleep = latestSleep
                                val sensors = WatchSleep.grantedSensorsLabel(this@SleepTimerActivity)
                                val statusLine = when {
                                    !watchGranted -> "Доступ к Health Connect не выдан."
                                    checkingWatch -> "Проверка данных часов…"
                                    sleep != null -> "Подключено ($sensors) · последний сон: ${timeFmt.format(Date(sleep.fellAsleepAt))} – ${timeFmt.format(Date(sleep.wokeUpAt))} (${sleep.source})"
                                    else -> "Подключено ($sensors) · записей сна за последние 36 часов пока нет."
                                }
                                Text(statusLine, style = MaterialTheme.typography.bodyMedium)
                                if (watchGranted && !bgGranted) {
                                    Text(
                                        "Важно: разрешите чтение Health Connect в фоне, чтобы ночью (при открытом KOReader или YouTube) часы тоже передавали пульс и сон.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                                liveWatch?.let { live ->
                                    val stateRu = when (live.state) {
                                        WatchSleep.LiveState.AWAKE -> "Бодрствуете"
                                        WatchSleep.LiveState.DROWSY -> "Засыпание"
                                        WatchSleep.LiveState.LIKELY_ASLEEP -> "Сон"
                                        WatchSleep.LiveState.UNKNOWN -> "Ожидание данных"
                                    }
                                    Text(
                                        "Сейчас по часам: $stateRu · ${live.reason}",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = {
                                        if (!watchGranted || !bgGranted) {
                                            runCatching { healthPermLauncher.launch(WatchSleep.ALL_PERMISSIONS) }
                                                .onFailure { openHealthConnectHome() }
                                        } else {
                                            openHealthConnectHome()
                                        }
                                    }) {
                                        Text(
                                            when {
                                                !watchGranted -> "Подключить Health Connect"
                                                !bgGranted -> "Разрешить чтение в фоне"
                                                else -> "Открыть Health Connect"
                                            }
                                        )
                                    }
                                    if (watchGranted) OutlinedButton(enabled = !checkingWatch, onClick = { reloadWatch(force = true) }) {
                                        Text("Обновить")
                                    }
                                }
                            }

                            Text("Откат до момента засыпания", style = MaterialTheme.typography.labelLarge)
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                for (b in listOf(0, 3, 5, 10, 15)) FilterChip(
                                    selected = bufferMin == b,
                                    onClick = { bufferMin = b; SleepTimer.setSleepBufferMinutes(this@SleepTimerActivity, b) },
                                    label = { Text(if (b == 0) "Точно" else "−$b мин") }
                                )
                            }

                            val extPaused = remember(refreshNonce.intValue) { ExternalAudioSleep.lastPausedAt(this@SleepTimerActivity) }
                            val sleepWin = latestSleep
                            if (extPaused > 0L && System.currentTimeMillis() - extPaused < 24 * 3600_000L &&
                                sleepWin != null && sleepWin.fellAsleepAt in (extPaused - 4 * 3600_000L)..(extPaused + 15 * 60_000L)) {
                                val missedMin = ((extPaused - sleepWin.fellAsleepAt) / 60_000L).coerceAtLeast(0L)
                                Text(
                                    "Внешний плеер поставлен на паузу в ${timeFmt.format(Date(extPaused))} " +
                                        "(сон по часам в ${timeFmt.format(Date(sleepWin.fellAsleepAt))}" +
                                        (if (missedMin >= 2L) " — отмотайте примерно на $missedMin мин назад)." else ")."),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }

                            recovery?.let { rec ->
                                HorizontalDivider()
                                Text(
                                    "Найдено место сна (${rec.sourceLabel}): уснули около ${timeFmt.format(Date(rec.fellAsleepAt))}, " +
                                        "точка возврата ${timeFmt.format(Date(rec.targetAt))}" +
                                        (if (rec.entry.sectionTitle.isNotBlank()) " · ${rec.entry.sectionTitle}" else ""),
                                    style = MaterialTheme.typography.bodySmall
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = {
                                        val pos = SmartMatcher.Position(rec.entry.key, rec.currentParagraph, System.currentTimeMillis())
                                        ReadingControls.pause(this@SleepTimerActivity)
                                        SmartRecap.start(this@SleepTimerActivity, SmartRecap.Kind.MISSED, pos, rec.entry.paragraph)
                                        SmartRecapService.follow(this@SleepTimerActivity, true)
                                        SleepJournal.acknowledge(this@SleepTimerActivity, rec.fellAsleepAt)
                                        startActivity(Intent(this@SleepTimerActivity, QuickReadActivity::class.java))
                                    }) { Text("Что пропустил") }
                                    OutlinedButton(onClick = {
                                        val pos = SmartMatcher.Position(rec.entry.key, rec.entry.paragraph, System.currentTimeMillis())
                                        ReadingControls.pause(this@SleepTimerActivity)
                                        SmartRecap.start(this@SleepTimerActivity, SmartRecap.Kind.BEFORE_SLEEP, pos)
                                        SmartRecapService.follow(this@SleepTimerActivity, true)
                                        SleepJournal.acknowledge(this@SleepTimerActivity, rec.fellAsleepAt)
                                        startActivity(Intent(this@SleepTimerActivity, QuickReadActivity::class.java))
                                    }) { Text("Перед сном") }
                                }
                            }
                        }
                    }
                }
            }
        } }
    }
}
