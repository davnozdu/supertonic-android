package com.brahmadeo.supertonic.tts.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.brahmadeo.supertonic.tts.utils.AssetManager
import com.brahmadeo.supertonic.tts.utils.ModelContext
import com.brahmadeo.supertonic.tts.utils.ModelDownloadForeground
import com.brahmadeo.supertonic.tts.utils.SpeechPreparationCache
import com.brahmadeo.supertonic.tts.pocket.PocketVoices
import com.brahmadeo.supertonic.tts.pocket.PocketExtraVoices
import com.brahmadeo.supertonic.tts.tera.TeraVoiceLibrary
import kotlinx.coroutines.*

/** A pack belongs to its model. The voice selector lists installed voices only. */
@Composable fun VoicePackDownload(model:String,revision:Int=0,onChanged:()->Unit) {
    val app=LocalContext.current
    val context=remember(app,model) { ModelContext(app,model) }
    if(model !in com.brahmadeo.supertonic.tts.books.BookVoiceRef.models) return
    fun ready()=when(model) {
        AssetManager.POCKET_MODEL -> PocketVoices.ready(context) && PocketExtraVoices.assets(context).all { PocketExtraVoices.ready(context,it.name) }
        AssetManager.TERA_MODEL -> TeraVoiceLibrary.missing(context).isEmpty()
        else -> AssetManager.isReady(context)
    }
    var complete by remember(model,revision) { mutableStateOf(ready()) }
    var busy by remember(model) { mutableStateOf(false) }
    var status by remember(model) { mutableStateOf("") }
    var local by remember(model) { mutableStateOf(com.brahmadeo.supertonic.tts.pocket.PocketLocalVoices.all(app).size) }
    var packed by remember(model) { mutableStateOf(if (model == AssetManager.POCKET_MODEL) com.brahmadeo.supertonic.tts.pocket.PocketVoicePacks.installed(app).size else 0) }
    var askRemove by remember(model) { mutableStateOf(false) }
    val scope=rememberCoroutineScope()
    val packPicker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        if (busy) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            try {
                val res = com.brahmadeo.supertonic.tts.pocket.PocketLocalVoices.importPack(app,
                    open = { app.contentResolver.openInputStream(uri) ?: error("Файл недоступен") }) { s, p ->
                    status = "$s · ${(p * 100).toInt()} %"
                }
                local = com.brahmadeo.supertonic.tts.pocket.PocketLocalVoices.all(app).size
                packed = com.brahmadeo.supertonic.tts.pocket.PocketVoicePacks.installed(app).size
                complete = ready(); onChanged()
                status = "Импортировано ${res.installed} голосов" +
                    (if (res.rejected > 0) ", пропущено ${res.rejected} (нет в индексе или повреждены)" else "") +
                    (if (res.kept > 0) "; всего в личном паке $local" else "")
            } catch (t: kotlinx.coroutines.CancellationException) { throw t }
              catch (t: Exception) { status = "Не удалось импортировать: ${t.message}" }
            finally { busy = false }
        }
    }
    Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
        OutlinedButton(enabled=!busy && !complete,modifier=Modifier.fillMaxWidth(),onClick={
            busy=true
            scope.launch {
                try {
                    ModelDownloadForeground.run(context) {
                        fun progress(s:String,p:Float) { status="$s · ${(p*100).toInt()} %" }
                        when(model) {
                            AssetManager.POCKET_MODEL -> {
                                PocketVoices.download(context) { s,p -> progress(s,p*.5f) }
                                val voices=PocketExtraVoices.assets(context)
                                voices.forEachIndexed { i,v -> PocketExtraVoices.ensure(context,v.name) { s,p -> progress(s,.5f+.5f*(i+p)/voices.size) } }
                            }
                            AssetManager.TERA_MODEL -> TeraVoiceLibrary.download(context,::progress)
                            else -> AssetManager.download(context,::progress)
                        }
                    }
                    complete=ready();status="Пак голосов скачан";SpeechPreparationCache.clear();onChanged()
                } catch(t:CancellationException) { throw t }
                  catch(t:Exception) { status="Не удалось скачать: ${t.message}" }
                  finally { busy=false }
            }
        }) { Text("Скачать пак голосов") }
        if (model == AssetManager.POCKET_MODEL) {
            OutlinedButton(enabled=!busy,modifier=Modifier.fillMaxWidth(),onClick={
                packPicker.launch(arrayOf("application/zip","application/octet-stream","*/*"))
            }) { Text(if (local > 0) "Импортировать пак из ZIP · в личном паке $local" else "Импортировать пак голосов из ZIP") }
            Text("Личный пак (например, записи реальных чтецов) остаётся на телефоне: файлы лежат в папке голосов, " +
                "в интернет ничего не уходит. Имя, пол и возраст из индекса пака видны в выборе голоса и участвуют в расстановке ролей.",
                style=MaterialTheme.typography.bodySmall)
            OutlinedButton(enabled=!busy && packed > 0, modifier = Modifier.fillMaxWidth(), onClick = { askRemove = true }) {
                Text("Удалить все паки голосов · $packed")
            }
            if (askRemove) AlertDialog(
                onDismissRequest = { askRemove = false },
                title = { Text("Удалить все паки голосов?") },
                text = { Text("С телефона удалятся все дополнительные голоса Shtorm: синтетический русский пак, " +
                    "дополнительные MP3 и импортированные записи ($packed голосов). Веса модели, базовые голоса и книги " +
                    "останутся — потом можно импортировать только нужные голоса.") },
                confirmButton = { TextButton(onClick = {
                    askRemove = false
                    val n = com.brahmadeo.supertonic.tts.pocket.PocketVoicePacks.removeAll(app)
                    packed = 0; local = 0; complete = ready(); onChanged()
                    status = "Удалено голосов: $n"
                }) { Text("Удалить") } },
                dismissButton = { TextButton(onClick = { askRemove = false }) { Text("Отмена") } }
            )
        }
        Text(if(status.isNotBlank()) status else if(complete) "Пак голосов этой модели уже установлен" else when(model) {
            AssetManager.POCKET_MODEL -> "Shtorm: 7 основных и 12 дополнительных голосов. Дополнительный MP3-пак — 1,16 МБ."
            AssetManager.TERA_MODEL -> "Дополнительные стили TeraTTS; голоса появятся в списке как «Tera+»."
            else -> "Голоса входят в пакет выбранной модели и скачиваются с её общими весами."
        },style=MaterialTheme.typography.bodySmall)
    }
}
