package com.brahmadeo.supertonic.tts.cards

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.brahmadeo.supertonic.tts.books.BookVoiceCatalog
import com.brahmadeo.supertonic.tts.books.BookVoiceRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Голос открытки: автоматически по языку текста, голоса Fish Audio этого языка или русские голоса Skaz. Ключ «» — автоматически. */
@Composable
internal fun VoiceDialog(language: String, chosen: String, onDismiss: () -> Unit, playing: String, listen: (String) -> Unit, onPick: (String, String) -> Unit) {
    val ctx = LocalContext.current
    var fish by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var skaz by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var note by remember { mutableStateOf("Загружаю список…") }
    var search by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        if (language == "ru") skaz = withContext(Dispatchers.IO) {
            runCatching { BookVoiceCatalog.voices(ctx, BookVoiceRef.models.keys.toList()).map { it to BookVoiceCatalog.label(ctx, it) } }.getOrDefault(emptyList()) }
        note = if (!FishAudio.ready(ctx)) "" else runCatching { withContext(Dispatchers.IO) { FishAudio.voices(ctx, FishAudio.key(ctx), language) } }
            .fold({ v -> fish = v.sortedBy { it.flat }.map { it.key to "Fish Audio · ${it.about}" }; "" }, { (it as? FishAudio.Problem)?.message ?: "Нет связи с Fish Audio" })
    }
    val all = (listOf("" to AUTO) + fish + skaz).filter { search.isBlank() || it.second.contains(search.trim(), true) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Голос") }, confirmButton = { TextButton(onDismiss) { Text("Закрыть") } }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Язык текста: ${CardLanguage.names[language] ?: language}", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), label = { Text("Найти") }, singleLine = true)
            if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall)
            LazyColumn(Modifier.heightIn(max = 380.dp)) { items(all, key = { it.first }) { (key, title) ->
                Row(Modifier.fillMaxWidth().clickable { onPick(key, title) }.padding(vertical = 4.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    RadioButton(key == chosen, { onPick(key, title) }); Text(title, Modifier.weight(1f).padding(start = 8.dp))
                    if (key.isNotEmpty()) TextButton({ listen(key) }) { Text(if (playing == key) "Стоп" else "Проба") }
                }
            } }
        }
    })
}

internal const val AUTO = "Автоматически, по языку текста"
