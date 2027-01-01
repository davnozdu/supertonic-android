package com.brahmadeo.supertonic.tts.cards

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.brahmadeo.supertonic.tts.books.BookVoiceCatalog
import com.brahmadeo.supertonic.tts.books.BookVoiceRef
import com.brahmadeo.supertonic.tts.pocket.PocketCustomVoices
import com.brahmadeo.supertonic.tts.pocket.PocketDownload
import com.brahmadeo.supertonic.tts.pocket.PocketVoicePrep
import com.brahmadeo.supertonic.tts.service.ReadingControls
import com.brahmadeo.supertonic.tts.utils.AssetManager
import com.brahmadeo.supertonic.tts.utils.ModelContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** «Кто говорит»: участники записи, их голоса и образцы. [insert] ставит метку голоса в текст; null — текста ещё нет. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CardPeople(people: List<CardPerson>, change: (List<CardPerson>) -> Unit, language: String, playing: String, listen: (String) -> Unit, insert: ((String) -> Unit)?, /** Только один человек: от кого быстрое поздравление. */ single: Boolean = false) {
    val small = MaterialTheme.typography.bodySmall
    val ctx = LocalContext.current
    var picking by remember { mutableStateOf<Int?>(null) }
    var recording by remember { mutableStateOf<Int?>(null) }
    var editing by remember { mutableStateOf<Int?>(null) }
    fun set(i: Int, p: CardPerson) = change(people.toMutableList().also { it[i] = p })
    if (!single) Text("Кто говорит", style = MaterialTheme.typography.titleMedium)
    if (!single) Text(if (people.isEmpty()) "Добавьте людей, и каждый получит свой голос: готовый или по образцу, записанному прямо здесь. Если никого не добавить, нейросеть раздаст голоса сама."
        else "Нейросеть раздаст слова этим людям. Самому: поставьте курсор перед словами и нажмите «Вставить в текст».", style = small)
    people.forEachIndexed { i, p ->
        androidx.compose.material3.Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val sample = p.voice.substringAfter("::").let(PocketCustomVoices::isCard)
            Text(p.name, style = MaterialTheme.typography.titleSmall)
            val title = remember(p.voice) { if (p.voice.isEmpty()) "подберётся сам" else if (sample) "свой образец" else if (p.voice.startsWith(FishAudio.PREFIX)) p.title.ifEmpty { "Fish Audio" } else BookVoiceCatalog.label(ctx, p.voice) }
            Text("${p.kind.label}, голос: $title", style = small)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ recording = i }) { Text(if (sample) "Записать заново" else "Сделать образец голоса") }
                OutlinedButton({ picking = i }) { Text("Выбрать голос") }
                if (p.voice.isNotEmpty()) OutlinedButton({ listen(p.voice) }) { Text(if (playing == p.voice) "Остановить" else "Проба") }
                if (insert != null) OutlinedButton({ insert(p.name) }) { Text("Вставить в текст") }
                TextButton({ editing = i }) { Text("Имя и пол") }
                TextButton({ change(people - p) }) { Text("Убрать") }
            }
            if (!single) OutlinedTextField(p.note, { set(i, p.copy(note = it.take(300))) }, Modifier.fillMaxWidth(), label = { Text("Что и как говорит (необязательно)") },
                placeholder = { Text("весело, вспоминает рыбалку, в конце кричит «Ура!»") }, maxLines = 3)
        } }
    }
    if (!single && people.size < CardPerson.MAX) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (name in listOf("Мама", "Папа", "Ребёнок", "Бабушка", "Дедушка", "Друг", "Подруга")) AssistChip({
            val free = CardPerson.free(name, people); change(people + CardPerson(free, CardPerson.guess(name)))
        }, { Text("+ $name") })
        AssistChip({ change(people + CardPerson(CardPerson.free("Гость", people), CardSpeaker.Kind.MAN)); editing = people.size }, { Text("+ Другое имя") })
    }
    picking?.let { i -> people.getOrNull(i)?.let { p -> VoiceDialog(language, p.voice, { picking = null }, playing, listen) { key, title -> set(i, p.copy(voice = key, title = if (key.isEmpty()) "" else title)); picking = null } } }
    recording?.let { i -> people.getOrNull(i)?.let { p -> SampleDialog(p.name, { recording = null }) { set(i, p.copy(voice = it, title = "")); recording = null } } }
    editing?.let { i -> people.getOrNull(i)?.let { p ->
        var name by remember(i) { mutableStateOf(p.name) }; var kind by remember(i) { mutableStateOf(p.kind) }
        val clean = CardPerson.clean(name); val speaker = CardSpeaker.of("голос: $clean")
        val busy = people.withIndex().any { (n, x) -> n != i && x.speaker == speaker }
        AlertDialog({ editing = null }, title = { Text("Кто это") }, text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(name, { name = it.take(30) }, label = { Text("Имя") }, singleLine = true)
            if (busy) Text("Такое имя уже есть", style = small)
            Text("По этому подбирается готовый голос", style = small)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { for (k in CardSpeaker.Kind.entries) FilterChip(kind == k, { kind = k }, { Text(k.label) }) }
        } }, confirmButton = { TextButton({ set(i, p.copy(name = clean, kind = kind)); editing = null }, enabled = speaker != null && !busy) { Text("Готово") } },
            dismissButton = { TextButton({ editing = null }) { Text("Отмена") } })
    } }
}

/** Запись образца: человек читает весёлую фразу 10 секунд. Голос сохраняется только для этой открытки. */
@Composable
private fun SampleDialog(name: String, onDismiss: () -> Unit, onReady: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var ready by remember { mutableStateOf(BookVoiceCatalog.ready(ctx, AssetManager.POCKET_MODEL)) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var draft by remember { mutableStateOf<PocketCustomVoices.Draft?>(null) }
    var progress by remember { mutableStateOf(-1f) }
    val recorder = remember { SampleRecorder() }
    DisposableEffect(Unit) { onDispose { recorder.stop = true } }
    fun take(work: suspend () -> PocketCustomVoices.Draft) = scope.launch {
        busy = true; status = ""; draft = null
        try { draft = work() } catch (e: CancellationException) { throw e }
        catch (e: PocketCustomVoices.Failure) { status = "Не получилось: ${e.message}" } catch (e: Exception) { status = "Не удалось записать. Попробуйте ещё раз." }
        finally { busy = false; progress = -1f }
    }
    fun record() = take {
        ReadingControls.pause(ctx)
        val pcm = withContext(Dispatchers.IO) { recorder.record { progress = it } } ?: throw PocketCustomVoices.Failure("микрофон занят или недоступен")
        withContext(Dispatchers.Default) { PocketCustomVoices.analyse(name, pcm, SampleRecorder.RATE) }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) record() else status = "Без доступа к микрофону можно выбрать готовую запись" }
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) take { withContext(Dispatchers.Default) { PocketCustomVoices.analyse(ctx, uri) } } }
    val piece = remember(draft) { draft?.let { runCatching { PocketCustomVoices.piece(it, PocketVoicePrep.PART_AUTO) } } }
    AlertDialog({ if (!busy) onDismiss() }, title = { Text("Образец голоса: $name") }, text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val small = MaterialTheme.typography.bodySmall
        if (!PocketDownload.supported()) { Text("Shtorm не работает на этом телефоне: нужен 64-битный процессор ARM."); return@Column }
        if (!ready) {
            Text("По образцу читает модель Shtorm, её нужно скачать один раз.")
            Button(enabled = !busy, onClick = { busy = true; scope.launch {
                status = try {
                    AssetManager.download(ModelContext(ctx, AssetManager.POCKET_MODEL)) { text, _ -> scope.launch { status = text } }
                    ready = BookVoiceCatalog.ready(ctx, AssetManager.POCKET_MODEL); if (ready) "" else "Модель скачана не полностью. Попробуйте ещё раз."
                } catch (e: CancellationException) { throw e } catch (e: Exception) { "Не удалось скачать Shtorm. Проверьте интернет." } finally { busy = false }
            } }) { Text("Скачать Shtorm, около 450 МБ") }
            if (status.isNotEmpty()) Text(status, style = small)
            return@Column
        }
        Text("Прочитайте вслух в тихой комнате, весело, как на празднике. Какое настроение в образце, таким голос и прозвучит:")
        Text(PHRASE, style = MaterialTheme.typography.titleMedium)
        if (progress >= 0f) {
            LinearProgressIndicator({ progress }, Modifier.fillMaxWidth())
            OutlinedButton({ recorder.stop = true }) { Text("Готово, хватит") }
        } else if (busy) Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(24.dp)); Text("Обрабатываю…", Modifier.padding(start = 8.dp)) }
        else {
            Button({ if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) record() else permission.launch(Manifest.permission.RECORD_AUDIO) }) {
                Text(if (draft == null) "Записать, 12 секунд" else "Записать ещё раз") }
            TextButton({ file.launch(arrayOf("audio/*", "application/ogg", "video/mp4")) }) { Text("Взять готовую запись") }
        }
        if (status.isNotEmpty()) Text(status, style = small)
        draft?.let { d ->
            piece?.fold({ Text("Записано %.0f с речи.".format(PocketVoicePrep.seconds(it)), style = small) }, { Text("Не подходит: ${it.message}. Запишите ещё раз.", style = small) })
            for (note in PocketCustomVoices.notes(d, piece?.getOrNull())) Text(note, style = small)
        }
        Text("Записывайте тех, кто согласен. Образец остаётся на телефоне, в общий список голосов не попадает и удаляется вместе с открыткой. " +
            "В конце записи прозвучит короткая фраза, что голос создан программой. Читает только по-русски.", style = small)
    } }, confirmButton = { TextButton(enabled = !busy && piece?.isSuccess == true, onClick = {
        runCatching { PocketCustomVoices.saveCard(ctx, piece!!.getOrThrow()) }.onSuccess { onReady(BookVoiceRef(AssetManager.POCKET_MODEL, it).key) }.onFailure { status = "Образец не сохранён" }
    }) { Text("Взять этот голос") } }, dismissButton = { TextButton({ recorder.stop = true; onDismiss() }) { Text("Отмена") } })
}

private const val PHRASE = "Привет, мои дорогие! С праздником вас! Желаю радости, крепкого здоровья и побольше весёлых встреч. Обнимаю крепко-крепко и жду в гости!"

/** Микрофон без обработки, 12 секунд или до «Хватит». */
internal class SampleRecorder(private val seconds: Int = 12) {
    @Volatile var stop = false
    @Suppress("MissingPermission")
    fun record(progress: (Float) -> Unit): FloatArray? {
        stop = false
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = try { AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE)) } catch (_: Exception) { return null }
        if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); return null }
        val out = FloatArray(RATE * seconds); val chunk = ShortArray(RATE / 20); var n = 0
        try {
            r.startRecording(); progress(0f)
            while (!stop && n < out.size) {
                val got = r.read(chunk, 0, chunk.size); if (got <= 0) break
                for (i in 0 until minOf(got, out.size - n)) out[n++] = chunk[i] / 32768f
                progress(n.toFloat() / out.size)
            }
        } finally { runCatching { r.stop() }; r.release() }
        return out.copyOf(n)
    }
    companion object { const val RATE = 44_100 }
}
