package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.util.Log

/** Per-sentence traces (routing, text/synth traces, cache hits, ahead PCM, per-call synthesis timings): several
 * lines per sentence for hours of reading cost logd CPU and are dropped by the OnePlus quota anyway. Printed only
 * with the "verbose_logs" pref or while SpeechDiagnostics runs; errors and lifecycle events always log. */
object DiagLog {
    @Volatile var verbose = false
    /** Записи диагностики в файлы кэша (ambience-trace, npu-janitor, book-prep-error …). Выключены по умолчанию:
     * флеш не должен получать ни строки, пока это не попросили отдельно (pref "diag_files"). */
    @Volatile var files = false
    fun init(ctx: Context) {
        val prefs = ctx.getSharedPreferences("SupertonicPrefs", 0)
        if (prefs.getBoolean("verbose_logs", false)) verbose = true
        if (prefs.getBoolean("diag_files", false)) files = true
    }
    fun i(tag: String, message: String) { if (verbose) Log.i(tag, message) }
}
