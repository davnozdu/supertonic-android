package com.brahmadeo.supertonic.tts.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.brahmadeo.supertonic.tts.kokoro.KokoroDownload
import com.brahmadeo.supertonic.tts.pocket.PocketDownload
import com.brahmadeo.supertonic.tts.silero.NativeSilero
import com.brahmadeo.supertonic.tts.silero.SileroDownload
import com.brahmadeo.supertonic.tts.tera.TeraQuality
import com.brahmadeo.supertonic.tts.utils.AssetManager
import kotlinx.coroutines.launch

/** The model's second package under the voice choice: Kokoro Q8 / full precision, Shtorm fast / slow, Tera
 * distilled / int8 / teacher ([TeraSamplerChoice]). The missing package downloads from here; switching clears the audio cache (pref listener). */
@Composable
fun ModelPackageChoice(model: String) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE) }
    if (model == AssetManager.SILERO_MODEL) {
        var requested by remember(prefs) { mutableStateOf(prefs.getBoolean(NativeSilero.KEY, false)) }
        val ready = SileroDownload.supported() && NativeSilero.file(SileroDownload.root(context)).length() > 0
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CEngineSwitch("Silero", ready, requested) {
                requested = it
                prefs.edit().putBoolean(NativeSilero.KEY, it).apply()
            }
            Text(
                if (ready) "C-движок экспериментальный. При сбое используется PyTorch."
                else "Файлы C-движка не установлены. Используется PyTorch.",
                style = MaterialTheme.typography.bodySmall
            )
        }
        return
    }
    val kokoro = model == AssetManager.KOKORO_MODEL
    val tera = model == AssetManager.TERA_MODEL
    if (!kokoro && !tera && model != AssetManager.POCKET_MODEL) return
    if (tera) { TeraSamplerChoice(); return }
    val key = if (kokoro) "kokoro_full_precision" else PocketDownload.SLOW_KEY
    val first = if (kokoro) "Компактный Q8" else "Живая (fast)"
    val second = if (kokoro) "Полная точность" else "Спокойная (slow)"
    var ready by remember(model) { mutableStateOf(if (kokoro) KokoroDownload.fullReady(context) else PocketDownload.slowReady(context)) }
    var enabled by remember(model) { mutableStateOf(prefs.getBoolean(key, kokoro)) }
    var busy by remember(model) { mutableStateOf(false) }
    var status by remember(model) { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DropdownSelector(
            label = if (kokoro) "Пакет Kokoro" else "Подача Shtorm",
            options = if (ready) listOf(first, second) else listOf(first),
            selectedOption = if (enabled && ready) second else first,
            onOptionSelected = { choice ->
                enabled = choice == second
                prefs.edit().putBoolean(key, enabled).apply()
            }
        )
        Text(
            if (kokoro) "Те же голоса. Q8 занимает меньше места; полная точность на ARM может считать быстрее, но требует больше памяти."
            else "Те же голоса. Живая: шире интонация, быстрые голоса могут «строчить». Спокойная: свободнее паузы, ровнее тон, глава звучит примерно на 7% дольше.",
            style = MaterialTheme.typography.bodySmall
        )
        if (!ready) OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
            busy = true
            scope.launch {
                try {
                    if (kokoro) KokoroDownload.downloadFull(context) { s, _ -> scope.launch { status = s } }
                    else PocketDownload.downloadSlow(context) { s, _ -> scope.launch { status = s } }
                    ready = true; enabled = true
                    prefs.edit().putBoolean(key, true).apply()
                    status = "$second установлена"
                } catch (t: Exception) { status = "Ошибка установки: ${t.message ?: t.javaClass.simpleName}" }
                finally { busy = false }
            }
        }) { Text(if (kokoro) "Скачать полную точность · 622 МБ" else "Скачать спокойную подачу · ${PocketDownload.slowSizeMb(context)} МБ") }
        if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodySmall)
        if (!kokoro) {
            androidx.compose.runtime.key(enabled) { ShtormInt8() }
            ShtormFastDecoder()
            ShtormEngineChoice()
            ShtormQuality()
        }
    }
}

/** The C decoder needs nothing downloaded: on by default, the switch is for comparing by ear. */
@Composable
private fun ShtormFastDecoder() {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE) }
    var on by remember { mutableStateOf(PocketDownload.fastDecoder(context)) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Быстрый декодер Shtorm", Modifier.weight(1f))
        Switch(checked = on, onCheckedChange = { on = it; prefs.edit().putBoolean(PocketDownload.FAST_DECODER, it).apply() })
    }
    Text("Меньше нагрузка на процессор и меньше памяти, скачивать ничего не нужно. Выключите, если услышите разницу.",
        style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun ShtormEngineChoice() {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE) }
    var slow by remember(prefs) { mutableStateOf(PocketDownload.slowEnabled(context)) }
    var int8 by remember(prefs) { mutableStateOf(PocketDownload.int8Enabled(context, slow)) }
    var requested by remember(prefs) { mutableStateOf(prefs.getBoolean(PocketDownload.C_KEY, false)) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
            if (changed == null || changed == PocketDownload.SLOW_KEY || changed == PocketDownload.INT8_KEY ||
                changed == PocketDownload.C_KEY) {
                slow = PocketDownload.slowEnabled(context)
                int8 = PocketDownload.int8Enabled(context, slow)
                requested = prefs.getBoolean(PocketDownload.C_KEY, false)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val ready = PocketDownload.cReady(context, slow, int8)
    CEngineSwitch("Shtorm", ready, requested) {
        prefs.edit().putBoolean(PocketDownload.C_KEY, it).apply()
    }
    val description = when {
        !ready -> "Для выбранной подачи и точности пока нет файлов C-движка. Используется ONNX Runtime."
        int8 -> "Точность 8 бит сохранится: она бережёт память. Меньше процессора и заряда с C-движком тратит «Полная точность»."
        else -> "C-движок FP16: самый экономный режим Shtorm по процессору. Сравните звучание с обычным режимом."
    }
    Text(description, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun CEngineSwitch(model: String, ready: Boolean, requested: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("C-движок $model · эксперимент", Modifier.weight(1f))
        Switch(checked = requested, enabled = ready || requested, onCheckedChange = onChange)
    }
}

/** Shtorm «Качество звука»: шагов потоковой головы на кадр — 1 (по умолчанию), 2 или 4 (форк TeraTTS 1.24). */
@Composable
private fun ShtormQuality() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE) }
    var steps by remember { mutableStateOf(com.brahmadeo.supertonic.tts.pocket.PocketEngine.steps(context)) }
    val names = linkedMapOf(1 to "Обычное · 1 шаг", 2 to "Высокое · 2 шага", 4 to "Наилучшее · 4 шага")
    DropdownSelector(label = "Качество звука Shtorm", options = names.values.toList(), selectedOption = names.getValue(steps),
        onOptionSelected = { choice -> steps = names.entries.first { it.value == choice }.key
            prefs.edit().putInt(com.brahmadeo.supertonic.tts.pocket.PocketEngine.STEPS, steps).apply() })
    Text("Сколько шагов нейросеть делает на каждый кусочек звука: больше — чище, но дольше и больше нагрузки на процессор " +
        "(по замерам форка TeraTTS 2 шага ≈ +10% времени, 4 ≈ +20%). Сравните на слух.", style = MaterialTheme.typography.bodySmall)
    var adaptive by remember { mutableStateOf(com.brahmadeo.supertonic.tts.pocket.PocketEngine.adaptive(context)) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text("Облегчать синтез, если не успевает", Modifier.weight(1f))
        androidx.compose.material3.Switch(checked = adaptive, onCheckedChange = { adaptive = it
            prefs.edit().putBoolean(com.brahmadeo.supertonic.tts.pocket.PocketEngine.ADAPTIVE, it).apply() })
    }
    Text("Для слабых телефонов: если синтез трижды подряд почти не успевает за чтением, качество временно снижается " +
        "(4 → 2 → 1 шаг) до перезапуска Skaz. Выбранное качество в настройках не меняется.", style = MaterialTheme.typography.bodySmall)
}

/** Shtorm «8 бит»: главный граф int8 (76 МБ вместо 302) — быстрее; на слух почти не отличается (форк TeraTTS 1.10). */
@Composable
private fun ShtormInt8() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE) }
    var ready by remember { mutableStateOf(PocketDownload.int8Ready(context)) }
    var on by remember { mutableStateOf(prefs.getBoolean(PocketDownload.INT8_KEY, false)) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val full = "Полная точность"; val compact = "8 бит · быстрее"
    if (ready) DropdownSelector(label = "Точность Shtorm", options = listOf(full, compact), selectedOption = if (on) compact else full,
        onOptionSelected = { on = it == compact; prefs.edit().putBoolean(PocketDownload.INT8_KEY, on).apply() })
    Text("8 бит — та же модель с весами в 8 битах: главный граф 76 МБ вместо 302, на телефоне считает быстрее (меньше " +
        "читает памяти на каждый кадр). Звук чуть отличается — сравните на слух.", style = MaterialTheme.typography.bodySmall)
    if (!ready) OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
        busy = true
        scope.launch {
            try {
                PocketDownload.downloadInt8(context) { s, _ -> scope.launch { status = s } }
                ready = true; on = true; prefs.edit().putBoolean(PocketDownload.INT8_KEY, true).apply()
                status = "Shtorm 8 бит установлена"
            } catch (t: Exception) { status = "Ошибка установки: ${t.message ?: t.javaClass.simpleName}" }
            finally { busy = false }
        }
    }) { Text("Скачать Shtorm 8 бит · ${PocketDownload.int8SizeMb(context)} МБ") }
    if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodySmall)
}

/** Tera: distilled (default), the compact int8 build of it, or the teacher. Each extra one downloads from here. */
@Composable
private fun TeraSamplerChoice() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE) }
    val fast = "Быстрая (distilled)"; val int8 = "Сжатая int8 · экономнее"; val teacher = "Teacher · качественнее"
    var teacherReady by remember { mutableStateOf(TeraQuality.ready(context)) }
    var int8Ready by remember { mutableStateOf(TeraQuality.int8Ready(context)) }
    fun current() = when (TeraQuality.selected(context)) { TeraQuality.TEACHER -> teacher; TeraQuality.INT8 -> int8; else -> fast }
    var chosen by remember { mutableStateOf(current()) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    fun choose(choice: String) {
        prefs.edit().putBoolean("tera_teacher", choice == teacher).putBoolean("tera_int8", choice == int8).apply()
        chosen = choice
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DropdownSelector(
            label = "Синтез Tera",
            options = listOfNotNull(fast, int8.takeIf { int8Ready }, teacher.takeIf { teacherReady }),
            selectedOption = chosen,
            onOptionSelected = { choose(it) }
        )
        if (chosen == int8 && int8Ready) {
            var steps by remember { mutableStateOf(TeraQuality.steps(context)) }
            val eight = "8 шагов · как задумано"; val six = "6 шагов · на ~20% меньше нагрузки"
            DropdownSelector(
                label = "Шаги синтеза",
                options = listOf(eight, six),
                selectedOption = if (steps == 6) six else eight,
                onOptionSelected = { steps = if (it == six) 6 else 8; prefs.edit().putInt(TeraQuality.STEPS, steps).apply() }
            )
        }
        Text("Те же голоса. Быстрая — по умолчанию. Сжатая int8 — та же быстрая модель в 8 битах: 65 МБ, примерно в 3 раза меньше " +
            "нагрузки на процессор, звук чуть отличается — сравните на слух; у неё можно выбрать 6 шагов вместо 8: ещё примерно на 20% меньше нагрузки, разборчивость та же, оттенки звучания другие. Teacher — полный синтез: чище и естественнее, но считает " +
            "в 2–3 раза дольше и сильнее грузит процессор.", style = MaterialTheme.typography.bodySmall)
        fun download(what: String) {
            busy = true
            scope.launch {
                try {
                    if (what == int8) { TeraQuality.downloadInt8(context) { p -> scope.launch { status = "Скачивание Tera int8: $p %" } }; int8Ready = true }
                    else { TeraQuality.download(context) { p -> scope.launch { status = "Скачивание Tera teacher: $p %" } }; teacherReady = true }
                    choose(what)
                    status = "$what установлена"
                } catch (t: Exception) { status = "Ошибка установки: ${t.message ?: t.javaClass.simpleName}" }
                finally { busy = false }
            }
        }
        if (!int8Ready) OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { download(int8) }) { Text("Скачать Tera int8 · 65 МБ") }
        if (!teacherReady) OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { download(teacher) }) { Text("Скачать Tera teacher · 257 МБ") }
        if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodySmall)
    }
}
