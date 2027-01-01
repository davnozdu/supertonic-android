package com.brahmadeo.supertonic.tts

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.brahmadeo.supertonic.tts.books.BookVoiceCatalog
import com.brahmadeo.supertonic.tts.llm.MultiVoiceSettings
import com.brahmadeo.supertonic.tts.llm.VoicePreview
import com.brahmadeo.supertonic.tts.llm.VoiceRole
import com.brahmadeo.supertonic.tts.pocket.PocketCustomVoices
import com.brahmadeo.supertonic.tts.pocket.PocketDownload
import com.brahmadeo.supertonic.tts.service.PlaybackService
import com.brahmadeo.supertonic.tts.ui.PocketVoiceImport
import com.brahmadeo.supertonic.tts.ui.theme.SupertonicTheme
import com.brahmadeo.supertonic.tts.utils.AssetManager
import com.brahmadeo.supertonic.tts.utils.ModelContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * «Свой голос по образцу» (experiment, off by default): a recording of 6–10 s becomes the voice a model reads with.
 * Only for models that take a recording as the voice itself — today Shtorm (Pocket TTS). Tera needs a ready style
 * file, Silero and Kokoro have fixed voices. Nothing leaves the phone. Saved voices stay usable with the switch off.
 */
class VoiceSampleActivity : ComponentActivity() {
    companion object {
        const val KEY = "voice_sample_experiment"
        /** The main screen rebuilds its voice list on return. */
        @Volatile var changed = false
    }

    private lateinit var preview: VoicePreview
    /** A recording shared from another app («Рая», a voice recorder), until it is taken. */
    private var incoming by mutableStateOf<Uri?>(null)

    private fun shared(intent: Intent?): Uri? = intent?.takeIf { it.action == Intent.ACTION_SEND }
        ?.let { androidx.core.content.IntentCompat.getParcelableExtra(it, Intent.EXTRA_STREAM, Uri::class.java) }
        // Only what another app hands over by its provider: a path to our own files is nobody's recording.
        ?.takeIf { it.scheme == "content" && it.authority?.startsWith(packageName) != true }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        shared(intent)?.let { incoming = it }
    }

    /** «Рая» has sent the recording and waits for the name of the voice: she takes it herself, nobody has to choose it again. */
    private fun answer(voice: String) {
        if (callingPackage != "com.davnozdu.openvision") return
        // The voice answers by its name whatever model is chosen (AssetManager.ownRecording): no setting is touched.
        setResult(RESULT_OK, Intent().putExtra("voice", "ru-supertonic-$voice"))
        finish()
    }

    /** The chosen voice becomes the main (author's) voice; the model is switched when another one is selected. */
    private fun use(voice: String) {
        preview.stop()
        if (!AssetManager.isPocket(this)) AssetManager.setModelType(this, AssetManager.POCKET_MODEL)
        getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).edit().putString("selected_lang", "ru").apply()
        MultiVoiceSettings.save(this, VoiceRole.AUTHOR, voice)
        startService(Intent(this, PlaybackService::class.java).apply { action = "RESET_ENGINE" })
        changed = true
        Toast.makeText(this, "Теперь Skaz читает этим голосом (модель Shtorm)", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        preview = VoicePreview(this)
        if (savedInstanceState == null) incoming = shared(intent)
        setContent {
            SupertonicTheme {
                val prefs = remember { getSharedPreferences("SupertonicPrefs", MODE_PRIVATE) }
                val scope = rememberCoroutineScope()
                val state by preview.state.collectAsState()
                // Voices imported before this screen existed keep the feature on until the user decides.
                var enabled by remember { mutableStateOf(prefs.getBoolean(KEY, PocketCustomVoices.installed(this).isNotEmpty())) }
                var ready by remember { mutableStateOf(BookVoiceCatalog.ready(this, AssetManager.POCKET_MODEL)) }
                var busy by remember { mutableStateOf(false) }
                var status by remember { mutableStateOf("") }
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text("Свой голос по образцу", style = MaterialTheme.typography.headlineMedium)
                        Text("Экспериментальный режим. Загрузите короткую запись речи, и модель будет читать любой текст похожим голосом. " +
                            "Запись обрабатывается на телефоне и на серверы не отправляется.")
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("Включить режим", Modifier.weight(1f).padding(end = 12.dp))
                            Switch(enabled, { enabled = it; prefs.edit().putBoolean(KEY, it).apply() })
                        }
                        Text("Используйте свой голос или голос человека, который на это согласен. Не выдавайте чтение за настоящую запись. " +
                            "Если дать этот голос книге и поделиться её файлом, образец голоса будет внутри файла.",
                            style = MaterialTheme.typography.bodySmall)
                        if (incoming != null && !(enabled && ready)) Text("Запись получена. " + if (enabled) "Скачайте Shtorm, и она откроется." else "Включите режим, и она откроется.",
                            color = MaterialTheme.colorScheme.primary)
                        HorizontalDivider()
                        Text("Модель", style = MaterialTheme.typography.titleLarge)
                        Text("Запись как образец сейчас принимает только Shtorm. У Tera голос задаётся готовым файлом стиля, " +
                            "у Silero и Kokoro голоса встроены в модель.", style = MaterialTheme.typography.bodySmall)
                        if (!PocketDownload.supported()) {
                            Text("Shtorm не работает на этом телефоне: нужен 64-битный процессор ARM.", color = MaterialTheme.colorScheme.error)
                        } else if (!ready) {
                            OutlinedButton(enabled = enabled && !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                                busy = true
                                scope.launch {
                                    status = try {
                                        AssetManager.download(ModelContext(this@VoiceSampleActivity, AssetManager.POCKET_MODEL)) { text, _ ->
                                            scope.launch { status = text }
                                        }
                                        ready = BookVoiceCatalog.ready(this@VoiceSampleActivity, AssetManager.POCKET_MODEL)
                                        if (ready) "Shtorm готова" else "Модель скачана не полностью. Попробуйте ещё раз."
                                    } catch (e: CancellationException) { throw e
                                    } catch (e: Exception) { "Не удалось скачать Shtorm: ${e.message ?: e.javaClass.simpleName}"
                                    } finally { busy = false }
                                }
                            }) { Text("Скачать Shtorm · около 450 МБ") }
                        } else {
                            Text("Образцы голоса", style = MaterialTheme.typography.titleLarge)
                            PocketVoiceImport(enabled = enabled, active = state.activeVoice, listen = preview::toggle, use = ::use,
                                beforeDelete = preview::stop, onChanged = { changed = true }, onAdded = ::answer,
                                incoming = incoming, onTaken = { incoming = null })
                            if (state.message.isNotBlank()) Text(state.message, style = MaterialTheme.typography.bodySmall)
                            Text("Первая проба нового голоса готовится несколько секунд. «Читать этим голосом» сделает его основным " +
                                "и, если нужно, переключит модель на Shtorm.", style = MaterialTheme.typography.bodySmall)
                        }
                        if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }

    override fun onStop() { preview.stop(); super.onStop() }
    override fun onDestroy() { preview.close(); super.onDestroy() }
}
