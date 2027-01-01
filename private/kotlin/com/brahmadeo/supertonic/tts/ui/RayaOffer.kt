package com.brahmadeo.supertonic.tts.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.brahmadeo.supertonic.tts.readers.RayaInstaller
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private const val ABOUT = "«Рая» выполняет просьбы голосом: «почитай книгу …», «продолжи книгу», «давай обсудим книгу». " +
    "Книги открывает KOReader с плагином «Аудиокнига», читает их Skaz. Ещё она отвечает на вопросы и рассказывает детям сказки."

/** [install]: отдать проверенный APK установщику Android; [done]: закрыть окно. */
@Composable
fun RayaOffer(install: (File) -> Unit, done: () -> Unit) {
    val state = rememberRayaDownload(install, done)
    AlertDialog(
        onDismissRequest = { if (!state.busy) done() },
        title = { Text("У Skaz появился голосовой помощник") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(ABOUT)
            Text("Это отдельное бесплатное приложение, около 140 МБ. Установить его можно и позже: меню → «Сторонние читалки».", style = MaterialTheme.typography.bodySmall)
            state.Progress()
        } },
        confirmButton = { TextButton(enabled = !state.busy, onClick = state.start) { Text("Установить «Раю»") } },
        dismissButton = { TextButton(onClick = done) { Text(if (state.busy) "Отмена" else "Не сейчас") } },
    )
}

/** Постоянный пункт в «Сторонних читалках»; у кого «Рая» есть, видит только, что она установлена. */
@Composable
fun RayaSettings(install: (File) -> Unit) {
    val context = LocalContext.current
    val here = RayaInstaller.installed(context)
    if (!here && !RayaInstaller.possible(context)) return
    val state = rememberRayaDownload(install) {}
    Text("Голосовой помощник «Рая»", style = MaterialTheme.typography.titleMedium)
    Text(ABOUT, style = MaterialTheme.typography.bodySmall)
    if (here) Text("Установлена. Включите в ней «Настройки» → «Книги» → «Книги голосом».", style = MaterialTheme.typography.bodySmall)
    else Button(enabled = !state.busy, onClick = state.start) { Text("Установить «Раю», около 140 МБ") }
    state.Progress()
    HorizontalDivider()
}

private class RayaDownload(val busy: Boolean, val percent: Int, val trouble: String, val start: () -> Unit) {
    @Composable
    fun Progress() {
        if (busy) { LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth()); Text("Скачано $percent %", style = MaterialTheme.typography.bodySmall) }
        if (trouble.isNotEmpty()) Text(trouble, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

/** Окно закрыли, и скачивание прекращается. */
@Composable
private fun rememberRayaDownload(install: (File) -> Unit, done: () -> Unit): RayaDownload {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var percent by remember { mutableIntStateOf(0) }
    var trouble by remember { mutableStateOf("") }
    return RayaDownload(busy, percent, trouble) {
        busy = true; percent = 0; trouble = ""
        scope.launch {
            try {
                val apk = withContext(Dispatchers.IO) { RayaInstaller.download(context) { ensureActive(); percent = it } }
                install(apk)
                done()
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { trouble = "Не получилось скачать: ${e.message ?: e.javaClass.simpleName}" } finally { busy = false }
        }
    }
}
