package com.brahmadeo.supertonic.tts.spatial

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Host integration test with real Media3 and JNI; host Context stub supplies assets/preferences. */
@androidx.media3.common.util.UnstableApi
class NativeProcessorTest {
    @Test fun media3EndOfStreamPreservesFramesForShortMonoStereoBedsAndActions() {
        assumeTrue(System.getProperty("mytts.spatial.native") == "true")
        for (channels in 1..2) for (frames in listOf(7, 255, 256, 257, 1000, 4097)) for (angle in listOf(null, 0f, 55f)) for (readBeforeEnd in listOf(false, true)) {
            val p = SceneAudioProcessor(Context::class.java.getDeclaredConstructor().newInstance(), false, angle)
            p.configure(AudioFormat(24000, channels, C.ENCODING_PCM_16BIT)); p.flush()
            val input = ByteBuffer.allocateDirect(frames * channels * 2).order(ByteOrder.nativeOrder())
            repeat(frames * channels) { input.putShort(3000) }; input.flip()
            p.queueInput(input)
            var bytes = if (readBeforeEnd) p.output.remaining() else 0
            p.queueEndOfStream()
            bytes += p.output.remaining()
            assertEquals("$channels/$frames/$angle", frames * 4, bytes)
            assertTrue(p.isEnded)
            p.reset()
        }
    }
}
