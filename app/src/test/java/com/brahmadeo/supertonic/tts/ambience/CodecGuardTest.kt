package com.brahmadeo.supertonic.tts.ambience

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodecGuardTest {
    private fun hangs(): Boolean = try {
        CodecGuard.run("test", 100) { Thread.sleep(5_000) }; false
    } catch (e: CodecGuard.Hung) { true }

    @Test
    fun returnsResultAndPassesErrors() {
        CodecGuard.reset()
        assertEquals(42, CodecGuard.run("test", 1_000) { 42 })
        val error = try { CodecGuard.run("test", 1_000) { error("boom") }; null } catch (e: IllegalStateException) { e }
        assertEquals("boom", error?.message)
    }

    /** 11 ноября: кодек завис в нативном вызове на 15 часов — сторож отпускает вызывающего по сроку. */
    @Test
    fun hungOperationFailsInTime() {
        CodecGuard.reset()
        val started = System.currentTimeMillis()
        assertTrue(hangs())
        assertTrue(System.currentTimeMillis() - started < 2_000)
    }

    /** После двух зависаний подряд следующие операции отказывают сразу, не ожидая срока. */
    @Test
    fun twoHangsBlockFurtherWork() {
        CodecGuard.reset()
        assertTrue(hangs()); assertTrue(hangs())
        val started = System.currentTimeMillis()
        val blocked = try { CodecGuard.run("test", 1_000) { 1 }; false } catch (e: CodecGuard.Hung) { true }
        assertTrue(blocked)
        assertTrue(System.currentTimeMillis() - started < 50)
        CodecGuard.reset()
    }
}
