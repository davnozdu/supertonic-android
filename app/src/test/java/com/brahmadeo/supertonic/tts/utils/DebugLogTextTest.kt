package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DebugLogTextTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun keysTokensAndMailAreHidden() {
        val gemini = "AIza" + "SyA1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q"
        val line = "12-18 13:39:33.123  1234  1250 E Llm: GET https://x.test/v1?key=$gemini&alt=sse " +
            "Authorization: Bearer abcdefgh12345678 sk-0123456789abcdef0123 Token Zx9Yw8Vu7Ts6 user@example.com"
        val clean = DebugLogText.clean(line)
        for (secret in listOf(gemini, "abcdefgh12345678", "sk-0123456789abcdef0123", "Zx9Yw8Vu7Ts6", "user@example.com"))
            assertFalse(secret, secret in clean)
        assertTrue(clean.startsWith("12-18 13:39:33.123  1234  1250 E Llm: GET https://x.test/v1?key="))
        assertTrue("&alt=sse" in clean)
        assertTrue(DebugLogText.EMAIL in clean)
        // A key no pattern knows is still hidden when it is the user's own.
        assertEquals("ollama ${DebugLogText.HIDDEN} ok", DebugLogText.clean("ollama 3f9c2b7a.Qx81 ok", listOf("3f9c2b7a.Qx81")))
        assertEquals("tokens=2400 chars=17", DebugLogText.clean("tokens=2400 chars=17"))
    }

    @Test fun errorLinesAreRecognized() {
        assertEquals('E', DebugLogText.priority("12-18 13:39:33.123  1234  1250 E BookPreparation: failed"))
        assertTrue(DebugLogText.isError("01-02 03:04:05.678 31000 31001 F libc: Fatal signal 11"))
        assertFalse(DebugLogText.isError("12-18 13:39:33.123  1234  1250 W Ambience: slow"))
        assertFalse(DebugLogText.isError("--------- beginning of main"))
    }

    @Test fun fileRotatesAndRestartsAfterDelete() {
        val file = folder.root.resolve("main.log")
        val log = DebugLogFile(file, 100)
        repeat(12) { log.append("line number $it") }
        log.flush()
        assertTrue(file.length() < 100)
        assertTrue(log.rotated.isFile)
        file.delete()
        log.flush()
        log.append("after clear")
        log.flush()
        assertEquals(listOf("after clear"), file.readLines())
        log.close()
    }
}
