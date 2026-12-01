package com.brahmadeo.supertonic.tts.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Dialog
import com.brahmadeo.supertonic.tts.books.*

/** Virtualized library: filters are independent of selection, and a star never selects a voice. */
@Composable fun VoiceBrowser(title: String, selected: String, options: List<String>,
    label: (String) -> String, voiceKey: (String) -> String = { it },
    listen: ((String) -> Unit)? = null, activePreview: String? = null,
    remove: ((String) -> Unit)? = null, dismiss: () -> Unit, choose: (String) -> Unit) {
    val ctx = LocalContext.current
    var query by remember { mutableStateOf("") }; var sex by remember { mutableStateOf("") }
    var age by remember { mutableStateOf("") }; var onlyStars by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val favorites = remember(options, revision) { options.filter { VoiceFavorites.contains(ctx, voiceKey(it)) }.toSet() }
    val filtered = options.filter { v ->
        val key = voiceKey(v)
        (!onlyStars || v in favorites) && (sex.isEmpty() || VoiceGenderSettings.gender(ctx, key) == sex) &&
            (age.isEmpty() || VoiceAge.age(key) == age) && (query.isBlank() || label(v).contains(query, true) || key.contains(query, true))
    }.sortedWith(compareBy<String>({ it !in favorites }, { label(it) }))
    Dialog(onDismissRequest = dismiss) {
        Surface(shape = MaterialTheme.shapes.large) {
            Column(Modifier.fillMaxWidth().heightIn(max = 650.dp).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                OutlinedTextField(query, { query = it }, label = { Text("Поиск по имени или тембру") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(onlyStars, { onlyStars = !onlyStars }, label = { Text("★ Избранные") })
                    for ((id, text) in listOf("" to "Все", "m" to "Мужские", "f" to "Женские"))
                        FilterChip(sex == id, { sex = id }, label = { Text(text) })
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((id, text) in listOf("" to "Все возрасты") + VoiceAge.labels.filterKeys { it != "?" }.toList() + listOf("narrator" to "Авторы"))
                        FilterChip(age == id, { age = id }, label = { Text(text) })
                }
                Text("Найдено: ${filtered.size}. ★ — приоритет при новом распределении голосов.", style = MaterialTheme.typography.bodySmall)
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    items(filtered, key = { it }) { voice ->
                        Column(Modifier.fillMaxWidth().background(if (voice == selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface).padding(6.dp)) {
                            Row {
                                Text(label(voice), Modifier.weight(1f).clickable { choose(voice) }.padding(8.dp))
                                TextButton(onClick = { VoiceFavorites.toggle(ctx, voiceKey(voice)); revision++ }) {
                                    Text(if (voice in favorites) "★" else "☆")
                                }
                            }
                            Row {
                                TextButton(onClick = { choose(voice) }) { Text("Выбрать") }
                                if (listen != null) TextButton(onClick = { listen(voice) }) { Text(if (activePreview == voice) "Стоп" else "Прослушать") }
                                if (remove != null) TextButton(onClick = { remove(voice) }) { Text("Удалить") }
                            }
                        }
                    }
                }
                TextButton(onClick = dismiss, modifier = Modifier.fillMaxWidth()) { Text("Закрыть") }
            }
        }
    }
}
