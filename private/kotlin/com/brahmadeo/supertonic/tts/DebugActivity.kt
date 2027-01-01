package com.brahmadeo.supertonic.tts

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.brahmadeo.supertonic.tts.ui.theme.SupertonicTheme
import com.brahmadeo.supertonic.tts.utils.DebugLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** «Отладка»: a switch that records the app's log, a button that packs it into an archive for the developer. */
class DebugActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { SupertonicTheme {
            val scope = rememberCoroutineScope()
            var on by remember { mutableStateOf(DebugLog.enabled(this)) }
            var stats by remember { mutableStateOf<DebugLog.Stats?>(null) }
            var archive by remember { mutableStateOf<File?>(null) }
            var busy by remember { mutableStateOf(false) }
            var note by remember { mutableStateOf("") }
            suspend fun read() = withContext(Dispatchers.IO) { runCatching { DebugLog.stats(this@DebugActivity) }.getOrNull() }
            fun refresh() { scope.launch { stats = read() } }
            // While the log is written, the size and the error count follow it.
            LaunchedEffect(on) { do { stats = read(); delay(10_000) } while (on) }
            val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
                val file = archive
                if (uri != null && file != null) scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        runCatching { contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } } != null }
                            .getOrDefault(false)
                    }
                    note = if (ok) "Архив сохранён." else "Не удалось сохранить архив."
                }
            }
            Scaffold(topBar = { TopAppBar(title = { Text("Отладка") }, navigationIcon = {
                TextButton(onClick = { finish() }) { Text("Назад") }
            }) }) { padding ->
                Column(Modifier.padding(padding).padding(20.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Записывать журнал работы", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        Switch(checked = on, onCheckedChange = {
                            DebugLog.setEnabled(this@DebugActivity, it)
                            on = DebugLog.enabled(this@DebugActivity)
                        })
                    }
                    Text(if (on) "Журнал записывается. Повторите действие, на котором была ошибка, затем создайте архив."
                        else "Включите запись, если что-то работает не так: приложение начнёт подробно записывать, что оно делает.",
                        style = MaterialTheme.typography.bodyMedium)
                    stats?.let { s ->
                        val size = if (s.bytes < 1024) "${s.bytes} Б" else "${s.bytes / 1024} КБ"
                        Text("Записано: $size · ошибок: ${s.errors}" + if (s.crashes > 0) " · сбоев: ${s.crashes}" else "",
                            style = MaterialTheme.typography.bodySmall)
                        if (s.errors > 0 || s.crashes > 0) Text(
                            "В журнале есть ошибки. Создайте архив и отправьте его разработчику.",
                            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    }
                    Button(enabled = !busy && (stats?.bytes ?: 0L) > 0L, onClick = {
                        busy = true
                        note = ""
                        scope.launch {
                            val made = withContext(Dispatchers.IO) { runCatching { DebugLog.archive(this@DebugActivity) } }
                            busy = false
                            made.onSuccess { archive = it; note = "Архив готов: ${it.name}" }
                                .onFailure { note = "Не удалось создать архив: ${it.javaClass.simpleName}" }
                        }
                    }) { Text(if (busy) "Создаю архив…" else "Создать архив из логов") }
                    archive?.let { file ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { share(file) }) { Text("Отправить") }
                            OutlinedButton(onClick = { saver.launch(file.name) }) { Text("Сохранить в файл") }
                        }
                    }
                    if (note.isNotBlank()) Text(note, style = MaterialTheme.typography.bodySmall)
                    HorizontalDivider()
                    Text("Как передать журнал разработчику", style = MaterialTheme.typography.titleSmall)
                    Text("1. Включите запись и повторите действие, на котором была ошибка.\n" +
                        "2. Нажмите «Создать архив из логов».\n" +
                        "3. Отправьте этот архив разработчику: кнопкой «Отправить» (почта, мессенджер) или сохраните файл " +
                        "и приложите его к сообщению. Опишите, что вы делали и что пошло не так.\n" +
                        "4. Выключите запись, когда архив отправлен: подробный журнал немного расходует батарею.",
                        style = MaterialTheme.typography.bodyMedium)
                    Text("Ключи API, токены и адреса почты из журнала удаляются. В нём могут остаться названия книг, " +
                        "мест и звуков, модель телефона и версия Android.", style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = {
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(DebugLog.PROJECT_URL))) }
                    }) { Text("Проект на GitHub: github.com/davnozdu/supertonic-android") }
                    OutlinedButton(enabled = (stats?.bytes ?: 0L) > 0L, onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) { DebugLog.clear(this@DebugActivity) }
                            archive = null
                            note = "Журнал очищен."
                            refresh()
                        }
                    }) { Text("Очистить журнал") }
                }
            }
        } }
    }

    private fun share(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        runCatching {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Журнал Skaz для разработчика")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, "Отправить архив"))
        }
    }
}
