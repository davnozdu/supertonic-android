package com.brahmadeo.supertonic.tts.cards

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.brahmadeo.supertonic.tts.ui.theme.SupertonicTheme
import kotlinx.coroutines.delay

/** Съёмка видеопоздравления: Full HD, фронтальная камера. Текст (если он есть) едет под самым объективом, и взгляд остаётся в камере.
 * Видео пишется сразу в галерею (Movies/Skaz); экран возвращает его адрес. */
@SuppressLint("UnsafeOptInUsageError")
class PrompterActivity : ComponentActivity() {
    private enum class Stage { WAIT, COUNT, RECORD, SAVE }
    private var stage by mutableStateOf(Stage.WAIT)
    private var front by mutableStateOf(true)
    private var seconds by mutableIntStateOf(0)
    private var capture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var allowed by mutableStateOf(false)
    private var problem by mutableStateOf("")
    /** Громкость микрофона 0..1 и беда с ним: о немом видео лучше узнать сразу, а не после съёмки. */
    private var loud by mutableFloatStateOf(0f)
    private var mute by mutableStateOf(false)
    private var light by mutableStateOf(false)
    private var camera: androidx.camera.core.Camera? = null
    private var focus: android.media.AudioFocusRequest? = null
    private val ask = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { allowed = granted(); if (!allowed) problem = "Без доступа к камере и микрофону снять видео нельзя. Разрешите их в настройках телефона или снимите обычной камерой и возьмите готовую запись." }
    private fun granted() = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO).all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(); window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        allowed = granted(); if (!allowed) ask.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
        val text = intent.getStringExtra(TEXT).orEmpty().trim()
        setContent { SupertonicTheme { Screen(text) } }
    }
    /** Доступ могли дать в настройках телефона. */
    override fun onResume() { super.onResume(); if (!allowed && granted()) { allowed = true; problem = "" } }
    /** Звонок или уход с экрана: снятое до этого сохраняется. */
    override fun onDestroy() { quiet(false); super.onDestroy() }
    override fun onStop() { if (stage == Stage.COUNT) stage = Stage.WAIT; finishTake(); super.onStop() }

    /** Чужая музыка не должна попасть в запись. */
    private fun quiet(on: Boolean) {
        if (Build.VERSION.SDK_INT < 26) return
        val audio = getSystemService(android.media.AudioManager::class.java)
        focus?.let { audio.abandonAudioFocusRequest(it) }; focus = null
        if (on) focus = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE).build().also { audio.requestAudioFocus(it) }
    }
    /** Спереди светит сам экран, сзади — фонарик. */
    private fun shine() {
        window.attributes = window.attributes.apply { screenBrightness = if (light && front) 1f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
        camera?.let { if (it.cameraInfo.hasFlashUnit()) it.cameraControl.enableTorch(light && !front) }
    }

    private fun bind(view: PreviewView, front: Boolean) {
        // Пока камера меняется, снимать нечем: прежняя запись уже отключена.
        capture = null; camera = null
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (isDestroyed) return@addListener
            try {
                val provider = future.get()
                val side = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                val selector = if (provider.hasCamera(side)) side else if (front) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
                val recorder = Recorder.Builder().setQualitySelector(QualitySelector.from(Quality.FHD, FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD))).setTargetVideoEncodingBitRate(8_000_000).build()
                val video = VideoCapture.withOutput(recorder); val preview = Preview.Builder().build().also { it.surfaceProvider = view.surfaceProvider }
                provider.unbindAll(); camera = provider.bindToLifecycle(this, selector, preview, video); capture = video; problem = ""; shine()
            } catch (e: Exception) { android.util.Log.w("Cards", "camera: ${e.javaClass.simpleName}"); problem = "Камера не открылась. Закройте другие приложения с камерой и попробуйте снова." }
        }, mainExecutor)
    }

    @SuppressLint("MissingPermission")
    private fun begin() {
        val recorder = capture?.output ?: run { stage = Stage.WAIT; if (problem.isEmpty()) problem = "Камера ещё открывается, нажмите «Снимать» ещё раз"; return }
        // Само видео, его копия и собранная открытка.
        if (filesDir.usableSpace < 600L shl 20) { stage = Stage.WAIT; problem = "На телефоне мало места: для видео нужно хотя бы 600 МБ."; return }
        com.brahmadeo.supertonic.tts.service.ReadingControls.pause(this); quiet(true); loud = 0f; mute = false
        val name = "Поздравление " + java.text.SimpleDateFormat("yyyy-MM-dd HH-mm-ss", java.util.Locale.ROOT).format(java.util.Date())
        val pending = if (Build.VERSION.SDK_INT >= 29) recorder.prepareRecording(this, MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI).setContentValues(ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name); put(MediaStore.Video.Media.MIME_TYPE, "video/mp4"); put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Skaz") }).build())
            else recorder.prepareRecording(this, FileOutputOptions.Builder(CardStore.draft(this, "mp4")).build())
        seconds = 0
        recording = pending.withAudioEnabled().start(mainExecutor) { e ->
            when (e) {
                is VideoRecordEvent.Start -> stage = Stage.RECORD
                is VideoRecordEvent.Status -> { seconds = (e.recordingStats.recordedDurationNanos / 1_000_000_000).toInt()
                    e.recordingStats.audioStats.let { mute = it.audioState != androidx.camera.video.AudioStats.AUDIO_STATE_ACTIVE; loud = kotlin.math.sqrt(it.audioAmplitude.coerceIn(0.0, 1.0)).toFloat() }
                    if (seconds >= MAX) finishTake() }
                is VideoRecordEvent.Finalize -> {
                    recording = null; stage = Stage.WAIT; quiet(false); val uri = e.outputResults.outputUri
                    if (e.recordingStats.recordedDurationNanos < 1_500_000_000 || uri == Uri.EMPTY) {
                        if (uri.scheme == "content") runCatching { contentResolver.delete(uri, null, null) }
                        problem = if (e.hasError() && e.error != VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA) "Видео не записалось. Проверьте свободное место." else "Слишком коротко, попробуйте ещё раз."
                    } else { setResult(RESULT_OK, Intent().setData(uri)); finish() }
                }
                else -> {}
            }
        }
    }
    private fun finishTake() { recording?.let { stage = Stage.SAVE; it.stop() }; recording = null }

    @Composable private fun Screen(text: String) {
        val prefs = remember { getSharedPreferences("SupertonicPrefs", MODE_PRIVATE) }
        var size by remember { mutableIntStateOf(prefs.getInt("prompter_size", 30)) }
        var speed by remember { mutableIntStateOf(prefs.getInt("prompter_speed", 110)) }
        var count by remember { mutableIntStateOf(3) }
        val scroll = rememberScrollState()
        var hold by remember { mutableStateOf(false) }
        // «Назад» во время съёмки заканчивает её, а не теряет.
        androidx.activity.compose.BackHandler(stage != Stage.WAIT) { if (stage == Stage.COUNT && recording == null) stage = Stage.WAIT else if (stage == Stage.RECORD) finishTake() }
        val words = remember(text) { Regex("\\S+").findAll(text).count().coerceAtLeast(1) }; val length = words * 60 / speed + 2
        LaunchedEffect(stage) { if (stage == Stage.COUNT) { for (n in 3 downTo 1) { count = n; delay(1000) }; begin() } else if (stage == Stage.WAIT) { hold = false; scroll.scrollTo(0) } }
        // Текст едет ровно: слов в минуту — [speed]. Первая строка ждёт полторы секунды.
        LaunchedEffect(stage, speed, hold) {
            if (stage != Stage.RECORD || hold || text.isEmpty()) return@LaunchedEffect
            if (scroll.value == 0) delay(1500)
            var at = scroll.value.toFloat(); var before = withFrameNanos { it }
            while (true) {
                val now = withFrameNanos { it }; at += scroll.maxValue * (now - before) / 1e9f * speed / 60f / words; before = now
                scroll.scrollTo(at.toInt()); if (at >= scroll.maxValue) break
            }
        }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            if (allowed) {
                val view = remember { PreviewView(this@PrompterActivity) }
                AndroidView({ view }, Modifier.fillMaxSize()); LaunchedEffect(front) { bind(view, front) }
            }
            LaunchedEffect(light) { shine() }
            if (light && front) Box(Modifier.fillMaxSize().border(36.dp, Color.White))
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (text.isNotEmpty()) BoxWithConstraints(Modifier.fillMaxWidth(0.86f).weight(0.42f).background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(16.dp)).padding(horizontal = 14.dp)) {
                    val room = maxHeight
                    Column(Modifier.fillMaxSize().clickable(enabled = stage == Stage.RECORD, onClickLabel = if (hold) "Продолжить текст" else "Придержать текст") { hold = !hold }.verticalScroll(scroll, enabled = stage == Stage.WAIT)) {
                        Text(text, Modifier.fillMaxWidth().padding(top = 10.dp), color = Color.White, fontSize = size.sp, lineHeight = (size * 1.3f).sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                        Spacer(Modifier.height(room * 0.75f))
                    }
                }
                Spacer(Modifier.weight(if (text.isEmpty()) 1f else 0.58f))
                if (problem.isNotEmpty()) Text(problem, Modifier.background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(12.dp)).padding(12.dp), color = Color.White)
                if (!allowed && problem.isNotEmpty()) Button({ runCatching { startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) } }, Modifier.padding(top = 8.dp)) { Text("Открыть настройки") }
                when (stage) {
                    Stage.COUNT -> Column(Modifier.background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(16.dp)).padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("$count", color = Color.White, fontSize = 72.sp, fontWeight = FontWeight.Bold); Text("Смотрите в камеру", color = Color.White)
                    }
                    Stage.RECORD, Stage.SAVE -> Column(Modifier.background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(16.dp)).padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(if (stage == Stage.SAVE) "Сохраняю" else "● %d:%02d".format(seconds / 60, seconds % 60) + if (MAX - seconds <= 15) ", осталось ${MAX - seconds} с" else "", color = Color.White, fontSize = 20.sp)
                        if (stage == Stage.RECORD) {
                            if (mute) Text("Микрофон молчит: его занял звонок или другое приложение. Звука в видео не будет.", color = Color(0xFFFFB4AB), textAlign = TextAlign.Center)
                            else LinearProgressIndicator({ loud }, Modifier.padding(top = 8.dp).width(160.dp))
                            if (text.isNotEmpty()) Text(if (hold) "Текст стоит. Коснитесь его, чтобы продолжить" else "Коснитесь текста, чтобы придержать", color = Color.White, style = MaterialTheme.typography.bodySmall)
                            Button({ finishTake() }, Modifier.padding(top = 8.dp)) { Text("Готово") }
                        }
                    }
                    Stage.WAIT -> Column(Modifier.background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(16.dp)).padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        if (text.isNotEmpty()) {
                            Row(verticalAlignment = Alignment.CenterVertically) { Text("Скорость", color = Color.White, modifier = Modifier.width(88.dp)); Slider(speed.toFloat(), { speed = it.toInt() }, Modifier.weight(1f), valueRange = 60f..200f, onValueChangeFinished = { prefs.edit().putInt("prompter_speed", speed).apply() }) }
                            Row(verticalAlignment = Alignment.CenterVertically) { Text("Размер", color = Color.White, modifier = Modifier.width(88.dp)); Slider(size.toFloat(), { size = it.toInt() }, Modifier.weight(1f), valueRange = 20f..48f, onValueChangeFinished = { prefs.edit().putInt("prompter_size", size).apply() }) }
                            Text(if (length > MAX) "Текст длиннее двух минут, а съёмка остановится на 2:00. Сократите его или прибавьте скорость." else "Чтение займёт около %d:%02d. Между частями делайте паузу: туда встанут звуки.".format(length / 60, length % 60), color = Color.White, style = MaterialTheme.typography.bodySmall)
                        }
                        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton({ light = !light }, colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)) { Text(if (light) "Без света" else "Свет") }
                            OutlinedButton({ front = !front }, colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)) { Text("Другая камера") }
                            Button({ problem = ""; stage = Stage.COUNT }, enabled = allowed) { Text("Снимать") }
                        }
                    }
                }
            }
        }
    }

    companion object { const val TEXT = "text"; private const val MAX = 120 }
}
