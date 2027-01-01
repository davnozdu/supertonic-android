package com.brahmadeo.supertonic.tts.tera

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** A single native-order window owned by the synchronized Tera engine. Close each tensor before refilling it. */
internal class TeraVocoderBuffer {
    private var buffer: FloatBuffer? = null

    fun fill(latent: FloatArray, frames: Int, start: Int, count: Int, padded: Int): FloatBuffer {
        require(frames > 0 && start >= 0 && count > 0 && start + count <= frames && padded >= count)
        val used = 144 * padded
        val target = buffer?.takeIf { it.capacity() >= used }
            ?: ByteBuffer.allocateDirect(used * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()
                .also { buffer = it }
        target.clear()
        for (channel in 0 until 144) {
            target.put(latent, channel * frames + start, count)
            repeat(padded - count) { target.put(0f) }
        }
        target.flip()
        return target
    }
}
