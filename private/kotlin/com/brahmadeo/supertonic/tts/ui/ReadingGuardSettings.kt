package com.brahmadeo.supertonic.tts.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.brahmadeo.supertonic.tts.service.ReadingGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** «Чтение в фоне»: the guard's switch, and what this phone still restricts — Skaz, the reader, the maker's own list. */
@Composable
fun ReadingGuardSettings() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE) }
    var on by remember { mutableStateOf(ReadingGuard.enabled(context)) }
    var skazFree by remember { mutableStateOf(true) }
    var reader by remember { mutableStateOf<Pair<String, String>?>(null) }
    var readerFree by remember { mutableStateOf(true) }
    var closed by remember { mutableStateOf(-1) }
    // The answers change in system screens: look again while this one is shown.
    LaunchedEffect(Unit) {
        while (true) {
            withContext(Dispatchers.IO) {
                val r = ReadingGuard.reader(context)
                Triple(ReadingGuard.unrestricted(context, context.packageName), r, r == null || ReadingGuard.unrestricted(context, r.first)) to
                    ReadingGuard.closedBySystem(context)
            }.let { (state, count) -> skazFree = state.first; reader = state.second; readerFree = state.third; closed = count }
            delay(3000)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Чтение в фоне", style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Защита чтения в фоне", Modifier.weight(1f))
            Switch(checked = on, onCheckedChange = { on = it; prefs.edit().putBoolean(ReadingGuard.KEY, it).apply() })
        }
        Text("Пока читалка озвучивает книгу, Skaz просит систему не усыплять и не закрывать озвучку: телефоны с небольшой памятью " +
            "иначе замедляют её или закрывают. После чтения защита снимается сама.", style = MaterialTheme.typography.bodySmall)
        if (closed > 0) Text("За неделю система сама закрывала Skaz: $closed раз. Снимите ограничения ниже.", style = MaterialTheme.typography.bodyMedium)
        if (skazFree) Text("✓ Skaz: без ограничений батареи", style = MaterialTheme.typography.bodyMedium)
        else OutlinedButton(onClick = {
            open(context, Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")))
        }, modifier = Modifier.fillMaxWidth()) { Text("Снять ограничения со Skaz") }
        reader?.let { (name, label) ->
            if (readerFree) Text("✓ $label: без ограничений батареи", style = MaterialTheme.typography.bodyMedium)
            else {
                OutlinedButton(onClick = { open(context, details(name)) }, modifier = Modifier.fillMaxWidth()) { Text("Настройки читалки: $label") }
                Text("Саму читалку Skaz защитить не может — это разрешаете только вы: «Батарея» → «Без ограничений».",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        val maker = remember { makerScreen() }
        if (maker != null) {
            OutlinedButton(onClick = {
                if (maker.none { runCatching { context.startActivity(Intent().setComponent(it)) }.isSuccess }) open(context, details(context.packageName))
            }, modifier = Modifier.fillMaxWidth()) { Text("Автозапуск и работа в фоне (${Build.MANUFACTURER})") }
            Text("У этого производителя есть свой список: разрешите в нём автозапуск и работу в фоне и Skaz, и читалке. " +
                "Ещё помогает закрепить их замком в списке недавних приложений.", style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun details(name: String) = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$name"))
private fun open(context: Context, intent: Intent) { runCatching { context.startActivity(intent) } }

/** The maker's own list of apps allowed in the background; null — a phone without one. The names differ by version. */
private fun makerScreen(): List<ComponentName>? {
    val maker = (Build.MANUFACTURER + " " + Build.BRAND).lowercase()
    fun any(vararg names: String) = names.any { it in maker }
    return when {
        any("xiaomi", "redmi", "poco") -> listOf(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"))
        any("huawei", "honor") -> listOf(
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            ComponentName("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"))
        any("oppo", "realme", "oneplus") -> listOf(
            ComponentName("com.oplus.safecenter", "com.oplus.safecenter.startupapp.view.StartupAppListActivity"),
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
            ComponentName("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"))
        any("vivo", "iqoo") -> listOf(
            ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"))
        any("samsung") -> listOf(ComponentName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"))
        any("meizu") -> listOf(ComponentName("com.meizu.safe", "com.meizu.safe.security.SHOW_APPSEC"))
        else -> null
    }
}
