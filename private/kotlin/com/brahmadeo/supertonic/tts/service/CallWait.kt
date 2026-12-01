package com.brahmadeo.supertonic.tts.service

import android.content.Context
import android.media.AudioManager
import android.util.Log

/**
 * Heavy background work (the book's sounds and music on the NPU/CPU) waits while a call (phone or messenger) is going
 * on: the phone stays cool and responsive for the call, and nothing is lost — the job goes on from the same step
 * after it. Read from the audio mode alone, without any phone permission (as [CallInterruption]); works in any
 * process, the ":soundgen" one included. The idea comes from the TeraTTS fork (1.50), where preparing a book stops
 * during a call.
 */
object CallWait {
    fun inCall(context: Context): Boolean = runCatching {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        CallInterruption.interruptingMode(audio.mode)
    }.getOrDefault(false)

    /** Blocks while a call goes on (checked each second), unless [cancelled]; returns [cancelled] afterwards. */
    fun hold(context: Context, tag: String, cancelled: () -> Boolean): Boolean {
        if (!inCall(context)) return cancelled()
        Log.i(tag, "call: the generator waits")
        val t0 = System.currentTimeMillis()
        while (!cancelled() && inCall(context)) Thread.sleep(1000)
        Log.i(tag, "call over after ${(System.currentTimeMillis() - t0) / 1000} s: the generator goes on")
        return cancelled()
    }
}
