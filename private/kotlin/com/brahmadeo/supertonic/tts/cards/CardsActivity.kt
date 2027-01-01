package com.brahmadeo.supertonic.tts.cards

import android.content.ClipData
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.lifecycleScope
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.brahmadeo.supertonic.tts.llm.LlmProviders
import com.brahmadeo.supertonic.tts.ui.theme.SupertonicTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/** «Аудиооткрытки»: послушать, переделать, отправить. Отправляет всегда человек. Открывает и «Рая» (действие OPEN). */
class CardsActivity : ComponentActivity() {
    private var player: MediaPlayer? = null
    private var playing by mutableStateOf("")
    private var focus: AudioFocusRequest? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Камера на слабом телефоне может вытеснить этот экран: снятое вернётся туда, откуда снимали.
        savedInstanceState?.let { b -> androidx.lifecycle.ViewModelProvider(this)[Kept::class.java].form.apply { b.getString("mode")?.let { m -> mode = Mode.valueOf(m) }; b.getString("words")?.let { w -> words = Words.valueOf(w) }; if (script.isEmpty()) script = b.getString("script").orEmpty(); if (occasion.isEmpty()) occasion = b.getString("occasion").orEmpty(); if (whom.isEmpty()) whom = b.getString("whom").orEmpty() } }
        phrase(intent)
        setContent { SupertonicTheme { Surface(Modifier.fillMaxSize()) { Screen() } } }
    }

    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); androidx.lifecycle.ViewModelProvider(this)[Kept::class.java].form.let { outState.putString("mode", it.mode.name); outState.putString("words", it.words.name); outState.putString("script", it.script); outState.putString("occasion", it.occasion); outState.putString("whom", it.whom) } }
    /** Мест в очереди нет: введённое и записанное остаётся на экране. */
    private fun full() = CardJobs.full().also { if (it) toast("В очереди уже ${CardJobs.MAX_QUEUE}: дождитесь готовых") }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); phrase(intent) }
    /** Напоминание о дне рождения открывает готовую просьбу. */
    private fun phrase(from: Intent?) {
        if (from?.getBooleanExtra("video", false) == true) { from.removeExtra("video"); androidx.lifecycle.ViewModelProvider(this)[Kept::class.java].form.mode = Mode.VIDEO }
        val text = from?.getStringExtra("phrase")?.take(300) ?: return
        from.removeExtra("phrase"); androidx.lifecycle.ViewModelProvider(this)[Kept::class.java].form.apply { phrase = text; mode = Mode.QUICK }
    }

    // Просьба «Раи», которой Android не дал начаться из фона: экран открыт, теперь можно.
    override fun onResume() { super.onResume(); if (CardJobs.busy()) CardJobs.start(this) }
    override fun onStop() { stop(); quiet(); super.onStop() }
    override fun onDestroy() { quiet(); if (previewed) preview.close(); super.onDestroy() }

    private fun stop() {
        player?.let { runCatching { it.stop() }; it.release() }; player = null; playing = ""
        if (Build.VERSION.SDK_INT >= 26) focus?.let { getSystemService(AudioManager::class.java).abandonAudioFocusRequest(it) }; focus = null
    }

    private fun play(card: Card) {
        stop()
        val file = CardStore.audio(this, card) ?: return
        if (card.video) { runCatching { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(CardStore.uri(this, card), card.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }.onFailure { toast("Нет приложения для видео") }; return }
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        if (Build.VERSION.SDK_INT >= 26) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener { if (it < 0) stop() }.build()
        if (getSystemService(AudioManager::class.java).requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
        focus = request
        }
        val created = MediaPlayer()
        player = created
        runCatching { created.setAudioAttributes(attributes); created.setDataSource(file.path); created.setOnCompletionListener { stop() }; created.prepare(); created.start(); playing = card.id }
            .onFailure { stop(); toast("Не удалось воспроизвести") }
    }

    private var previewed = false

    private fun share(card: Card) {
        val uri = CardStore.uri(this, card) ?: return toast("Файл удалён")
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(card.mime).putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_TEXT, card.request.title)
            .apply { clipData = ClipData.newRawUri(card.request.title, uri) }.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Отправить открытку"))
    }

    /** Файл в «Загрузки/Открытки»: его видят галерея звука, проводник и мессенджеры. */
    private fun keep(card: Card) {
        val file = CardStore.audio(this, card) ?: return toast("Файл удалён")
        if (Build.VERSION.SDK_INT < 29) { saving = file; return saveAs.launch(file.name) }
        lifecycleScope.launch {
            val done = withContext(Dispatchers.IO) { runCatching {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, file.name); put(android.provider.MediaStore.MediaColumns.MIME_TYPE, card.mime)
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download/Открытки"); put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
                try {
                    contentResolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
                    contentResolver.update(uri, android.content.ContentValues().apply { put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                } catch (e: Exception) { contentResolver.delete(uri, null, null); throw e }
            }.isSuccess }
            toast(if (done) "Сохранено: Загрузки/Открытки/${file.name}" else "Не удалось сохранить")
        }
    }
    private var saving: java.io.File? = null
    private val saveAs = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val file = saving; saving = null
        if (uri != null && file != null) lifecycleScope.launch {
            val done = withContext(Dispatchers.IO) { runCatching { contentResolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } } }.isSuccess }
            toast(if (done) "Сохранено" else "Не удалось сохранить")
        }
    }

    /** Проба голоса, пока человек выбирает. */
    private var trying by mutableStateOf("")
    private var trial: kotlinx.coroutines.Job? = null
    private var track: android.media.AudioTrack? = null
    private val preview by lazy { com.brahmadeo.supertonic.tts.llm.VoicePreview(this).also { p ->
        lifecycleScope.launch { p.state.collect { s -> if (s.activeVoice == null && !trying.startsWith(FishAudio.PREFIX)) trying = ""; if (s.activeVoice == null && s.message.isNotBlank()) toast(s.message) } }
    } }
    private fun quiet() {
        trial?.cancel(); trial = null; track?.let { runCatching { it.stop() }; it.release() }; track = null
        if (trying.isNotEmpty() && !trying.startsWith(FishAudio.PREFIX)) preview.stop()
        trying = ""
    }
    private fun listen(key: String) {
        val same = trying == key
        quiet(); stop(); if (same) return
        trying = key
        if (!key.startsWith(FishAudio.PREFIX)) { previewed = true; return preview.toggle(key) }
        val stop = LlmProviders.CloudCancellation()
        trial = lifecycleScope.launch {
            try {
                val pcm = runInterruptible(Dispatchers.IO) { FishAudio.speak(FishAudio.key(this@CardsActivity), FishAudio.Model.FAST, key.removePrefix(FishAudio.PREFIX), "ru", "[${CardTone.ENERGETIC.tag}] $TRIAL", stop) }.pcm
                track = android.media.AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(android.media.AudioFormat.Builder().setSampleRate(CardMixer.RATE).setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT).setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(android.media.AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size).build().also { it.write(pcm, 0, pcm.size); it.play() }
                kotlinx.coroutines.delay(pcm.size * 500L / CardMixer.RATE + 200)
                quiet()
            } catch (e: kotlinx.coroutines.CancellationException) { stop.cancel(); throw e }
            catch (e: Exception) { trying = ""; toast((e as? FishAudio.Problem)?.message ?: "Нет связи с Fish Audio") }
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun Screen() {
        val prefs = remember { getSharedPreferences("SupertonicPrefs", MODE_PRIVATE) }
        val scope = rememberCoroutineScope()
        val live by CardJobs.live.collectAsState()
        var api by remember { mutableStateOf(CardJobs.apiOn(this)) }
        var cards by remember { mutableStateOf<List<Card>>(emptyList()) }
        var removing by remember { mutableStateOf<Card?>(null) }
        var clearing by remember { mutableStateOf(false) }
        val form = remember { androidx.lifecycle.ViewModelProvider(this)[Kept::class.java].form }
        LaunchedEffect(Unit) { withContext(Dispatchers.IO) { runCatching { CardStore.expire(this@CardsActivity); CardJobs.changed(); CardStore.sweep(this@CardsActivity) } } }
        LaunchedEffect(live.revision) { cards = withContext(Dispatchers.IO) { CardStore.list(this@CardsActivity) } }
        fun begin(work: () -> String) = scope.launch {
            if (CardJobs.full()) return@launch toast("В очереди уже ${CardJobs.MAX_QUEUE}: дождитесь готовых")
            val id = withContext(Dispatchers.IO) { runCatching(work) }.getOrElse { return@launch toast("Не удалось начать") }
            if (!CardJobs.add(this@CardsActivity, id)) toast("Android не дал начать, откройте экран ещё раз")
        }
        Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            val done = { form.mode = Mode.START }
            androidx.activity.compose.BackHandler(form.mode != Mode.START) { form.mode = Mode.START }
            if (form.mode != Mode.START) {
                TextButton({ form.mode = Mode.START }) { Text("← Все способы") }
                Text(form.mode.title, style = MaterialTheme.typography.headlineMedium)
            } else {
                Text("Аудио- и видеооткрытки", style = MaterialTheme.typography.headlineMedium)
                if (live.id.isNotEmpty()) { Text("Собираю: ${live.stage.ifEmpty { "подготовка" }}"); LinearProgressIndicator({ live.percent / 100f }, Modifier.fillMaxWidth()) }
                Text("Что сделать?", style = MaterialTheme.typography.titleLarge)
            }
            when (form.mode) {
                Mode.START -> for (m in Mode.entries) if (m != Mode.START) androidx.compose.material3.Card(Modifier.fillMaxWidth().clickable { form.mode = m }) { Column(Modifier.padding(16.dp)) {
                    Text(m.title, style = MaterialTheme.typography.titleMedium); Text(m.about, style = MaterialTheme.typography.bodyMedium) } }
                Mode.QUICK -> QuickCard(form) { request -> begin { CardStore.create(this@CardsActivity, request).id }; done() }
                Mode.FULL -> NewCard(form) { request -> begin { CardStore.create(this@CardsActivity, request).id }; done() }
                Mode.VIDEO, Mode.OWN, Mode.READY -> key(form.mode) { OwnCard(form, form.mode) { request, take -> begin { (if (take == null) CardStore.create(this@CardsActivity, request) else CardStore.create(this@CardsActivity, request, take)).id }; done() } }
            }
            if (form.mode == Mode.START) {
            if (cards.isNotEmpty()) { HorizontalDivider(); Text("Готовые и в работе", style = MaterialTheme.typography.titleLarge)
                Text("Открытки хранятся ${CardStore.KEEP_DAYS} дней, потом удаляются сами. Нужную сохраните кнопкой «Сохранить».", style = MaterialTheme.typography.bodySmall)
                OutlinedButton({ clearing = true }) { Text("Удалить поздравления") } }
            for (card in cards) key(card.id) { CardRow(card, live, { begin { CardStore.save(this@CardsActivity, card.copy(state = CardStore.QUEUED, error = "")); card.id } }, { form.load(card.request); form.mode = Mode.FULL; toast("Текст открыт в «Собрать вручную»") }) { removing = card } }
            HorizontalDivider()
            Text("Настройки открыток", style = MaterialTheme.typography.titleLarge)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Принимать тексты от «Раи»")
                    Text("Голосовой помощник сможет передать сюда сказку, поздравление или тост. Другим приложениям доступа нет.", style = MaterialTheme.typography.bodySmall)
                }
                Switch(api, { api = it; prefs.edit().putBoolean(CardJobs.API, it).apply() })
            }
            FishSection()
            }
        }
        if (clearing) {
            var days by remember { mutableStateOf("3") }; val limit = days.toIntOrNull()
            val old = remember(cards, limit) { if (limit == null) emptyList() else CardStore.older(this, limit) }
            AlertDialog(onDismissRequest = { clearing = false }, title = { Text("Удалить поздравления") }, text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(days, { days = it.filter(Char::isDigit).take(3) }, label = { Text("Старше скольких дней") }, singleLine = true,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number))
                Text(if (limit == null) "Укажите число дней. 0 удалит все готовые." else if (old.isEmpty()) "Таких нет. 0 удалит все готовые." else "Будет удалено: ${old.size}")
                Text("Сохранённые в телефон и уже отправленные копии останутся. То, что сейчас собирается, не удалится.", style = MaterialTheme.typography.bodySmall)
            } }, confirmButton = { TextButton({
                clearing = false; if (old.any { it.id == playing }) stop()
                scope.launch(Dispatchers.IO) { old.forEach { CardStore.delete(this@CardsActivity, it.id, form.people) }; CardJobs.changed() }
            }, enabled = old.isNotEmpty()) { Text("Удалить") } }, dismissButton = { TextButton({ clearing = false }) { Text("Отмена") } })
        }
        removing?.let { card ->
            AlertDialog(onDismissRequest = { removing = null }, title = { Text("Удалить открытку?") }, text = { Text(card.request.title) },
                confirmButton = { TextButton({
                    removing = null
                    if (playing == card.id) stop()
                    scope.launch(Dispatchers.IO) { CardJobs.cancel(this@CardsActivity, card.id); CardStore.delete(this@CardsActivity, card.id, form.people); CardJobs.changed() }
                }) { Text("Удалить") } }, dismissButton = { TextButton({ removing = null }) { Text("Отмена") } })
        }
    }

    internal enum class Mode(val title: String, val about: String) {
        START("", ""),
        VIDEO("Снять видео", "Вы на камеру. Skaz подскажет слова, сделает ретушь и фон, добавит музыку"),
        OWN("Записать голос", "Говорите вы или ребёнок, без видео. Skaz очистит запись и добавит музыку"),
        READY("Улучшить готовое", "Видео или запись уже есть в телефоне"),
        QUICK("Skaz поздравит сам", "Назовите, кого и с чем. Skaz сочинит и прочитает"),
        FULL("Собрать вручную", "Свой текст, сказка или тост, выбор голосов и звуков") }
    /** Откуда слова для съёмки и записи. */
    internal enum class Words(val title: String) { FREE("Скажу сам"), WRITE("Skaz напишет"), MINE("Свой текст") }

    /** Поворот экрана не стирает текст и записанные образцы. */
    internal class Kept : androidx.lifecycle.ViewModel() { val form = Form() }

    internal class Form {
        var kind by mutableStateOf(CardKind.TOAST)
        /** true: человек даёт факты, текст пишет нейросеть. */
        var writing by mutableStateOf(false)
        var facts by mutableStateOf("")
        var mode by mutableStateOf(Mode.START)
        var words by mutableStateOf(Words.FREE)
        /** Где сделана запись: она видна только там. */
        var takeFrom by mutableStateOf(Mode.START)
        var style by mutableStateOf(CardStyle.PLAIN)
        /** Живая запись голоса или видео и сведения о ней. */
        /** Фон за человеком на видео; пусто — своя комната. */
        var room by mutableStateOf("")
        var take by mutableStateOf<java.io.File?>(null)
        var takeInfo by mutableStateOf<CardVideo.Info?>(null)
        var about by mutableStateOf("")
        /** Текст телесуфлёра. */
        var script by mutableStateOf("")
        var occasion by mutableStateOf("")
        var whom by mutableStateOf("")
        var sounds by mutableStateOf(true)
        var phrase by mutableStateOf("")
        var title by mutableStateOf("")
        var text by mutableStateOf(TextFieldValue(""))
        var voice by mutableStateOf("")
        var voiceTitle by mutableStateOf(AUTO)
        var voices by mutableStateOf(true)
        var music by mutableStateOf(true)
        var background by mutableStateOf(true)
        var theme by mutableStateOf("")
        var people by mutableStateOf<List<CardPerson>>(emptyList())
        fun load(r: CardRequest) {
            kind = r.kind; writing = r.text.isBlank(); facts = r.facts; title = r.title; text = TextFieldValue(r.text); voice = r.voice
            voiceTitle = if (r.voice.isEmpty()) AUTO else if (r.voice.startsWith(FishAudio.PREFIX)) "Fish Audio" else r.voice.substringAfter("::")
            voices = r.voices || r.roles; music = r.music; background = r.background; theme = r.musicHint; people = r.people; style = r.style
        }
    }

    /** В какой форме писать; одной фразой можно и просто сказать «в стихах». */
    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun Styles(f: Form) = FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { for (s in CardStyle.entries) FilterChip(f.style == s, { f.style = s }, { Text(s.title) }) }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun Birthdays(pick: (String) -> Unit) {
        var on by remember { mutableStateOf(CardBirthdays.on(this)) }
        var days by remember { mutableStateOf<List<CardBirthdays.Day>>(emptyList()) }
        fun turn(value: Boolean) { CardBirthdays.set(this, value); on = CardBirthdays.on(this) }
        val ask = rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()) { turn(CardBirthdays.allowed(this)); if (!on) toast("Без доступа к календарю напоминать не о чем") }
        LaunchedEffect(on) { days = if (on) withContext(Dispatchers.IO) { CardBirthdays.soon(this@CardsActivity, 30) } else emptyList() }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text("Напоминать о днях рождения")
                Text("Skaz смотрит в календарь раз в день и напоминает накануне и в сам день. Календарь остаётся на телефоне.", style = MaterialTheme.typography.bodySmall)
            }
            Switch(on, { v -> if (!v) turn(false) else ask.launch(listOfNotNull(android.Manifest.permission.READ_CALENDAR, if (Build.VERSION.SDK_INT >= 33) android.Manifest.permission.POST_NOTIFICATIONS else null).toTypedArray()) })
        }
        if (on && days.isEmpty()) Text("В ближайшие 30 дней дней рождения в календаре нет.", style = MaterialTheme.typography.bodySmall)
        if (days.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (d in days.take(8)) AssistChip({ pick(d.name) }, { Text(d.name + when (d.inDays) { 0 -> ", сегодня"; 1 -> ", завтра"; else -> ", через ${d.inDays} дн." }) })
        }
    }

    /** Живое поздравление: улучшить запись, не меняя голоса, или прочитать заново тем же голосом. */
    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun OwnCard(f: Form, mode: Mode, begin: (CardRequest, java.io.File?) -> Unit) {
        val small = MaterialTheme.typography.bodySmall
        val scope = rememberCoroutineScope()
        var progress by remember { mutableStateOf(-1f) }
        var busy by remember { mutableStateOf("") }
        var heard by remember { mutableStateOf(com.brahmadeo.supertonic.tts.asr.GigaAm.ready(this)) }
        var kind by remember { mutableStateOf(CardSpeaker.Kind.BOY) }
        var again by remember { mutableStateOf(false) }
        val video = mode == Mode.VIDEO
        val prefs = remember { getSharedPreferences("SupertonicPrefs", MODE_PRIVATE) }
        var retouch by remember { mutableStateOf(prefs.getBoolean("card_retouch", false)) }
        val recorder = remember { SampleRecorder(60) }
        DisposableEffect(Unit) { onDispose { recorder.stop = true } }
        fun work(label: String, job: suspend () -> Unit) = scope.launch {
            busy = label
            try { job() } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { toast((e as? CardProblem)?.message ?: (e as? com.brahmadeo.supertonic.tts.pocket.PocketCustomVoices.Failure)?.message ?: "Не получилось") }
            finally { busy = ""; progress = -1f }
        }
        suspend fun keep(file: java.io.File) = withContext(Dispatchers.IO) {
            val info = try { CardVideo.info(file) } catch (e: CardProblem) { file.delete(); throw e }
            if (info.seconds > CardTakeMaker.MAX_SECONDS) { file.delete(); throw CardProblem("Запись длиннее двух минут, возьмите покороче") }
            f.take?.delete(); f.take = file; f.takeInfo = info; f.takeFrom = mode
        }
        fun record() = work("Говорите") {
            com.brahmadeo.supertonic.tts.service.ReadingControls.pause(this)
            val pcm = withContext(Dispatchers.IO) { recorder.record { progress = it } } ?: throw CardProblem("Микрофон занят или недоступен")
            if (pcm.size < SampleRecorder.RATE) throw CardProblem("Слишком коротко")
            keep(CardStore.draft(this, "wav").also { withContext(Dispatchers.IO) { CardWav.write(it, pcm, SampleRecorder.RATE) } })
        }
        val microphone = rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { if (it) record() else toast("Без доступа к микрофону можно взять готовую запись") }
        fun copy(uri: android.net.Uri) = work("Копирую запись") {
            if (uri.scheme == "file") { keep(java.io.File(uri.path!!)); return@work }
            val type = contentResolver.getType(uri).orEmpty()
            val file = CardStore.draft(this, if (type.startsWith("video")) "mp4" else "m4a")
            withContext(Dispatchers.IO) { contentResolver.openInputStream(uri)?.use { i -> file.outputStream().use { o ->
                val b = ByteArray(1 shl 18); var n = 0L
                while (true) { val r = i.read(b); if (r < 0) break; n += r; if (n > 2_000_000_000L) { file.delete(); throw CardProblem("Файл больше двух гигабайт") }; o.write(b, 0, r) }
            } } ?: throw CardProblem("Файл не открылся") }
            keep(file)
        }
        val camera = rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r -> r.data?.data?.takeIf { r.resultCode == RESULT_OK }?.let { copy(it) } }
        fun shoot() = camera.launch(Intent(this, PrompterActivity::class.java).putExtra(PrompterActivity.TEXT, if (f.words == Words.FREE) "" else f.script))
        val brief = cardBrief(f.occasion, f.whom)
        suspend fun compose() { val facts = brief; f.script = withContext(Dispatchers.IO) { CardMaker.script(applicationContext, facts, f.style) } }
        val dictate = rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
            r.data?.getStringExtra("text")?.takeIf { r.resultCode == RESULT_OK }?.let { if (f.words == Words.WRITE) f.whom = (f.whom.trimEnd() + " " + it).trim().take(500) else f.script = (f.script.trimEnd() + " " + it).trim().take(3000) }
        }
        val pick = rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) copy(uri) }
        if (progress >= 0f) {
            Text("Говорите, до минуты"); LinearProgressIndicator({ progress }, Modifier.fillMaxWidth())
            if (f.words != Words.FREE && f.script.isNotBlank()) Text(f.script, style = MaterialTheme.typography.titleLarge)
            Button({ recorder.stop = true }) { Text("Готово") }
            return
        }
        if (busy.isNotEmpty()) { Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(24.dp)); Text(busy, Modifier.padding(start = 8.dp)) }; return }
        fun say() { if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) record() else microphone.launch(android.Manifest.permission.RECORD_AUDIO) }
        val take = f.take; val info = f.takeInfo
        if (take == null || info == null || f.takeFrom != mode) {
            if (mode == Mode.READY) {
                Text("Голос и картинка останутся настоящими, губы совпадут со словами. Skaz очистит звук, добавит музыку, а видео можно улучшить ретушью и другим фоном.", style = small)
                Button({ pick.launch(arrayOf("video/*", "audio/*", "application/ogg")) }, Modifier.fillMaxWidth().heightIn(min = 64.dp)) { Text("Выбрать видео или запись") }
                return
            }
            Text("1. Слова", style = MaterialTheme.typography.titleLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { for (w in Words.entries) FilterChip(f.words == w, { f.words = w }, { Text(w.title) }) }
            if (f.words == Words.WRITE) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { for (o in OCCASIONS) FilterChip(f.occasion == o, { f.occasion = if (f.occasion == o) "" else o }, { Text(o) }) }
                OutlinedTextField(f.whom, { f.whom = it.take(500) }, Modifier.fillMaxWidth(), label = { Text("Кого поздравить и что о нём сказать") }, placeholder = { Text("Бабушке Нине, она печёт лучшие пироги. Говорит внучка Соня, 8 лет") }, minLines = 2, maxLines = 6)
                Text("Чем больше расскажете о человеке, тем точнее слова. В готовое поздравление впишите имя.", style = small)
                Styles(f)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button({ work(if (f.style.rhymed) "Пишу и правлю, стихи занимают две-три минуты" else "Пишу поздравление") { compose() } }, enabled = brief.any { it.isLetterOrDigit() }) { Text(if (f.script.isBlank()) "Написать" else "Написать другое") }
                    OutlinedButton({ CardReady.next({ assets.open(CardReady.FILE) }, f.occasion, f.style, f.script)?.let { f.script = it } ?: toast("Сначала выберите повод") }) { Text("Взять готовое") }
                    OutlinedButton({ dictate.launch(Intent(this@CardsActivity, com.brahmadeo.supertonic.tts.asr.VoiceAskActivity::class.java).putExtra("dictate", true)) }) { Text("Надиктовать") }
                }
            }
            if (f.words == Words.MINE || f.words == Words.WRITE && f.script.isNotEmpty()) {
                OutlinedTextField(f.script, { f.script = it.take(3000) }, Modifier.fillMaxWidth(), label = { Text(if (f.words == Words.MINE) "Ваш текст" else "Слова, можно поправить") }, minLines = 3, maxLines = 16)
                if (f.words == Words.MINE) OutlinedButton({ dictate.launch(Intent(this@CardsActivity, com.brahmadeo.supertonic.tts.asr.VoiceAskActivity::class.java).putExtra("dictate", true)) }) { Text("Надиктовать") }
            }
            Text(if (f.words == Words.FREE) "Говорите своими словами, подсказки на экране не будет." else if (f.script.isBlank()) "Слова появятся на экране, когда будут готовы." else if (video) "Слова поедут по экрану под самой камерой." else "Слова будут перед глазами, пока вы говорите.", style = small)
            if (video) {
                Text("2. Вид", style = MaterialTheme.typography.titleLarge)
                Retouch(retouch) { retouch = it; prefs.edit().putBoolean("card_retouch", it).apply() }
                Rooms(f, null)
                Text("3. Съёмка", style = MaterialTheme.typography.titleLarge)
                Button({ shoot() }, Modifier.fillMaxWidth().heightIn(min = 64.dp)) { Text("● Снять на камеру", style = MaterialTheme.typography.titleMedium) }
                Text("Откроется камера, до двух минут. Ретушь и фон Skaz наложит после съёмки.", style = small)
            } else {
                Text("2. Запись", style = MaterialTheme.typography.titleLarge)
                Button({ say() }, Modifier.fillMaxWidth().heightIn(min = 64.dp)) { Text("● Записать голос", style = MaterialTheme.typography.titleMedium) }
                Text("До минуты. Потом можно послушать и записать ещё раз.", style = small)
            }
            return
        }
        Text((if (info.video) "Видео готово" else "Запись готова") + ", %d:%02d".format(info.seconds.toInt() / 60, info.seconds.toInt() % 60), style = MaterialTheme.typography.titleLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ runCatching { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(androidx.core.content.FileProvider.getUriForFile(this@CardsActivity, packageName + ".fileprovider", take), if (info.video) "video/mp4" else "audio/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }.onFailure { toast("Нет приложения, чтобы открыть запись") } }) { Text(if (info.video) "Посмотреть" else "Послушать") }
            OutlinedButton({ when (mode) { Mode.VIDEO -> shoot(); Mode.OWN -> say(); else -> pick.launch(arrayOf("video/*", "audio/*", "application/ogg")) } }) { Text(if (mode == Mode.READY) "Выбрать другое" else if (video) "Снять ещё раз" else "Записать ещё раз") }
            TextButton({ val old = f.take; f.take = null; f.takeInfo = null; scope.launch(Dispatchers.IO) { old?.delete() } }) { Text("Начать сначала") }
        }
        if (info.video) { Retouch(retouch) { retouch = it; prefs.edit().putBoolean("card_retouch", it).apply() }; Rooms(f, take) }
        Text("Музыка и звуки", style = MaterialTheme.typography.titleLarge)
        Under(f)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Text("Звуки в паузах", Modifier.weight(1f)); Switch(f.sounds, { f.sounds = it }) }
        if (f.words != Words.WRITE || mode == Mode.READY) OutlinedTextField(f.about, { f.about = it.take(500) }, Modifier.fillMaxWidth(), label = { Text("Кто и с чем поздравляет, если хотите") }, placeholder = { Text("Соня, 6 лет, поздравляет бабушку с днём рождения") }, maxLines = 4)
        if (!heard) {
            Text("Чтобы звуки встали по смыслу, нужно распознавание речи (${com.brahmadeo.supertonic.tts.asr.GigaAm.SIZE_MB} МБ, один раз, работает на телефоне, по-русски; английские названия тоже понимает). Без него добавится только музыка.", style = small)
            OutlinedButton({ work("Скачиваю распознавание речи") { com.brahmadeo.supertonic.tts.asr.GigaAm.download(applicationContext) { got, all -> busy = "Скачиваю распознавание речи, ${got * 100 / all.coerceAtLeast(1)} %" }; heard = com.brahmadeo.supertonic.tts.asr.GigaAm.ready(this) } }) { Text("Скачать распознавание речи") }
        }
        val title = if (info.video) "Видеопоздравление" else "Живое поздравление"
        Button({
            if (!full()) { begin(CardRequest(CardKind.GREETING, title, "", "", false, f.music, f.sounds, f.theme, (if (f.words == Words.WRITE && mode != Mode.READY) brief else f.about).ifBlank { if (f.words == Words.FREE || mode == Mode.READY) "" else f.script }.take(500), false, f.background, recording = "take", retouch = info.video && retouch, backdrop = if (info.video) f.room else ""), take)
            f.take = null; f.takeInfo = null; f.about = ""; f.room = ""; toast("Собираю, открытка появится в списке готовых") }
        }, Modifier.fillMaxWidth().heightIn(min = 64.dp)) { Text("Собрать открытку", style = MaterialTheme.typography.titleMedium) }
        if (!heard || video) return
        OutlinedButton({ again = !again }) { Text("Прочитать заново этим голосом") }
        if (again) {
            Text("Skaz возьмёт из записи образец голоса, уберёт запинки, допишет поздравление и прочитает его тем же голосом. Получится аудио: с губами на видео новый голос не совпадёт. Записывайте тех, кто согласен.", style = small)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { for (k in CardSpeaker.Kind.entries) FilterChip(kind == k, { kind = k }, { Text(k.label) }) }
            if (!com.brahmadeo.supertonic.tts.books.BookVoiceCatalog.ready(this, com.brahmadeo.supertonic.tts.utils.AssetManager.POCKET_MODEL)) Text("Нужна модель Shtorm: её можно скачать в «Собрать вручную», кнопка «Сделать образец голоса».", style = small)
            else Button({ if (!full()) work("Слушаю голос") {
                val custom = com.brahmadeo.supertonic.tts.pocket.PocketCustomVoices
                val (voice, words) = withContext(Dispatchers.Default) {
                    val clip = custom.piece(custom.analyse(this@CardsActivity, android.net.Uri.fromFile(take)), com.brahmadeo.supertonic.tts.pocket.PocketVoicePrep.PART_AUTO)
                    val words = CardTakeMaker.text(this@CardsActivity, take) { false }.ifEmpty { throw CardProblem("Слова разобрать не удалось") }
                    com.brahmadeo.supertonic.tts.books.BookVoiceRef(com.brahmadeo.supertonic.tts.utils.AssetManager.POCKET_MODEL, custom.saveCard(this@CardsActivity, clip)).key to words
                }
                begin(CardRequest(CardKind.GREETING, "Поздравление моим голосом", "", "", false, f.music, f.sounds, f.theme, CardWriting.again(words, f.about), true, f.background, listOf(CardPerson("Автор", kind, voice))), null)
                toast("Собираю. Открытка появится в списке готовых.")
            } }) { Text("Собрать этим голосом") }
        }
    }

    @Composable
    private fun Retouch(on: Boolean, change: (Boolean) -> Unit) = Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) { Text("Лёгкая ретушь"); Text("Кожа чуть ровнее и светлее, черты лица не меняются. Сборка идёт дольше.", style = MaterialTheme.typography.bodySmall) }
        Switch(on, change)
    }

    /** Другой фон за человеком: картинки на выбор, своя картинка и один кадр на пробу. */
    @Composable
    private fun Rooms(f: Form, /** null: ещё не снято, примерить не на чем. */ take: java.io.File?) {
        val small = MaterialTheme.typography.bodySmall; val scope = rememberCoroutineScope()
        var ready by remember { mutableStateOf(CardMatte.ready(this)) }
        var percent by remember { mutableIntStateOf(-1) }
        var version by remember { mutableIntStateOf(0) }
        var shot by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
        var wrong by remember { mutableStateOf(false) }
        val picture = rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) scope.launch {
                try { withContext(Dispatchers.IO) { CardMatte.keepOwn(this@CardsActivity, uri) }; version++; f.room = CardMatte.OWN }
                catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { toast("Картинка не открылась") }
            }
        }
        LaunchedEffect(f.room, version, take, ready) {
            shot = null; wrong = false
            if (take != null && f.room.isNotEmpty() && ready) try { shot = withContext(Dispatchers.Default) { CardMatte.preview(this@CardsActivity, take, f.room) } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { android.util.Log.w("Cards", "preview: ${e.javaClass.simpleName} ${e.message}"); wrong = true }
        }
        Text("Фон за вами"); Text("Вместо вашей комнаты. Зелёный экран не нужен.", style = small)
        if (!ready) {
            if (percent >= 0) { Text("Скачиваю, $percent %", style = small); LinearProgressIndicator({ percent / 100f }, Modifier.fillMaxWidth()) }
            else OutlinedButton({ percent = 0; scope.launch {
                try { withContext(Dispatchers.IO) { CardMatte.download(applicationContext) { percent = it } }; ready = true } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { toast("Не скачалось, проверьте интернет") } finally { percent = -1 }
            } }) { Text("Скачать замену фона (${CardMatte.SIZE_MB} МБ, один раз)") }
            return
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(f.room.isEmpty(), { f.room = "" }, { Text("Свой") })
            for ((key, label) in CardMatte.ROOMS) Column(Modifier.width(84.dp).clickable(onClickLabel = "Выбрать фон") { f.room = key }, horizontalAlignment = Alignment.CenterHorizontally) {
                val image = remember(key) { runCatching { assets.open("card_rooms/${key}_p.webp").use { android.graphics.BitmapFactory.decodeStream(it, null, android.graphics.BitmapFactory.Options().apply { inSampleSize = 4 }) }?.asImageBitmap() }.getOrNull() }
                val shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp)
                if (image != null) androidx.compose.foundation.Image(image, label, Modifier.size(76.dp, 120.dp).clip(shape).border(if (f.room == key) 3.dp else 0.dp, if (f.room == key) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color.Transparent, shape), contentScale = androidx.compose.ui.layout.ContentScale.Crop)
                Text(label, style = small, textAlign = androidx.compose.ui.text.style.TextAlign.Center, color = if (f.room == key) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
            }
            FilterChip(f.room == CardMatte.OWN, { picture.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly)) }, { Text("Своя картинка") })
        }
        if (f.room.isEmpty()) return
        if (take == null) { Text("Лучше всего выходит, когда вы хорошо освещены и стоите не вплотную к стене.", style = small); return }
        val seen = shot
        if (seen != null) androidx.compose.foundation.Image(seen.asImageBitmap(), "Кадр вашего видео на новом фоне", Modifier.fillMaxWidth().heightIn(max = 360.dp))
        else Text(if (wrong) "Показать пробный кадр не получилось" else "Примеряю фон…", style = small)
        Text("Это один кадр на пробу. Сборка с новым фоном идёт дольше. Лучше всего выходит, когда вы хорошо освещены и стоите не вплотную к стене.", style = small)
    }

    /** Одна фраза голосом или текстом, остальное делает Skaz. */
    @Composable
    private fun QuickCard(f: Form, begin: (CardRequest) -> Unit) {
        val small = MaterialTheme.typography.bodySmall
        var me by remember { mutableStateOf(CardStore.me(this)) }
        var about by remember { mutableStateOf(false) }
        fun make(phrase: String) {
            if (phrase.none { it.isLetterOrDigit() }) return
            if (!CardJobs.ready(this)) return toast("Сначала скачайте модель озвучки на главном экране")
            if (full()) { f.phrase = phrase; return }
            begin(quickCard(phrase, me, f.style.takeIf { it != CardStyle.PLAIN } ?: CardStyle.heard(phrase))); f.phrase = ""; toast("Готово, собираю. Открытка появится в списке готовых.")
        }
        val dictate = rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
            r.data?.getStringExtra("text")?.takeIf { r.resultCode == RESULT_OK }?.let(::make)
        }
        Text("Скажите одной фразой, кого и с чем поздравить. Текст, голос, музыку и звуки Skaz подберёт сам.", style = small)
        Styles(f)
        Button({ dictate.launch(Intent(this, com.brahmadeo.supertonic.tts.asr.VoiceAskActivity::class.java).putExtra("dictate", true)) }, Modifier.fillMaxWidth()) { Text("Сказать") }
        OutlinedTextField(f.phrase, { f.phrase = it.take(CardWriting.MAX_FACTS - 100) }, Modifier.fillMaxWidth(), label = { Text("Или напишите") },
            placeholder = { Text("Поздравь Сашу, моего друга, с днём рождения") }, minLines = 2, maxLines = 6)
        Button({ make(f.phrase) }, enabled = f.phrase.any { it.isLetterOrDigit() }) { Text("Сделать открытку") }
        TextButton({ about = !about }) { Text("От кого: ${me?.let { "${it.name}, ${it.kind.label}" } ?: "не указано"}") }
        if (about) {
            Text("Запомнится для быстрых поздравлений. Можно указать имя и пол, выбрать голос или записать свой.", style = small)
            val p = me
            if (p == null) OutlinedButton({ me = CardPerson("Я", CardSpeaker.Kind.WOMAN).also { CardStore.setMe(this, it) } }) { Text("Указать") }
            else CardPeople(listOf(p), { list -> me = list.firstOrNull(); CardStore.setMe(this, me) }, "ru", trying, ::listen, null, single = true)
        }
        Birthdays { f.phrase = CardBirthdays.phrase(it) }
        Text("Просьба уходит в вашу облачную LLM. Готовый текст можно поправить кнопкой «Изменить» и собрать заново.", style = small)
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun NewCard(f: Form, begin: (CardRequest) -> Unit) {
        val scope = rememberCoroutineScope()
        var job by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
        var cues by remember { mutableStateOf(false) }
        var voices by remember { mutableStateOf(false) }
        val small = MaterialTheme.typography.bodySmall
        fun cloud(work: (LlmProviders.CloudCancellation) -> Unit) {
            val stop = LlmProviders.CloudCancellation()
            job = scope.launch {
                try { runInterruptible(Dispatchers.IO) { work(stop) } }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { toast((e as? CardProblem)?.message ?: "Не получилось") }
            }.also { j -> j.invokeOnCompletion { stop.cancel(); job = null } }
        }
        val dictate = rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
            r.data?.getStringExtra("text")?.takeIf { r.resultCode == RESULT_OK }?.let { f.facts = (f.facts.trimEnd() + " " + it).trim().take(CardWriting.MAX_FACTS) }
        }
        /** Голос всегда открывает новую метку: он начинает реплику. */
        fun insertVoice(label: String) {
            val v = f.text; val at = v.selection.max.coerceIn(0, v.text.length); val head = v.text.substring(0, at)
            val put = head + (if (head.isEmpty() || head.last().isWhitespace()) "" else " ") + "[голос: $label] "
            f.text = TextFieldValue(put + v.text.substring(at), TextRange(put.length))
        }
        fun insert(label: String) {
            val v = f.text; val at = v.selection.max.coerceIn(0, v.text.length); val head = v.text.substring(0, at)
            // Курсор сразу за меткой: новый звук добавляется в неё и прозвучит вместе с прежними.
            val put = if (Regex("\\[[^\\[\\]\\n]+] ?$").containsMatchIn(head)) head.trimEnd().dropLast(1) + " + $label] " else "$head[$label] "
            f.text = TextFieldValue(put + v.text.substring(at), TextRange(put.length))
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { for (k in CardKind.entries) FilterChip(f.kind == k, { f.kind = k }, { Text(k.title) }) }
        Text(when (f.kind) {
            CardKind.TALE -> "Сказка просто читается одним голосом под тихую музыку, без звуков."
            CardKind.TOAST, CardKind.GREETING -> "Нейросеть поймёт повод и расставит подходящие звуки: на Рождество бубенцы, на юбилей фанфары, на свадьбу колокола."
            CardKind.TEXT -> "Нейросеть подберёт звуки к тому, о чём говорится в тексте."
        }, style = small)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!f.writing, { f.writing = false }, { Text("Готовый текст") }); FilterChip(f.writing, { f.writing = true }, { Text("Написать за меня") })
        }
        if (f.writing) {
            Text("Напишите или надиктуйте своими словами:\n• от кого: ваше имя, возраст и пол, а если поздравляете вместе — про каждого;\n• кому и по какому поводу;\n• что обязательно сказать: общие истории, увлечения, пожелания, шутки.\n" +
                "По полу и возрасту Skaz подберёт голоса. Точнее: добавьте людей в «Кто говорит» и напишите каждому, что сказать.", style = small)
            OutlinedTextField(f.facts, { f.facts = it.take(CardWriting.MAX_FACTS) }, Modifier.fillMaxWidth(), label = { Text("Коротко: кому, повод, что важно") },
                placeholder = { Text("Я Марина, 35 лет, со мной муж Олег и дочка Соня, ей 8. Дяде Вите 60 лет, юбилей. Он любит рыбалку и научил Соню плавать. Желаем здоровья и большого улова") }, minLines = 4, maxLines = 10)
            OutlinedButton({ dictate.launch(Intent(this@CardsActivity, com.brahmadeo.supertonic.tts.asr.VoiceAskActivity::class.java).putExtra("dictate", true)) }) { Text("Надиктовать") }
            if (f.kind != CardKind.TALE) { Text("В какой форме", style = small); Styles(f); People(f, null) }
            if (job != null) Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(24.dp)); TextButton({ job?.cancel() }) { Text("Остановить") } }
            else Button({ val kind = f.kind; val facts = f.facts; val voices = f.voices; val people = f.people; val style = if (kind == CardKind.TALE) CardStyle.PLAIN else f.style
                cloud { stop -> val (title, text) = CardMaker.write(this@CardsActivity, kind, facts, voices || people.isNotEmpty() || style == CardStyle.RADIO, stop, people, style); if (f.theme.isEmpty()) f.theme = style.music; if (title.isNotEmpty()) f.title = title; f.text = TextFieldValue(text); f.writing = false }
            }, enabled = f.facts.any { it.isLetterOrDigit() }) { Text("Написать") }
            Text("Текст откроется здесь же: его можно поправить до сборки. Факты уходят в вашу облачную LLM.", style = small)
            return
        }
        OutlinedTextField(f.title, { f.title = it.take(80) }, Modifier.fillMaxWidth(), label = { Text("Название") }, singleLine = true)
        OutlinedTextField(f.text, { f.text = if (it.text.length > CardText.MAX_CHARS) f.text else it }, Modifier.fillMaxWidth(), label = { Text("Текст") }, minLines = 3, maxLines = 14)
        val marked = remember(f.text.text) { CardScript.of(f.text.text).marked }
        val language = remember(f.text.text) { CardLanguage.of(f.text.text) }
        if (f.kind != CardKind.TALE) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (job != null) { CircularProgressIndicator(Modifier.size(24.dp)); TextButton({ job?.cancel() }) { Text("Остановить") } }
                else if (!marked) OutlinedButton({ val kind = f.kind; val text = f.text.text; val people = f.people; val voices = (f.voices || people.isNotEmpty()) && CardScript.of(text).voices.all { it == null }
                    cloud { stop -> val m = CardMaker.mark(this@CardsActivity, kind, text, stop, voices = voices, people = people) ?: throw CardProblem("Облачная LLM не ответила")
                        if (m.text != text) f.text = TextFieldValue(m.text) else throw CardProblem("Нейросеть решила, что звуки здесь не к месту") }
                }, enabled = f.text.text.any { it.isLetterOrDigit() }) { Text("Расставить звуки") }
                OutlinedButton({ cues = !cues }) { Text(if (cues) "Скрыть звуки" else "Вставить звук") }
            }
            if (cues) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { for (label in CardCue.entries.map { it.label }) AssistChip({ insert(label) }, { Text(label) }) }
            Text("Метка в квадратных скобках — это звук, вслух она не читается. Несколько звуков через «+» звучат вместе. " +
                if (marked) "" else "Без меток Skaz расставит их сам при сборке.", style = small)
        }
        if (f.kind != CardKind.TALE) {
            People(f, ::insertVoice)
            // Голоса раздала нейросеть: каждому можно дать другой голос или записать образец.
            val more = remember(f.text.text, f.people) { CardScript.of(f.text.text).voices.filterNotNull().distinct().filter { s -> f.people.none { it.speaker == s } } }
            if (more.isNotEmpty()) OutlinedButton({
                f.people = (f.people + more.map { CardPerson(it.label, it.kind ?: CardPerson.guess(it.name)) }).take(CardPerson.MAX)
            }) { Text("Настроить голоса из текста: ${more.joinToString(", ") { it.label }}") }
        }
        var tones by remember { mutableStateOf(false) }
        if (f.kind != CardKind.TALE) {
            OutlinedButton({ tones = !tones }) { Text(if (tones) "Скрыть интонации" else "Вставить интонацию") }
            if (tones) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { for (t in CardTone.entries) AssistChip({ insert(t.label) }, { Text(t.label) }) }
                Text("Инструкция для голоса, ставится перед предложением. Fish Audio меняет интонацию, голоса телефона — только темп и громкость.", style = small)
            }
        }
        val main = remember(f.text.text) { CardScript.of(f.text.text).voices.let { v -> v.isEmpty() || v.any { it == null } } }
        if (main && f.people.isEmpty() || f.kind == CardKind.TALE) OutlinedButton({ voices = true }) { Text((if (f.kind == CardKind.TALE) "Голос: " else "Основной голос: ") + f.voiceTitle) }
        if (f.text.text.isNotBlank()) Text("Язык текста: ${CardLanguage.names[language]}", style = small)
        if (voices) VoiceDialog(language, f.voice, { voices = false }, trying, ::listen) { key, title -> f.voice = key; f.voiceTitle = title; voices = false }
        Under(f)
        Button(enabled = job == null && f.text.text.any { it.isLetterOrDigit() }, onClick = {
            if (!CardJobs.ready(this)) toast("Сначала скачайте модель озвучки на главном экране")
            else if (!full()) {
                val request = CardRequest.of(org.json.JSONObject().put("kind", f.kind.key).put("title", f.title).put("text", f.text.text).put("voice", f.voice)
                    .put("voices", f.voices).put("roles", f.voices && f.voice.isEmpty() && f.people.isEmpty())
                    .put("people", org.json.JSONArray(f.people.map { it.json() })).put("music", f.music).put("background", f.background).put("music_hint", f.theme))
                begin(request)
                f.title = ""; f.text = TextFieldValue(""); f.facts = ""; f.people = emptyList()
            }
        }) { Text("Собрать") }
        Text("Музыка — записи Кевина Маклеода, скачивается нужная (2–4 МБ). Звуки берутся из включённого в «Фоновой музыке»; авторы записаны в свойствах файла. Текст для подбора звуков уходит в вашу облачную LLM, если она настроена; у сказки не уходит.", style = small)
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun Under(f: Form) {
        val small = MaterialTheme.typography.bodySmall
        Text("Под голосом", style = small)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(f.music, { f.music = !f.music }, { Text("Музыка") })
            FilterChip(f.background, { f.background = !f.background }, { Text("Долгий фон") })
        }
        Text(if (f.background && !f.music) "Вместо музыки звучит место: гости, камин, зимняя улица. Записи берутся из базы звуков и интернета." else
            if (f.background) "Фон тихо звучит вместе с музыкой." else if (f.music) "Только музыка." else "Только голос и звуки меток.", style = small)
        if (f.music) {
            var list by remember { mutableStateOf(false) }
            OutlinedButton({ list = !list }) { Text("Музыка: ${CardTheme.of(f.theme)?.label ?: f.theme.ifEmpty { "по поводу" }}") }
            if (list) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(f.theme.isEmpty(), { f.theme = ""; list = false }, { Text("по поводу") })
                for (t in CardTheme.entries) FilterChip(f.theme == t.key, { f.theme = t.key; list = false }, { Text(t.label) })
            }
        }
    }

    @Composable
    private fun People(f: Form, insert: ((String) -> Unit)?) {
        CardPeople(f.people, { f.people = it }, CardLanguage.of(f.text.text), trying, ::listen, insert)
        if (f.people.isEmpty()) VoicesSwitch(f)
    }

    @Composable
    private fun VoicesSwitch(f: Form) = Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text("Несколько голосов")
            Text("Нейросеть раздаст слова разным людям. Метки голосов видны в тексте, их можно менять.", style = MaterialTheme.typography.bodySmall)
        }
        Switch(f.voices, { f.voices = it })
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun FishSection() {
        val ctx = this
        val scope = rememberCoroutineScope()
        var on by remember { mutableStateOf(FishAudio.enabled(ctx)) }
        var saved by remember { mutableStateOf(FishAudio.hasKey(ctx)) }
        var key by remember { mutableStateOf("") }
        var model by remember { mutableStateOf(FishAudio.model(ctx)) }
        var note by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        fun load(fresh: String?) = scope.launch {
            busy = true; note = "Проверяю ключ…"
            runCatching { withContext(Dispatchers.IO) {
                FishAudio.voices(ctx, fresh ?: FishAudio.key(ctx), "ru").also { if (fresh != null) FishAudio.saveKey(ctx, fresh) }
            } }.onSuccess { if (fresh != null) { saved = true; key = "" }; note = "Ключ работает" }
                .onFailure { note = (it as? FishAudio.Problem)?.message ?: "Нет связи с Fish Audio" }
            busy = false
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text("Облачный голос Fish Audio")
                Text("Читает открытки вместо голоса Skaz. Нужен свой ключ и интернет. Текст открытки уходит на fish.audio.", style = MaterialTheme.typography.bodySmall)
            }
            Switch(on, { on = it; FishAudio.setEnabled(ctx, it) })
        }
        if (!on) return
        OutlinedTextField(key, { key = it.trim() }, Modifier.fillMaxWidth(), label = { Text(if (saved) "Ключ сохранён, можно вписать другой" else "API-ключ Fish Audio") },
            singleLine = true, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (key.isNotEmpty()) Button({ load(key) }, enabled = !busy) { Text("Проверить и сохранить") }
            else if (saved) {
                OutlinedButton({ load(null) }, enabled = !busy) { Text("Проверить ключ") }
                TextButton({ FishAudio.saveKey(ctx, ""); saved = false; note = "Ключ удалён" }, enabled = !busy) { Text("Удалить ключ") }
            }
        }
        if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall)
        if (!saved) return
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (m in FishAudio.Model.entries) FilterChip(model == m, { model = m; FishAudio.setModel(ctx, m) }, { Text(m.title) })
        }
        Text("Бесплатные модели даны для личного, некоммерческого использования, сервис может их ограничить. Если он откажет, открытку прочитает голос Skaz. " +
            "Голос выбирается ниже, в новой открытке.", style = MaterialTheme.typography.bodySmall)
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun CardRow(card: Card, live: CardJobs.Live, again: () -> Unit, edit: () -> Unit, remove: () -> Unit) {
        val state = CardJobs.state(card)
        val working = state == "running" || state == CardStore.QUEUED
        androidx.compose.material3.Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(card.request.title, style = MaterialTheme.typography.titleMedium)
            Text(when (state) {
                "running" -> "${live.stage}, ${live.percent} %"
                CardStore.QUEUED -> "Ждёт очереди"
                CardStore.DONE -> "${card.request.kind.title}, %d:%02d".format(card.seconds / 60, card.seconds % 60)
                CardStore.CANCELLED -> "Остановлено"
                else -> card.error.ifEmpty { "Сборка прервалась" }
            }, style = MaterialTheme.typography.bodySmall)
            if (state == "running") LinearProgressIndicator(progress = { live.percent / 100f }, modifier = Modifier.fillMaxWidth())
            if (state == CardStore.DONE) {
                for (note in card.notes) Text(note, style = MaterialTheme.typography.bodySmall)
                if (card.sampleVoice) Text("Голос сделан по образцу, об этом сказано в конце записи.", style = MaterialTheme.typography.bodySmall)
                if (card.credits.isNotEmpty()) Text("Звуки: " + card.credits.joinToString("; "), style = MaterialTheme.typography.bodySmall)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state == CardStore.DONE) {
                    FilledTonalButton({ if (playing == card.id) stop() else play(card) }) { Text(if (playing == card.id) "Остановить" else if (card.video) "Посмотреть" else "Прослушать") }
                    Button({ share(card) }) { Text("Поделиться") }
                    Button({ keep(card) }) { Text("Сохранить") }
                }
                if (working) OutlinedButton({ CardJobs.cancel(this@CardsActivity, card.id) }) { Text("Остановить") }
                else { OutlinedButton({ if (playing == card.id) stop(); again() }) { Text("Переделать") }; if (card.request.recording.isEmpty()) OutlinedButton(edit) { Text("Изменить") }; TextButton(remove) { Text("Удалить") } }
            }
        } }
    }
}

private const val TRIAL = "Дорогие мои, с праздником! Желаю вам радости, здоровья и весёлых встреч!"
