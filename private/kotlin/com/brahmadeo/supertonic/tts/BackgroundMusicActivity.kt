package com.brahmadeo.supertonic.tts

import android.os.Bundle
import android.util.Log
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.brahmadeo.supertonic.tts.ambience.AmbienceModel
import com.brahmadeo.supertonic.tts.ambience.AmbienceSettings
import com.brahmadeo.supertonic.tts.ambience.AmbienceSettings.musicOn
import com.brahmadeo.supertonic.tts.music.BackgroundMusic
import com.brahmadeo.supertonic.tts.music.GeneratedMusic
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import com.brahmadeo.supertonic.tts.music.MusicFiles
import com.brahmadeo.supertonic.tts.music.MusicCatalog
import com.brahmadeo.supertonic.tts.ui.theme.SupertonicTheme
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class BackgroundMusicActivity : ComponentActivity() {
    /** Generation runs for minutes with the screen off: on aggressive firmwares (OnePlus and others) an app that is
     * not exempt from battery restrictions is frozen or loses the network once the screen goes off. Ask once with
     * the system dialog, from inside the app, so any phone can grant it. */
    private fun allowBackground() {
        val power = getSystemService(android.os.PowerManager::class.java)
        if (power?.isIgnoringBatteryOptimizations(packageName) != false) return
        runCatching {
            startActivity(android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                android.net.Uri.parse("package:$packageName")))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        BackgroundMusic.initialize(this)
        setContent {
            SupertonicTheme {
                val prefs=remember { getSharedPreferences("SupertonicPrefs",MODE_PRIVATE) }
                val catalog=remember { MusicCatalog.tracks(this) }
                var installed by remember { mutableStateOf(catalog.filter { MusicCatalog.ready(this,it)!=null }.map { it.id }.toSet()) }
                var enabled by remember { mutableStateOf(prefs.getBoolean("background_music_enabled",false)) }
                var selected by remember { mutableStateOf(MusicCatalog.ensureDefault(this)) }
                var customName by remember { mutableStateOf(if(MusicFiles.custom(this)!=null) prefs.getString("background_music_name","Свой MP3").orEmpty() else "") }
                var volume by remember { mutableIntStateOf(prefs.getInt("background_music_volume",BackgroundMusic.DEFAULT_VOLUME).coerceIn(0,100)) }
                var ambience by remember { mutableStateOf(AmbienceSettings.enabled(prefs)) }
                var ambienceVolume by remember { mutableIntStateOf(AmbienceSettings.volume(prefs)) }
                var ambienceReady by remember { mutableStateOf(AmbienceModel.ready(this)) }
                var ambienceNpu by remember { mutableStateOf(prefs.getBoolean(AmbienceModel.NPU_KEY,false)) }
                var npuNight by remember { mutableStateOf(AmbienceSettings.npuNight(prefs)) }
                var ambienceTame by remember { mutableStateOf(AmbienceSettings.tame(prefs)) }
                var breathe by remember { mutableStateOf(AmbienceSettings.breathe(prefs)) }
                var events by remember { mutableStateOf(AmbienceSettings.events(prefs)) }
                var humanReactions by remember { mutableStateOf(AmbienceSettings.humanReactions(prefs)) }
                var variation by remember { mutableStateOf(prefs.getBoolean(AmbienceSettings.VARIATION, true)) }
                var eventGap by remember { mutableIntStateOf(AmbienceSettings.eventGap(prefs)) }
                var mixEvents by remember { mutableStateOf(AmbienceSettings.mix(prefs)) }
                var eventsVolume by remember { mutableIntStateOf(AmbienceSettings.eventsVolume(prefs)) }
                var eventSeconds by remember { mutableFloatStateOf(AmbienceSettings.eventSeconds(prefs)) }
                var eventsMedium by remember { mutableStateOf(AmbienceSettings.eventsMedium(prefs)) }
                var npuShort by remember { mutableStateOf(AmbienceSettings.npuShort(prefs)) }
                var freeMemory by remember { mutableStateOf(com.brahmadeo.supertonic.tts.utils.MemoryRelief.enabled(this@BackgroundMusicActivity)) }
                var reliefWay by remember { mutableStateOf(com.brahmadeo.supertonic.tts.utils.MemoryRelief.way()) }
                var shizukuAsk by remember { mutableStateOf(com.brahmadeo.supertonic.tts.utils.MemoryRelief.shizukuNeedsPermission()) }
                var eventLead by remember { mutableIntStateOf(AmbienceSettings.eventLead(prefs)) }
                var eventsDensity by remember { mutableIntStateOf(prefs.getInt(com.brahmadeo.supertonic.tts.books.prepare.SceneMarking.EVENTS_DENSITY,
                    com.brahmadeo.supertonic.tts.books.prepare.SceneMarking.DEFAULT_DENSITY)) }
                var moodMusic by remember { mutableStateOf(AmbienceSettings.moodMusic(prefs)) }
                var tension by remember { mutableStateOf(AmbienceSettings.tension(prefs)) }
                var moodByChapter by remember { mutableStateOf(AmbienceSettings.moodByChapter(prefs)) }
                var moodHold by remember { mutableIntStateOf(AmbienceSettings.moodHold(prefs)) }
                var room by remember { mutableStateOf(prefs.getBoolean(com.brahmadeo.supertonic.tts.ambience.VoiceRoom.KEY,false)) }
                var roomStrength by remember { mutableIntStateOf(prefs.getInt(com.brahmadeo.supertonic.tts.ambience.VoiceRoom.STRENGTH,100).coerceIn(0,200)) }
                var chapters by remember { mutableStateOf(AmbienceSettings.chapters(prefs)) }
                var ambienceVariants by remember { mutableIntStateOf(AmbienceSettings.variants(prefs)) }
                var busy by remember { mutableStateOf(false) }
                var generated by remember { mutableStateOf(GeneratedMusic.list(this)) }
                var musicText by remember { mutableStateOf("") }
                var musicSeconds by remember { mutableIntStateOf(60) }
                var enhance by remember { mutableStateOf(com.brahmadeo.supertonic.tts.ambience.MusicEnhance.enabled(this)) }
                var musicModel by remember { mutableStateOf(AmbienceModel.music(this).id) }
                var largeDecoder by remember { mutableStateOf(AmbienceModel.largeDecoderWanted(this)) }
                val creating by com.brahmadeo.supertonic.tts.ambience.AmbienceGeneration.state.collectAsState()
                LaunchedEffect(creating.running) { if (!creating.running) generated = GeneratedMusic.list(this@BackgroundMusicActivity) }
                /** Long press on a track: «Удалить?» (title, action). */
                var toDelete by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
                var message by remember { mutableStateOf("") }
                val error by BackgroundMusic.status.collectAsState()
                val scope=rememberCoroutineScope()
                /** «▶» a made track: plays it once in this screen (stopped by «■», another track, or leaving). */
                var previewId by remember { mutableStateOf<String?>(null) }
                val preview = remember { arrayOfNulls<android.media.MediaPlayer>(1) }
                fun stopPreview() { preview[0]?.let { runCatching { it.stop() }; it.release() }; preview[0] = null; previewId = null }
                fun playPreview(t: GeneratedMusic.Track) {
                    stopPreview()
                    preview[0] = runCatching { android.media.MediaPlayer().apply {
                        setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build())
                        setDataSource(t.file.path); setOnCompletionListener { stopPreview() }; prepare(); start()
                    } }.onFailure { message = "Не удалось воспроизвести трек" }.getOrNull()
                    if (preview[0] != null) previewId = t.id
                }
                DisposableEffect(Unit) {
                    val stopOnLeave = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_STOP) stopPreview() }
                    lifecycle.addObserver(stopOnLeave)
                    onDispose { lifecycle.removeObserver(stopOnLeave); stopPreview() }
                }
                /** «Скачать» a made track: copied as .m4a to where the user picks (Downloads, Music…). */
                var toSave by remember { mutableStateOf<GeneratedMusic.Track?>(null) }
                val saver=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/mp4")) { uri ->
                    val track=toSave; toSave=null
                    if(uri!=null && track!=null) scope.launch {
                        message=try {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                contentResolver.openOutputStream(uri,"w")?.use { out -> track.file.inputStream().use { it.copyTo(out) } } ?: error("не удалось записать")
                            }
                            "Трек «${track.title}» сохранён"
                        } catch(t: Exception) { "Не удалось сохранить трек: ${t.message.orEmpty()}" }
                    }
                }
                val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if(uri!=null) {
                        busy=true; message="Загрузка MP3…"
                        scope.launch {
                            try {
                                customName=MusicFiles.import(this@BackgroundMusicActivity,uri)
                                selected="custom"; enabled=true; message="MP3 добавлен"
                            } catch(t: Exception) { message="Не удалось загрузить MP3: ${t.message.orEmpty()}" }
                            finally { busy=false }
                        }
                    }
                }
                fun select(track: String) {
                    selected=track; enabled=true
                    prefs.edit().putString("background_music_track",track).musicOn().apply()
                }
                toDelete?.let { (title, action) ->
                    AlertDialog(onDismissRequest = { toDelete = null }, title = { Text("Удалить трек?") }, text = { Text("«$title» будет удалён с телефона.") },
                        confirmButton = { TextButton(onClick = { toDelete = null; action() }) { Text("Удалить") } },
                        dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Отмена") } })
                }
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
                        verticalArrangement=Arrangement.spacedBy(14.dp)) {
                        Text("Фоновая музыка",style=MaterialTheme.typography.headlineMedium)
                        Text("Выбранный трек играет по кругу во время чтения. Пауза останавливает речь и музыку; продолжение сохраняет место в треке.")
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                            Text("Включить музыку",Modifier.weight(1f))
                            Switch(checked=enabled && selected.isNotEmpty(),enabled=!busy && selected.isNotEmpty(),onCheckedChange={
                                enabled=it
                                if(it) prefs.edit().musicOn().apply() else prefs.edit().putBoolean("background_music_enabled",false).apply()
                            })
                        }
                        Text("Громкость фона (музыка и звуки мест): $volume %",style=MaterialTheme.typography.titleMedium)
                        Slider(value=volume.toFloat(),onValueChange={ volume=it.roundToInt(); BackgroundMusic.volumePreview(volume) },
                            onValueChangeFinished={ prefs.edit().putInt("background_music_volume",volume).apply() },
                            valueRange=0f..100f,steps=99)
                        Text("Один ползунок на трек, музыку по настроению и фоновые звуки мест. 0 % — беззвучно. По умолчанию 10 %. Громкость речи не изменяется.",style=MaterialTheme.typography.bodySmall)
                        HorizontalDivider()
                        Text("Готовые треки",style=MaterialTheme.typography.titleLarge)
                        Button(enabled=!busy && installed.size<catalog.size,onClick={
                            busy=true
                            scope.launch {
                                try {
                                    MusicCatalog.download(this@BackgroundMusicActivity) { percent,title ->
                                        runOnUiThread { message="$title — $percent %" }
                                    }
                                    message="Музыка загружена. Выберите трек ниже."
                                } catch(t: Exception) { message="Не удалось скачать: ${t.message.orEmpty()}" }
                                finally {
                                    installed=catalog.filter { MusicCatalog.ready(this@BackgroundMusicActivity,it)!=null }.map { it.id }.toSet()
                                    selected=MusicCatalog.ensureDefault(this@BackgroundMusicActivity)
                                    busy=false
                                }
                            }
                        }) { Text(when { installed.size==catalog.size -> "Музыка скачана"; installed.isEmpty() -> "Скачать музыку"; else -> "Скачать новые композиции" }) }
                        Text("${catalog.size} ${compositions(catalog.size)}, около ${(catalog.sumOf { it.size } + 524288) / 1048576} МБ. После скачивания интернет не нужен.",style=MaterialTheme.typography.bodySmall)
                        Text("Долгое нажатие на трек — удалить его с телефона.",style=MaterialTheme.typography.bodySmall)
                        for(track in catalog) {
                            val available=track.id in installed
                            Row(Modifier.fillMaxWidth().pointerInput(track.id,available,busy) { detectTapGestures(
                                onTap = { if (!busy && available) select("ready:${track.id}") },
                                onLongPress = { if (!busy && available) toDelete = track.title to {
                                busy=true
                                scope.launch {
                                    try {
                                        MusicCatalog.remove(this@BackgroundMusicActivity,track)
                                        installed=installed-track.id
                                        selected=prefs.getString("background_music_track","").orEmpty()
                                        enabled=prefs.getBoolean("background_music_enabled",false)
                                        message="Композиция удалена с телефона"
                                    } catch(t: Exception) { message="Не удалось удалить: ${t.message.orEmpty()}" }
                                    finally { busy=false }
                                }
                                Unit } }) },horizontalArrangement=Arrangement.SpaceBetween) {
                                Text(track.title+if(available) "" else " (не скачано)",Modifier.weight(1f).padding(top=12.dp))
                                RadioButton(selected=selected=="ready:${track.id}",enabled=!busy && available,onClick={select("ready:${track.id}")})
                            }
                        }
                        HorizontalDivider()
                        Text("Свой трек",style=MaterialTheme.typography.titleLarge)
                        if(customName.isNotEmpty()) {
                            Row(Modifier.fillMaxWidth().pointerInput(customName,busy) { detectTapGestures(
                                onTap = { if (!busy) select("custom") },
                                onLongPress = { if (!busy) toDelete = customName to {
                                    busy=true
                                    scope.launch {
                                        try {
                                            MusicFiles.remove(this@BackgroundMusicActivity)
                                            customName=""
                                            if(selected=="custom") { selected=""; enabled=false }
                                            message="Свой MP3 удалён"
                                        } catch(t: Exception) { message="Не удалось удалить: ${t.message.orEmpty()}" }
                                        finally { busy=false }
                                    }
                                    Unit } }) },horizontalArrangement=Arrangement.SpaceBetween) {
                                Text(customName,Modifier.weight(1f).padding(top=12.dp))
                                RadioButton(selected=selected=="custom",enabled=!busy,onClick={select("custom")})
                            }
                        }
                        Button(enabled=!busy,onClick={picker.launch(arrayOf("audio/mpeg","audio/mp3"))}) {
                            Text(if(customName.isEmpty()) "Загрузить свой MP3" else "Заменить свой MP3")
                        }
                        HorizontalDivider()
                        Text("Своя музыка",style=MaterialTheme.typography.titleLarge)
                        Text("Музыка по вашему описанию, создаётся на телефоне — без подготовки книги. Модель понимает только английский: " +
                            "описание на русском переводится автоматически (облако, а без него — Gemma 4); для точности можно сразу писать " +
                            "по-английски. Готовый трек зацикливается без стыка и появляется в списке ниже; «Скачать» сохраняет его файлом .m4a на телефон.",style=MaterialTheme.typography.bodySmall)
                        Text("Модель хуже всего справляется со струнными (скрипка, виолончель): в высоких нотах возможны артефакты и " +
                            "«пластмассовый» звук. Лучше получаются фортепиано, гитара, духовые, эмбиент и шумовые подложки.",
                            style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)
                        for (g in generated) {
                            Row(Modifier.fillMaxWidth().pointerInput(g.id,busy) { detectTapGestures(
                                onTap = { if (!busy) select("gen:${g.id}") },
                                onLongPress = { if (!busy) toDelete = g.title to {
                                    if (previewId==g.id) stopPreview()
                                    GeneratedMusic.remove(this@BackgroundMusicActivity, g.id)
                                    generated = GeneratedMusic.list(this@BackgroundMusicActivity)
                                    if (selected == "gen:${g.id}") { selected = ""; enabled = false }
                                    message = "Трек удалён"
                                    Unit } }) },horizontalArrangement=Arrangement.SpaceBetween) {
                                Text("${g.title} · ${g.seconds} с",Modifier.weight(1f).padding(top=12.dp))
                                TextButton(onClick={ if (previewId==g.id) stopPreview() else playPreview(g) }) {
                                    Text(if (previewId==g.id) "■ Стоп" else "▶ Слушать") }
                                TextButton(enabled=!busy,onClick={
                                    toSave=g; saver.launch(g.title.replace(Regex("[\\\\/:*?\"<>|]"),"_").ifBlank { "Музыка" } + ".m4a") }) { Text("Скачать") }
                                RadioButton(selected=selected=="gen:${g.id}",enabled=!busy,onClick={select("gen:${g.id}")})
                            }
                        }
                        Text("Модель музыки",style=MaterialTheme.typography.titleMedium)
                        for (m in listOf(AmbienceModel.SMALL_MUSIC, AmbienceModel.MEDIUM_MUSIC)) {
                            Row(Modifier.fillMaxWidth(),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                                RadioButton(selected=musicModel==m.id,enabled=!creating.running,onClick={
                                    musicModel=m.id; prefs.edit().putString(AmbienceModel.MUSIC_MODEL_KEY,m.id).apply() })
                                Text("${m.title} · ${m.assets.sumOf { it.size }/1048576} МБ")
                            }
                        }
                        Text("Средняя (1,4 млрд параметров) звучит чище и естественнее, но создаёт музыку примерно в 2,5 раза дольше " +
                            "и требует до ~3,5 ГБ памяти при создании. Действует на новые треки и музыку по настроению; скачивается при первом создании.",
                            style=MaterialTheme.typography.bodySmall)
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                            Text("Большой декодер звука",Modifier.weight(1f))
                            Switch(checked=largeDecoder,enabled=!creating.running,onCheckedChange={ largeDecoder=it; prefs.edit().putBoolean(AmbienceModel.LARGE_DECODER_KEY,it).apply() })
                        }
                        Text("Точнее восстанавливает звук (немного больше верхов и деталей), +${AmbienceModel.LARGE_DECODER.sumOf { it.size }/1048576} МБ " +
                            "и примерно на треть дольше. Работает с обеими моделями.",style=MaterialTheme.typography.bodySmall)
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                            Text("Улучшать звук музыки",Modifier.weight(1f))
                            Switch(checked=enhance,onCheckedChange={ enhance=it; prefs.edit().putBoolean(com.brahmadeo.supertonic.tts.ambience.MusicEnhance.KEY,it).apply() })
                        }
                        Text("Модель музыки звучит глуховато («как через трубу»). Фильтр при создании достраивает верхние гармоники, " +
                            "чуть поднимает верха и расширяет стерео. Действует на новые треки и музыку по настроению.",style=MaterialTheme.typography.bodySmall)
                        OutlinedTextField(value=musicText,onValueChange={ musicText=it.take(300) },modifier=Modifier.fillMaxWidth(),
                            label={ Text("Описание музыки") },placeholder={ Text("Например: спокойное пианино и виолончель, дождливый вечер") },
                            enabled=!creating.running,minLines=2)
                        Row(Modifier.fillMaxWidth(),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                            for (sec in listOf(30, 60, 120)) {
                                RadioButton(selected=musicSeconds==sec,enabled=!creating.running,onClick={ musicSeconds=sec })
                                Text("$sec с",Modifier.padding(end=12.dp))
                            }
                        }
                        Text("30 с — быстрее всего (на NPU, если он включён), 60 и 120 с — на процессоре, до минуты. " +
                            "Первый раз скачивается выбранная модель музыки (${AmbienceModel.musicBytes(this@BackgroundMusicActivity)/1048576} МБ, с NPU — ещё графы для него).",style=MaterialTheme.typography.bodySmall)
                        if (creating.running && creating.book == null) {
                            Text(creating.place.ifEmpty { "Создание музыки" })
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            OutlinedButton(onClick=com.brahmadeo.supertonic.tts.ambience.AmbienceGeneration::stop) { Text("Остановить") }
                        } else Button(enabled=!busy && !creating.running && musicText.isNotBlank(),onClick={
                            allowBackground()
                            com.brahmadeo.supertonic.tts.ambience.AmbienceGeneration.startMusic(this@BackgroundMusicActivity, musicText, musicSeconds)
                        }) { Text("Создать музыку") }
                        if (!creating.running && creating.book == null && creating.message.isNotBlank()) Text(creating.message)
                        Text("Файл сохраняется в приложении и доступен без интернета.",style=MaterialTheme.typography.bodySmall)
                        HorizontalDivider()
                        Text("Фоновые звуки локаций · эксперимент",style=MaterialTheme.typography.titleLarge)
                        Text("Для книг, подготовленных в MyTTS с локациями: звук места действия по ходу чтения — поезд, кафе, улица, лес. " +
                            "Звуки создаются на телефоне один раз для каждой локации книги и хранятся в её файле. В сценах с локацией играет её звук, " +
                            "а там, где сцены нет (рассуждения автора, нераспознанные места), — фоновая музыка, если она включена. " +
                            "Одновременно они не звучат, переход плавный.",style=MaterialTheme.typography.bodySmall)
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                            Text("Включить фоновые звуки",Modifier.weight(1f))
                            Switch(checked=ambience,enabled=!busy,onCheckedChange={
                                ambience=it; AmbienceSettings.setAmbience(prefs,it)
                            })
                        }
                        Text("Громкость звуков мест — общий ползунок «Громкость фона» выше: он регулирует и музыку, и звуки мест.",
                            style=MaterialTheme.typography.bodySmall)
                        var crowd by remember { mutableStateOf(AmbienceSettings.crowd(prefs)) }
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                            Text("Гул голосов в сценах",Modifier.weight(1f))
                            Switch(checked=crowd,enabled=!busy,onCheckedChange={ crowd=it; prefs.edit().putBoolean(AmbienceSettings.CROWD,it).apply() })
                        }
                        Text("Гости, публика, посетители вокруг героев звучат в фоне места неразборчивым гулом. Действует при подготовке книги.",
                            style=MaterialTheme.typography.bodySmall)
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                            Text("Сглаживать резкие звуки",Modifier.weight(1f))
                            Switch(checked=ambienceTame,enabled=!busy,onCheckedChange={ ambienceTame=it; prefs.edit().putBoolean(AmbienceSettings.TAME,it).apply() })
                        }
                        Text("Гудки, смех, удары и другие акценты внутри звука локации не громче ровного фона больше чем на ~3 дБ и не " +
                            "перебивают голос. Звуки событий не сглаживаются — у них своя громкость. Действует сразу, звуки пересоздавать не нужно.",
                            style=MaterialTheme.typography.bodySmall)
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                            Text("Звуки событий",Modifier.weight(1f))
                            Switch(checked=events,enabled=!busy,onCheckedChange={ events=it; prefs.edit().putBoolean(AmbienceSettings.EVENTS,it).apply() })
                        }
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                            Text("Человеческие реакции",Modifier.weight(1f))
                            Switch(checked=humanReactions,enabled=!busy,onCheckedChange={ humanReactions=it
                                prefs.edit().putBoolean(AmbienceSettings.HUMAN_REACTIONS,it).apply() })
                        }
                        Text("Вздохи, смех, плач, крики, стоны, кашель и другие голосовые звуки событий. " +
                            "Действует сразу и в уже подготовленных книгах. Отдельный переключатель не меняет основной голос, " +
                            "звуки предметов и фон локаций.",style=MaterialTheme.typography.bodySmall)
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                            Text("Живые повторы (Спектакль)",Modifier.weight(1f))
                            Switch(checked=variation,enabled=!busy,onCheckedChange={ variation=it
                                prefs.edit().putBoolean(AmbienceSettings.VARIATION,it).apply() })
                        }
                        Text("В режиме «Спектакль» повтор одного и того же звука каждый раз немного другой: другой вариант записи, " +
                            "чуть другие темп, высота и громкость. Действует сразу, без новой подготовки книги.",
                            style=MaterialTheme.typography.bodySmall)
                        Text("Короткие звуки того, что происходит в тексте: хлопнула дверь, шаги, шелест бумаг, выстрел — в момент, " +
                            "когда голос до этого доходит. Один звук создаётся на вид действия (дверь, бумаги, вода, посуда) и звучит " +
                            "во всех местах книги, поэтому моментов много, а клипов немного. Нужна книга, подготовленная в этой " +
                            "версии или новее.", style=MaterialTheme.typography.bodySmall)
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                            Text("Накладывать звуки (не ждать окончания)",Modifier.weight(1f))
                            Switch(checked=mixEvents,enabled=!busy,onCheckedChange={
                                mixEvents=it; prefs.edit().putBoolean(AmbienceSettings.MIX,it).apply()
                            })
                        }
                        Text("Включено — следующий звук начинается, не дожидаясь конца предыдущего: в плотной сцене звучат " +
                            "до ${com.brahmadeo.supertonic.tts.ambience.EventMix.MAX_SHOTS} сразу. Выключено — строго по одному, и в тесных абзацах часть звуков пропускается. " +
                            "Действует сразу.", style=MaterialTheme.typography.bodySmall)
                        Text("Порог срабатывания: " + if (eventGap == 0) "без паузы" else "${"%.1f".format(eventGap / 1000f)} с",
                            style=MaterialTheme.typography.titleMedium)
                        Slider(value=eventGap.toFloat(),onValueChange={ eventGap=it.roundToInt() },
                            onValueChangeFinished={ prefs.edit().putInt(AmbienceSettings.GAP,eventGap).apply() },
                            valueRange=0f..3000f,steps=29)
                        Text("Сколько пройдёт между началами двух звуков. По умолчанию 0,8 с: клип в 2–3 с ещё звучит, " +
                            "когда начинается следующий, и сцена звучит слитно. 1,5 с и больше — звуки идут очередью, " +
                            "плотные абзацы часть звуков пропускают. Действует сразу.",
                            style=MaterialTheme.typography.bodySmall)
                        if (events) {
                            Text("Громкость звуков событий: $eventsVolume %",style=MaterialTheme.typography.titleMedium)
                            Slider(value=eventsVolume.toFloat(),onValueChange={ eventsVolume=it.roundToInt() },
                                onValueChangeFinished={ prefs.edit().putInt(AmbienceSettings.EVENTS_VOLUME,eventsVolume).apply() },
                                valueRange=0f..100f,steps=99)
                            Text("Отдельно от звуков локаций; по умолчанию 40 % — чуть выше фона. Действует сразу.",style=MaterialTheme.typography.bodySmall)
                            Text("Звук раньше текста: ${if (eventLead == 0) "прямо сейчас" else "за ${"%.1f".format(eventLead / 1000f)} с"}",
                                style=MaterialTheme.typography.titleMedium)
                            Slider(value=eventLead.toFloat(),onValueChange={ eventLead=it.roundToInt() },
                                onValueChangeFinished={ prefs.edit().putInt(AmbienceSettings.EVENT_LEAD,eventLead).apply() },
                                valueRange=0f..2000f,steps=19)
                            Text("Насколько раньше своих слов начинается звук: «прямо сейчас» — ровно со словом, 1–2 с — " +
                                "звук успевает начаться до действия (полезно, если он слышится с запозданием). Действует сразу.",
                                style=MaterialTheme.typography.bodySmall)
                            Text("Длина звука события: ${"%.1f".format(eventSeconds)} с",style=MaterialTheme.typography.titleMedium)
                            Slider(value=eventSeconds,onValueChange={ eventSeconds=it },
                                onValueChangeFinished={ prefs.edit().putFloat(AmbienceSettings.EVENT_SECONDS,eventSeconds).apply() },
                                valueRange=1f..8f,steps=13)
                            Text("Сколько звучит один звук. Клипы событий — по 8 с (и в базе, и созданные на телефоне), это запас " +
                                "на затухание: 3 с звучат как короткий шорох, 8 с — как полный клип. Действует сразу.",
                                style=MaterialTheme.typography.bodySmall)
                            Text("Модель для новых звуков событий",style=MaterialTheme.typography.titleMedium)
                            val mediumReady = AmbienceModel.mediumReady(this@BackgroundMusicActivity)
                            for ((medium, label) in listOf(false to "Малая: быстрее (≈1,7 с на звук на процессоре)",
                                    true to "Большая (средняя модель): чище звук, ей сделана база звуков; ≈4,6 с на звук на процессоре")) {
                                Row(Modifier.fillMaxWidth(),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                                    RadioButton(selected=eventsMedium==medium,enabled=!busy,onClick={ eventsMedium=medium
                                        prefs.edit().putString(AmbienceSettings.EVENTS_MODEL,if (medium) "medium" else "small").apply() })
                                    Text(label,Modifier.weight(1f))
                                }
                            }
                            Text(if (eventsMedium && !mediumReady) "Большая модель ещё не скачана: выберите «Средняя» в модели музыки ниже " +
                                "и скачайте её. Пока её нет, звуки делает малая." else
                                "Создаётся только то, чего нет в базе звуков и что книга упоминает два раза и больше.",
                                style=MaterialTheme.typography.bodySmall)
                            var distance by remember { mutableStateOf(AmbienceSettings.distance(prefs)) }
                            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                                Text("Расстояние до звука",Modifier.weight(1f))
                                Switch(checked=distance,enabled=!busy,onCheckedChange={ distance=it; prefs.edit().putBoolean(AmbienceSettings.DISTANCE,it).apply() })
                            }
                            Text("Далёкий звук тише, звук за стеной или дверью — тише и глуше. Отмечается при подготовке книги.",style=MaterialTheme.typography.bodySmall)
                            Text("Сколько событий отмечать",style=MaterialTheme.typography.titleMedium)
                            for ((d, label) in listOf(1 to "Редко: только прямо описанные звуки (выстрел, гром, хлопнула дверь)",
                                    2 to "Обычно: звуки и заметные действия героев (шаги, дверь, посуда, бумаги)",
                                    3 to "Часто: всё слышимое, в том числе то, о чём говорят (бумаги, деньги, дверь)",
                                    4 to "Спектакль: всё, что слышно в сцене, и звуки, сопровождающие действие (сел — скрип, вошёл — шаги). Звуков больше всего")) {
                                Row(Modifier.fillMaxWidth(),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                                    RadioButton(selected=eventsDensity==d,enabled=!busy,onClick={ eventsDensity=d
                                        prefs.edit().putInt(com.brahmadeo.supertonic.tts.books.prepare.SceneMarking.EVENTS_DENSITY,d).apply() })
                                    Text(label,Modifier.weight(1f))
                                }
                            }
                            Text("Действует при подготовке книги (нужно подготовить её заново). Событие отмечается по словам цитаты " +
                                "из текста; повтор одного и того же действия новых звуков не требует — клип делается один раз на вид " +
                                "действия.", style=MaterialTheme.typography.bodySmall)
                        }
                        RealBankControls("events", "Новая база: реальные звуки событий",
                            "Основная база. Короткие реальные записи; если подходящей нет — старая база, когда она включена, затем генератор.", busy)
                        RealBankControls("scenes", "Фон локаций: реальные записи",
                            "Лес, улица, помещения и другая обстановка. Готовый фон используется первым, его длительность сохраняется. Если подходящего нет — генератор телефона.", busy)
                        FreesoundControls(busy)
                        var bankCount by remember { mutableStateOf(com.brahmadeo.supertonic.tts.ambience.SoundBank.size(this@BackgroundMusicActivity)) }
                        var bankBusy by remember { mutableStateOf(false) }
                        var bankNote by remember { mutableStateOf("") }
                        var bankDone by remember { mutableStateOf(0) }
                        var bankTotal by remember { mutableStateOf(0) }
                        var bankKind by remember { mutableStateOf("") }
                        var bankOn by remember { mutableStateOf(AmbienceSettings.soundBank(prefs)) }
                        val startedAt=remember { longArrayOf(0L) }
                        val loadLegacy: () -> Unit = {
                            bankBusy=true; bankNote=""; bankDone=0; bankTotal=0; bankKind=""
                            startedAt[0]=android.os.SystemClock.elapsedRealtime()
                            scope.launch {
                                val n=runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    com.brahmadeo.supertonic.tts.ambience.SoundBank.downloadAll(this@BackgroundMusicActivity) { done, total, kind ->
                                        bankDone=done; bankTotal=total; bankKind=kind
                                    } } }
                                bankBusy=false
                                val secs=((android.os.SystemClock.elapsedRealtime()-startedAt[0])/1000).toInt()
                                bankCount=com.brahmadeo.supertonic.tts.ambience.SoundBank.size(this@BackgroundMusicActivity)
                                bankNote=n.fold({ "Готово: $it видов, ${secs} с" }, { "Не удалось: ${it.message.orEmpty()}" })
                            }
                        }
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                            Text("Старая база: сгенерированные события",Modifier.weight(1f))
                            Switch(checked=bankOn,enabled=!busy,onCheckedChange={ value ->
                                bankOn=value; prefs.edit().putBoolean(AmbienceSettings.SOUND_BANK,value).apply()
                                if (value && !bankBusy) loadLegacy()
                            })
                        }
                        Text("Резерв после реальных записей. Выключенная база не используется и не скачивается. " +
                            "При включении загружается база; выключение сохраняет файлы до удаления.",style=MaterialTheme.typography.bodySmall)
                        Text("В старой базе $bankCount видов",style=MaterialTheme.typography.bodyMedium)
                        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            Button(enabled=bankOn && !bankBusy && !busy,onClick=loadLegacy) { Text("Скачать старую базу") }
                            OutlinedButton(enabled=!bankBusy && !busy,onClick={
                                bankOn=false; prefs.edit().putBoolean(AmbienceSettings.SOUND_BANK,false).apply()
                                scope.launch { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    com.brahmadeo.supertonic.tts.ambience.SoundBank.removeLegacy(this@BackgroundMusicActivity)
                                }; bankCount=0; bankNote="Старая база удалена" }
                            }) { Text("Удалить базу") }
                        }
                        if (bankBusy && bankTotal > 0) {
                            LinearProgressIndicator(progress={ bankDone.toFloat()/bankTotal.coerceAtLeast(1) },
                                modifier=Modifier.fillMaxWidth())
                            val pct=(bankDone.toLong()*100)/bankTotal.coerceAtLeast(1)
                            val line=if (bankKind.startsWith("архив"))
                                "Скачано ${bankDone/1024} из ${bankTotal/1024} МБ · $bankKind · $pct %"
                            else "Файлов: $bankDone из $bankTotal" + (if (bankKind.isNotEmpty()) " · $bankKind" else "") + " · $pct %"
                            Text(line, style=MaterialTheme.typography.bodySmall)
                        }
                        if (bankNote.isNotEmpty()) Text(bankNote,style=MaterialTheme.typography.bodySmall)
                        // «Выгрузить базу» — все клипы одним zip; «Импортировать базу» — zip со слиянием или заменой.
                        var askImport by remember { mutableStateOf<android.net.Uri?>(null) }
                        val bankExport=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
                            if (uri!=null) scope.launch {
                                val n=runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    contentResolver.openOutputStream(uri)?.use { out ->
                                        com.brahmadeo.supertonic.tts.ambience.SoundBank.export(this@BackgroundMusicActivity, out) } ?: 0 } }
                                bankCount=com.brahmadeo.supertonic.tts.ambience.SoundBank.size(this@BackgroundMusicActivity)
                                bankNote=n.fold({ "Выгружено клипов: $it" }, { "Не удалось выгрузить: ${it.message ?: it.javaClass.simpleName}" })
                            }
                        }
                        val bankImport=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri!=null) askImport=uri }
                        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(enabled=!bankBusy,onClick={
                                bankExport.launch("sound-bank.zip")
                            }) { Text("Выгрузить старую базу") }
                            OutlinedButton(enabled=!bankBusy,onClick={
                                bankImport.launch(arrayOf("application/zip","application/octet-stream"))
                            }) { Text("Импортировать старую базу") }
                        }
                        Text("Выгрузка: все клипы базы одним zip (manifest.json + файлы). Импорт: тот же zip — приложение " +
                            "спросит, заменить базу целиком или слить; при слиянии одинаковые файлы (по sha256) пропускаются, " +
                            "а другой звук того же вида не затирается.",style=MaterialTheme.typography.bodySmall)
                        askImport?.let { uri ->
                            AlertDialog(onDismissRequest={ askImport=null },
                                title={ Text("Импорт базы") },
                                text={ Text("Заменить базу целиком или слить с текущей? При слиянии дубли пропускаются.") },
                                confirmButton={ TextButton(onClick={
                                    val target=uri; askImport=null; bankBusy=true
                                    scope.launch {
                                        val r=runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                            contentResolver.openInputStream(target)?.use {
                                                com.brahmadeo.supertonic.tts.ambience.SoundBank.importZip(this@BackgroundMusicActivity, it, replace=true) } ?: (0 to 0) } }
                                        bankBusy=false; bankCount=com.brahmadeo.supertonic.tts.ambience.SoundBank.size(this@BackgroundMusicActivity)
                                        bankNote=r.fold({ "+${it.first} заменено" }, { "Не удалось: ${it.message ?: it.javaClass.simpleName}" })
                                    }
                                }) { Text("Заменить") } },
                                dismissButton={ Row { TextButton(onClick={
                                    val target=uri; askImport=null; bankBusy=true
                                    scope.launch {
                                        val r=runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                            contentResolver.openInputStream(target)?.use {
                                                com.brahmadeo.supertonic.tts.ambience.SoundBank.importZip(this@BackgroundMusicActivity, it, replace=false) } ?: (0 to 0) } }
                                        bankBusy=false; bankCount=com.brahmadeo.supertonic.tts.ambience.SoundBank.size(this@BackgroundMusicActivity)
                                        bankNote=r.fold({ "+${it.first}, пропущено ${it.second}" }, { "Не удалось: ${it.message ?: it.javaClass.simpleName}" })
                                    }
                                }) { Text("Слить") }
                                    TextButton(onClick={ askImport=null }) { Text("Отмена") } } })
                        }

                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                            Text("Музыка по настроению",Modifier.weight(1f))
                            Switch(checked=moodMusic,enabled=!busy,onCheckedChange={ moodMusic=it; prefs.edit().putBoolean(AmbienceSettings.MOOD_MUSIC,it).apply() })
                        }
                        Text("Вместо одного трека по кругу — музыка, созданная под книгу: нейросеть сама называет настроения (мрачное, " +
                            "тревожное ожидание, светлая грусть…) и описывает музыку под эпоху; на каждое настроение 2 фрагмента. Звучит там, " +
                            "где нет сцены с локацией, если фоновая музыка включена, на её громкости. Модель музыки — ещё ${AmbienceModel.musicBytes(this@BackgroundMusicActivity)/1048576} МБ " +
                            "(и NPU-граф, если включён NPU); недостающая музыка создаётся кнопкой в карточке книги.",style=MaterialTheme.typography.bodySmall)
                        if (moodMusic) Row(Modifier.fillMaxWidth(),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                            RadioButton(selected=!moodByChapter,onClick={ moodByChapter=false; prefs.edit().putString(AmbienceSettings.MOOD_SCOPE,"scene").apply() })
                            Text("По сценам",Modifier.padding(end=16.dp))
                            RadioButton(selected=moodByChapter,onClick={ moodByChapter=true; prefs.edit().putString(AmbienceSettings.MOOD_SCOPE,"chapter").apply() })
                            Text("По главам")
                        }
                        if (moodMusic && !moodByChapter) {
                            Text("Настроение держится не меньше: ${if (moodHold == 0) "не держать" else "$moodHold с"}",
                                style=MaterialTheme.typography.titleMedium)
                            Slider(value=moodHold.toFloat(),onValueChange={ moodHold=(it/15f).roundToInt()*15 },
                                onValueChangeFinished={ prefs.edit().putInt(AmbienceSettings.MOOD_HOLD,moodHold).apply() },
                                valueRange=0f..300f,steps=19)
                            Text("Текст меняет настроение почти в каждом абзаце; музыка ждёт, пока прежнее настроение отзвучит это время. " +
                                "Новая глава и смена места меняют музыку сразу. Действует сразу.",style=MaterialTheme.typography.bodySmall)
                        }
                        if (moodMusic) {
                            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                                Text("Нагнетание напряжения",Modifier.weight(1f))
                                Switch(checked=tension,enabled=!busy,onCheckedChange={ tension=it; prefs.edit().putBoolean(AmbienceSettings.TENSION,it).apply() })
                            }
                            Text("Музыка следует напряжению текста. При подготовке книги нейросеть отмечает, где спокойно, тревожно, страшно и " +
                                "где кульминация; три фрагмента каждого настроения становятся тремя силами — от тихого до напряжённого. " +
                                "Когда напряжение растёт, музыка за несколько секунд переходит на более сильный фрагмент и становится громче, а в " +
                                "сцене с локацией тихо входит под её фон; когда спадает — так же плавно возвращается. Работает в любом жанре. " +
                                "Нужна подготовка книги в этой версии (уровни) и новые фрагменты музыки — кнопка «Создать фоновые звуки».",
                                style=MaterialTheme.typography.bodySmall)
                            if (tension) {
                                val P = com.brahmadeo.supertonic.tts.ambience.ScenePacing
                                for ((key, title, about) in listOf(
                                    Triple(P.PACE, "Темп по сцене", "В спокойных местах после предложения чуть дольше пауза (+${P.CALM_PAUSE_MS} мс): рассказ неспешный."),
                                    Triple(P.TEMPO, "Темп речи рассказчика", "Спокойно — рассказчик на 3 % медленнее, в напряжении на 3 % и в кульминации на 5 % быстрее. Реплики персонажей не меняются."),
                                    Triple(P.PEAK, "Пауза перед кульминацией", "Перед абзацем, где напряжение доходит до пика, тишина ${"%.1f".format(java.util.Locale("ru"), P.PEAK_PAUSE_MS / 1000.0)} с, фон на это время стихает."),
                                    Triple(P.SCENE, "Пауза при смене места", "Перед первым абзацем нового места тишина ${"%.1f".format(java.util.Locale("ru"), P.SCENE_PAUSE_MS / 1000.0)} с: фон успевает смениться."),
                                    Triple(P.INTERLUDE, "Музыкальные перебивки", "После развязки (напряжение спало) речь ждёт ${"%.1f".format(java.util.Locale("ru"), P.INTERLUDE_MS / 1000.0)} с, музыка и фон поднимаются и уходят обратно под голос. Не чаще раза в 12 абзацев."),
                                    Triple(P.LIVE_VARIANTS, "Живой фон места", "В спокойном месте чаще звучит ровный фон, при напряжении — записи с характерными звуками места, и сменяются они быстрее (каждые 12 с вместо 30)."),
                                    Triple(P.LIVE_ACTIVE, "Активные места разыгрываются", "Гроза, толпа, бой, улица, огонь, море при нагнетании звучат громче (до +5 дБ на пике), а не уходят под музыку. Тихие места (комната, библиотека) по-прежнему уступают музыке."),
                                    Triple(P.TENSE_CLIPS, "Тревожные записи места", "Для мест, где напряжение доходит до высокого, генератор делает ещё две записи того же места — обстановка накаляется: громче, плотнее, тревожнее; звучат они на 4 дБ громче обычного фона. При нагнетании фон плавно переходит на них, при спаде возвращается. Нужна кнопка «Создать фоновые звуки» (несколько секунд работы генератора на место)."))) {
                                    var on by remember { mutableStateOf(prefs.getBoolean(key, true)) }
                                    Row(Modifier.fillMaxWidth().padding(start = 12.dp),horizontalArrangement=Arrangement.SpaceBetween) {
                                        Text(title,Modifier.weight(1f))
                                        Switch(checked=on,enabled=!busy,onCheckedChange={ on=it; prefs.edit().putBoolean(key,it).apply() })
                                    }
                                    Text(about, Modifier.padding(start = 12.dp), style=MaterialTheme.typography.bodySmall)
                                }
                                Text("Паузы и перебивки отмечаются при подготовке книги: книгу, подготовленную раньше, нужно подготовить заново. " +
                                    "Темп действует сразу.", Modifier.padding(start = 12.dp), style=MaterialTheme.typography.bodySmall)
                            }
                            var tbCount by remember { mutableIntStateOf(com.brahmadeo.supertonic.tts.ambience.TemperamentBank.installedCount(this@BackgroundMusicActivity)) }
                            var tbBusy by remember { mutableStateOf(false) }
                            var tbStatus by remember { mutableStateOf("") }
                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("База музыки темпераментов (28 настроений)", style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        if (tbCount > 0) "Установлено: $tbCount треков (ужас, погоня, борьба, интрига, комедия, романтика и др.)."
                                        else "Готовая база из 166 треков (72 МБ) для нагнетания, борьбы, комедии, ужаса и других сцен без ключа Freesound.",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(
                                            enabled = !tbBusy && !busy,
                                            onClick = {
                                                tbBusy = true
                                                tbStatus = "Скачиваю базу темпераментов…"
                                                scope.launch {
                                                    val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                                        runCatching {
                                                            com.brahmadeo.supertonic.tts.ambience.TemperamentBank.downloadArchive(this@BackgroundMusicActivity) { pct ->
                                                                scope.launch { tbStatus = "Скачиваю базу темпераментов: $pct%" }
                                                            }
                                                        }
                                                    }
                                                    tbBusy = false
                                                    res.onSuccess { n ->
                                                        tbCount = n
                                                        tbStatus = "Готово: установлено $n треков."
                                                    }.onFailure { e ->
                                                        tbStatus = "Ошибка: ${e.message ?: e.javaClass.simpleName}"
                                                    }
                                                }
                                            }
                                        ) { Text(if (tbCount > 0) "Обновить базу (72 МБ)" else "Скачать базу (72 МБ)") }
                                        if (tbCount > 0) OutlinedButton(
                                            enabled = !tbBusy && !busy,
                                            onClick = {
                                                com.brahmadeo.supertonic.tts.ambience.TemperamentBank.removeAll(this@BackgroundMusicActivity)
                                                tbCount = 0
                                                tbStatus = "База темпераментов удалена."
                                            }
                                        ) { Text("Удалить") }
                                    }
                                    if (tbBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                                    if (tbStatus.isNotEmpty()) Text(tbStatus, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                            Text("Акустика помещения для голоса",Modifier.weight(1f))
                            Switch(checked=room,enabled=!busy,onCheckedChange={ room=it; prefs.edit().putBoolean(com.brahmadeo.supertonic.tts.ambience.VoiceRoom.KEY,it).apply() })
                        }
                        Text("Реверберация реплик персонажей по месту сцены: на улице сухо, в комнате коротко, в соборе гулко, в подвале, " +
                            "туннеле и ущелье — с отражённым эхом. Голос автора и рассказчика (в том числе от «я») всегда без эха; нужна " +
                            "мультиголосовая озвучка, которая отличает реплики. Для книг с локациями, подготовленных в этой версии или новее (туннели — с этой). " +
                            "Заранее озвученные фразы пересоздаются.",style=MaterialTheme.typography.bodySmall)
                        if (room) {
                            Text("Сила эха и реверберации: $roomStrength %",style=MaterialTheme.typography.titleMedium)
                            Slider(value=roomStrength.toFloat(),onValueChange={ roomStrength=(it/10f).roundToInt()*10 },
                                onValueChangeFinished={ prefs.edit().putInt(com.brahmadeo.supertonic.tts.ambience.VoiceRoom.STRENGTH,roomStrength).apply() },
                                valueRange=0f..200f,steps=19)
                            Text("100 % — как настроено; меньше — тоньше, больше — гулче. Применяется к новым фразам.",style=MaterialTheme.typography.bodySmall)
                        }
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                            Text("Дыхание звука",Modifier.weight(1f))
                            Switch(checked=breathe,enabled=!busy,onCheckedChange={ breathe=it; prefs.edit().putBoolean(AmbienceSettings.BREATHE,it).apply() })
                        }
                        Text("Как в кино: новая сцена первые секунды звучит чуть громче, а под речью фон (звуки и музыка) на 3 дБ тише " +
                            "и поднимается в паузах между абзацами.",style=MaterialTheme.typography.bodySmall)
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                            Text("Переходы между главами",Modifier.weight(1f))
                            Switch(checked=chapters,enabled=!busy,onCheckedChange={ chapters=it; prefs.edit().putBoolean(AmbienceSettings.CHAPTERS,it).apply() })
                        }
                        Text("На новой главе подготовленной книги фон плавно затихает и возвращается — слышно, что глава сменилась.",
                            style=MaterialTheme.typography.bodySmall)
                        Text("Вариантов звука на сцену: $ambienceVariants",style=MaterialTheme.typography.titleMedium)
                        Slider(value=ambienceVariants.toFloat(),onValueChange={ ambienceVariants=it.roundToInt() },
                            onValueChangeFinished={ prefs.edit().putInt(AmbienceSettings.VARIANTS,ambienceVariants).apply() },
                            valueRange=2f..8f,steps=5)
                        Text("По 30 с каждый, играют в случайном порядке: ровный фон и варианты с событиями места (гудок паровоза, лай собаки). " +
                            "Больше вариантов — разнообразнее, но дольше создание и больше файл книги (≈240 КБ на вариант, ≈3 с на NPU). " +
                            "Недостающие варианты создаются кнопкой в карточке книги. По умолчанию 3.",style=MaterialTheme.typography.bodySmall)
                        if(com.brahmadeo.supertonic.tts.utils.Npu.supported(this@BackgroundMusicActivity)) {
                            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                                Text("Генерация на NPU · эксперимент",Modifier.weight(1f))
                                Switch(checked=ambienceNpu,enabled=!busy,onCheckedChange={
                                    ambienceNpu=it; prefs.edit().putBoolean(AmbienceModel.NPU_KEY,it).apply()
                                })
                            }
                            Text("Нагружает процессор примерно в 3 раза меньше. Дополнительно ${AmbienceModel.npuBytes()/1048576} МБ; " +
                                "первая подготовка NPU занимает около 2 минут. Графы NPU — ровно на 30 с: фон локаций и музыка.",style=MaterialTheme.typography.bodySmall)
                            if (ambienceNpu) {
                                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                                    Text("Короткие звуки на NPU · эксперимент",Modifier.weight(1f))
                                    Switch(checked=npuShort,enabled=!busy,onCheckedChange={
                                        npuShort=it; prefs.edit().putBoolean(AmbienceSettings.NPU_SHORT,it).apply()
                                    })
                                }
                                Text("Звуки событий (8 с) считаются тем же 30-секундным графом NPU и обрезаются: процессор нагружен в " +
                                    "несколько раз меньше, по времени примерно так же. Звук немного отличается от расчёта на процессоре.",
                                    style=MaterialTheme.typography.bodySmall)
                            }
                            if (ambienceNpu) {
                                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                                    Text("Освобождать память для быстрой генерации",Modifier.weight(1f))
                                    Switch(checked=freeMemory,enabled=!busy,onCheckedChange={
                                        freeMemory=it; prefs.edit().putBoolean(com.brahmadeo.supertonic.tts.utils.MemoryRelief.KEY,it).apply()
                                        reliefWay=com.brahmadeo.supertonic.tts.utils.MemoryRelief.way()
                                        shizukuAsk=com.brahmadeo.supertonic.tts.utils.MemoryRelief.shizukuNeedsPermission()
                                    })
                                }
                                Text("Модели на NPU нужно 3–6,5 ГБ свободной памяти. Если её не хватает, а переключатель выключен, клип " +
                                    "считает процессор: в 5–10 раз медленнее (средняя модель — около 27 с на клип вместо 2–3 с), " +
                                    "зато фоновые приложения не трогаются. Включён — MyTTS закрывает фоновые приложения (как смахнуть их " +
                                    "из «Недавних»): открытое приложение, музыка, читалка и всё с постоянным уведомлением остаются, " +
                                    "закрытые откроются снова, когда понадобятся. " + when (reliefWay) {
                                        com.brahmadeo.supertonic.tts.utils.MemoryRelief.Way.SHIZUKU -> "Закрывает через Shizuku."
                                        com.brahmadeo.supertonic.tts.utils.MemoryRelief.Way.ROOT -> "Закрывает через root."
                                        com.brahmadeo.supertonic.tts.utils.MemoryRelief.Way.MANUAL -> "Нет Shizuku и root: MyTTS попросит " +
                                            "уведомлением закрыть приложения самому и подождёт минуту. Чтобы закрывала сама, установите Shizuku."
                                    },style=MaterialTheme.typography.bodySmall)
                                if (shizukuAsk) Button(onClick={
                                    com.brahmadeo.supertonic.tts.utils.MemoryRelief.requestShizuku()
                                    shizukuAsk=false
                                }) { Text("Разрешить MyTTS работать через Shizuku") }
                            }
                            if (ambienceNpu) {
                                Text("Подготовка NPU (компиляция графов, один раз)",style=MaterialTheme.typography.titleMedium)
                                Text("Компиляция долгая: модели звуков и малая модель музыки — минуты, средняя модель музыки — до часа; " +
                                    "всё это время процессор нагружен. Готовые графы сохраняются и дальше загружаются за секунды.",
                                    style=MaterialTheme.typography.bodySmall)
                                fun night(on: Boolean) { npuNight=on; prefs.edit().putBoolean(AmbienceSettings.NPU_NIGHT,on).apply()
                                    com.brahmadeo.supertonic.tts.ambience.NpuNightJob.schedule(this@BackgroundMusicActivity) }
                                Row(Modifier.fillMaxWidth(),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                                    RadioButton(selected=!npuNight,enabled=!busy,onClick={ night(false) })
                                    Text("При первом создании звуков: первый раз ждать компиляцию",Modifier.weight(1f))
                                }
                                Row(Modifier.fillMaxWidth(),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                                    RadioButton(selected=npuNight,enabled=!busy,onClick={ night(true) })
                                    Text("Ночью на зарядке: пока NPU не готов, создавать на процессоре",Modifier.weight(1f))
                                }
                                if (npuNight) Text("Компиляция начнётся сама, когда телефон заряжается и не используется (обычно ночью). " +
                                    "Отключение зарядки приостанавливает её между частями, готовые части сохраняются.",style=MaterialTheme.typography.bodySmall)
                            }
                        }
                        val npuMissing=(ambienceNpu && ambienceReady && !AmbienceModel.npuReady(this@BackgroundMusicActivity)) ||
                            (moodMusic && ambienceReady && !AmbienceModel.musicReady(this@BackgroundMusicActivity)) ||
                            (moodMusic && ambienceNpu && ambienceReady && !AmbienceModel.musicNpuReady(this@BackgroundMusicActivity))
                        Button(enabled=!busy && (!ambienceReady || npuMissing),onClick={
                            busy=true
                            scope.launch {
                                try {
                                    AmbienceModel.download(this@BackgroundMusicActivity) { text,_ -> runOnUiThread { message=text } }
                                    message="Генератор звуков установлен"
                                } catch(t: Exception) { message="Не удалось скачать: ${t.message.orEmpty()}" }
                                finally { ambienceReady=AmbienceModel.ready(this@BackgroundMusicActivity); busy=false }
                            }
                        }) { Text(when { npuMissing -> "Докачать модели (NPU / музыка)"; ambienceReady -> "Генератор звуков скачан"
                            else -> "Скачать генератор звуков (${AmbienceModel.totalBytes()/1048576} МБ)" }) }
                        if(ambienceReady) OutlinedButton(enabled=!busy,onClick={
                            busy=true
                            scope.launch {
                                try {
                                    AmbienceModel.remove(this@BackgroundMusicActivity)
                                    message="Генератор звуков удалён"
                                } catch(t: Exception) { message="Не удалось удалить: ${t.message.orEmpty()}" }
                                finally { ambienceReady=AmbienceModel.ready(this@BackgroundMusicActivity); busy=false }
                            }
                        }) { Text("Удалить генератор звуков") }
                        val keepPrefs=androidx.compose.ui.platform.LocalContext.current.getSharedPreferences("SupertonicPrefs",0)
                        var keepModels by remember { mutableStateOf(com.brahmadeo.supertonic.tts.ambience.AmbienceSettings.keepModels(keepPrefs)) }
                        Switch(
                            checked=keepModels,
                            onCheckedChange={ v -> keepModels=v; keepPrefs.edit().putBoolean(com.brahmadeo.supertonic.tts.ambience.AmbienceSettings.KEEP_MODELS,v).apply() },
                            modifier=Modifier.padding(top=16.dp))
                        Text("Держать модель в памяти при подготовке книги", fontWeight=androidx.compose.ui.text.font.FontWeight.SemiBold)
                        Text("Включено: генератор не перезагружает свои части перед каждым звуком — клип готовится примерно " +
                            "вдвое быстрее, но во время подготовки занято примерно на 650 МБ памяти больше. Выключено: " +
                            "память освобождается после каждого звука, зато каждый звук идёт на 4 секунды дольше.",
                            style=MaterialTheme.typography.bodySmall)
                        Text("Генератор нужен только чтобы создать звуки при подготовке книги; книги со звуками играют и без него. " +
                            "Модель Stable Audio 3 Small SFX. Powered by Stability AI. Лицензия Stability AI Community License; " +
                            "текстовый энкодер — Gemma Terms of Use.",style=MaterialTheme.typography.bodySmall)
                        if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if(message.isNotBlank()) Text(message)
                        if(error.isNotBlank()) Text(error,color=MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

private fun compositions(n: Int) = when {
    n % 100 in 11..14 -> "композиций"
    n % 10 == 1 -> "композиция"
    n % 10 in 2..4 -> "композиции"
    else -> "композиций"
}

@Composable
private fun RealBankControls(channel: String, title: String, description: String, busy: Boolean) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { context.getSharedPreferences("SupertonicPrefs", 0) }
    val key = if (channel == "events") AmbienceSettings.REAL_EVENTS else AmbienceSettings.REAL_SCENES
    var enabled by remember(channel) { mutableStateOf(prefs.getBoolean(key, false)) }
    var count by remember(channel) { mutableIntStateOf(com.brahmadeo.supertonic.tts.ambience.OpenSoundBank.downloaded(context, channel)) }
    var downloading by remember { mutableStateOf(false) }
    var done by remember { mutableIntStateOf(0) }
    var total by remember { mutableIntStateOf(0) }
    var note by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val load: () -> Unit = {
        downloading=true; done=0; total=0; note=""
        scope.launch {
            val result = runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.brahmadeo.supertonic.tts.utils.ModelDownloadForeground.run(context) {
                    com.brahmadeo.supertonic.tts.ambience.OpenSoundBank.downloadAll(context, channel) { n, all, _ -> done=n; total=all }
                }
            } }
            count=com.brahmadeo.supertonic.tts.ambience.OpenSoundBank.downloaded(context, channel)
            downloading=false
            note=result.fold({ if (enabled) "Готово: $count файлов" else "База выключена" }, { "Не удалось: ${it.message.orEmpty()}" })
        }
    }
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
        Text(title,Modifier.weight(1f))
        Switch(checked=enabled,enabled=!busy,onCheckedChange={ value ->
            enabled=value; prefs.edit().putBoolean(key,value).apply()
            if (value && !downloading) load()
        })
    }
    Text(description,style=MaterialTheme.typography.bodySmall)
    Text("При включении загружается база. Скачано файлов: $count.",style=MaterialTheme.typography.bodySmall)
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        Button(enabled=enabled && !downloading && !busy,onClick=load) { Text("Скачать базу") }
        OutlinedButton(enabled=!busy,onClick={
            enabled=false; prefs.edit().putBoolean(key,false).apply()
            scope.launch { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.brahmadeo.supertonic.tts.ambience.OpenSoundBank.remove(context, channel)
            }; count=0; note="База удалена" }
        }) { Text("Удалить базу") }
    }
    if (downloading) {
        if (total > 0) LinearProgressIndicator(progress={ done.toFloat()/total },modifier=Modifier.fillMaxWidth())
        else LinearProgressIndicator(Modifier.fillMaxWidth())
        Text("Загрузка: $done из $total",style=MaterialTheme.typography.bodySmall)
    }
    if (note.isNotBlank()) Text(note,style=MaterialTheme.typography.bodySmall)
    TextButton(onClick={ context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
        android.net.Uri.parse(com.brahmadeo.supertonic.tts.ambience.OpenSoundBank.LICENSES_URL))) }) { Text("Источники и лицензии") }
}

@Composable
private fun FreesoundControls(busy: Boolean) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { context.getSharedPreferences("SupertonicPrefs", 0) }
    var enabled by remember { mutableStateOf(com.brahmadeo.supertonic.tts.ambience.FreesoundSettings.enabled(context)) }
    var key by remember { mutableStateOf(com.brahmadeo.supertonic.tts.ambience.FreesoundSettings.key(context)) }
    var note by remember { mutableStateOf("") }
    var cacheLimit by remember { mutableIntStateOf(com.brahmadeo.supertonic.tts.ambience.SoundCache.limitGb(context)) }
    var cacheBytes by remember { mutableLongStateOf(0L) }
    val scope = rememberCoroutineScope()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("Добирать звуки из онлайн-базы Freesound", modifier = Modifier.weight(1f))
        Switch(enabled, enabled = !busy, onCheckedChange = { value ->
            enabled = value
            prefs.edit().putBoolean(com.brahmadeo.supertonic.tts.ambience.FreesoundSettings.ENABLED, value).apply()
        })
    }
    Text("При подготовке книги: своя база записей → уже найденное в облаке (лежит на телефоне) → Freesound → генератор. Найденное сохраняется на телефоне с автором и лицензией, поэтому второй раз в сеть не идёт. Также ищется инструментальная музыка по настроению при уверенном совпадении. Во время чтения сетевого поиска нет.", style = MaterialTheme.typography.bodySmall)
    if (enabled) {
        OutlinedTextField(value = key, onValueChange = { key = it; note = "" }, label = { Text("API-ключ Freesound") },
            singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth(),
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = !busy, onClick = {
                note = runCatching {
                    com.brahmadeo.supertonic.tts.ambience.FreesoundSettings.saveKey(context, key)
                    com.brahmadeo.supertonic.tts.ambience.FreesoundBank.credentialsChanged()
                    if (key.isBlank()) "Ключ удалён. Онлайн-поиск пропускается." else "Ключ сохранён на телефоне"
                }.getOrDefault("Не удалось сохранить ключ")
            }) { Text("Сохранить ключ") }
            OutlinedButton(enabled = !busy, onClick = {
                scope.launch {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.brahmadeo.supertonic.tts.ambience.SoundCache.clear(context) }.also { cleared ->
                        note = if (cleared) "Кэш звуков удалён, готовые книги сохранены" else "Дождитесь окончания подготовки"
                        cacheBytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            com.brahmadeo.supertonic.tts.ambience.SoundCache.bytes(context)
                        }
                    }
                }
            }) { Text("Удалить кэш") }
        }
        if (key.isBlank()) Text("Введите и сохраните ключ для онлайн-поиска.", style = MaterialTheme.typography.bodySmall)
        Text("Используются HQ MP3-превью, затем AAC и выравнивание громкости. Авторство и лицензия сохраняются в общем индексе. Общий кэш показан ниже.", style = MaterialTheme.typography.bodySmall)
    }
    LaunchedEffect(Unit) { cacheBytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        com.brahmadeo.supertonic.tts.ambience.SoundCache.bytes(context)
    } }
    Text("Кэш звуков: до $cacheLimit ГБ", style = MaterialTheme.typography.titleSmall)
    Slider(value = cacheLimit.toFloat(), onValueChange = { cacheLimit = it.roundToInt().coerceIn(1, 50) },
        valueRange = 1f..50f, steps = 48, enabled = !busy, onValueChangeFinished = {
            scope.launch { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.brahmadeo.supertonic.tts.ambience.SoundCache.setLimit(context, cacheLimit)
                cacheBytes = com.brahmadeo.supertonic.tts.ambience.SoundCache.bytes(context)
            } }
        })
    Text("Занято: ${cacheBytes / 1024 / 1024} МБ. Общий лимит скачанных звуков и обработанных вариантов. " +
        "Давно не использованные записи удаляются первыми, после окончания подготовки. Звуки готовых книг сохраняются.",
        style = MaterialTheme.typography.bodySmall)
    if (note.isNotBlank()) Text(note, style = MaterialTheme.typography.bodySmall)
}
