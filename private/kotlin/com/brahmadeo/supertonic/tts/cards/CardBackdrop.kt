package com.brahmadeo.supertonic.tts.cards

import android.content.Context
import android.opengl.GLES20
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import java.nio.ByteBuffer

/** Другой фон за человеком на видео. [CardMatte] отделяет человека, видеочип кладёт его на картинку [room]. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class CardBackdrop(private val room: String) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean) = Program(context, room, useHdr)

    class Program(private val context: Context, private val room: String, useHdr: Boolean) : BaseGlShaderProgram(useHdr, 1) {
        private val matte = try { CardMatte(context) } catch (e: Throwable) { throw VideoFrameProcessingException(e) }
        private val program: GlProgram
        private val small: GlProgram
        private var width = 1; private var height = 1; private var w = 0; private var h = 0
        private var texture = 0; private var frame = 0; private var man = 0; private var back = 0
        private var pixels = ByteBuffer.allocateDirect(0); private var rgba = ByteArray(0); private var out = ByteArray(0)

        init {
            try {
                fun made(fragment: String) = GlProgram(VERTEX, fragment).apply { setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE) }
                program = made(FRAGMENT); small = made(COPY)
            } catch (e: GlUtil.GlException) { matte.close(); throw VideoFrameProcessingException(e) }
        }

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            if (w == 0 || inputWidth != width || inputHeight != height) try {
                clear(); width = inputWidth; height = inputHeight
                val (a, b) = CardMatte.size(width, height); w = a; h = b
                pixels = ByteBuffer.allocateDirect(w * h * 4); rgba = ByteArray(w * h * 4); out = ByteArray(w * h * 4)
                texture = GlUtil.createTexture(w, h, false); frame = GlUtil.createFboForTexture(texture); man = GlUtil.createTexture(w, h, false)
                val picture = CardMatte.room(context, room, width, height)
                back = GlUtil.createTexture(picture); program.setFloatsUniform("uLight", CardMatte.light(picture)); picture.recycle()
                program.setFloatsUniform("uStep", floatArrayOf(0.5f / w, 0.5f / h)); small.setFloatsUniform("uStep", floatArrayOf(0.25f / w, 0.25f / h))
            } catch (e: Exception) { throw VideoFrameProcessingException(e) }
            return Size(width, height)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                val target = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, target, 0)
                GlUtil.focusFramebufferUsingCurrentContext(frame, w, h)
                small.use(); small.setSamplerTexIdUniform("uTex", inputTexId, 0); small.bindAttributesAndUniforms(); GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                pixels.rewind(); GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels); GlUtil.checkGlError()
                // У OpenGL первая строка нижняя.
                for (y in 0 until h) { pixels.position((h - 1 - y) * w * 4); pixels.get(rgba, y * w * 4, w * 4) }
                matte.next(rgba, w, h, out)
                pixels.rewind(); pixels.put(out); pixels.rewind()
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, man); GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
                GlUtil.focusFramebufferUsingCurrentContext(target[0], width, height)
                program.use(); program.setSamplerTexIdUniform("uTex", inputTexId, 0); program.setSamplerTexIdUniform("uMan", man, 1); program.setSamplerTexIdUniform("uRoom", back, 2)
                program.bindAttributesAndUniforms(); GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4); GlUtil.checkGlError()
            } catch (e: Exception) { throw VideoFrameProcessingException(e, presentationTimeUs) }
        }

        private fun clear() {
            if (frame != 0) GlUtil.deleteFbo(frame); for (t in intArrayOf(texture, man, back)) if (t != 0) GlUtil.deleteTexture(t)
            frame = 0; texture = 0; man = 0; back = 0
        }
        override fun release() {
            super.release(); matte.close()
            try { program.delete(); small.delete(); clear() } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e) }
        }
    }

    private companion object {
        const val VERTEX = """attribute vec4 aFramePosition;
varying vec2 vAt;
void main() { gl_Position = aFramePosition; vAt = aFramePosition.xy * 0.5 + 0.5; }
"""
        const val COPY = """precision highp float;
uniform sampler2D uTex;
uniform vec2 uStep;
varying vec2 vAt;
void main() {
  gl_FragColor = vec4((texture2D(uTex, vAt + uStep).rgb + texture2D(uTex, vAt - uStep).rgb + texture2D(uTex, vAt + vec2(uStep.x, -uStep.y)).rgb + texture2D(uTex, vAt + vec2(-uStep.x, uStep.y)).rgb) * 0.25, 1.0);
}
"""
        /** У самой рамки сеть ошибается, край берётся чуть изнутри. На границе человека — его чистый цвет, без отсвета комнаты. */
        const val FRAGMENT = """precision highp float;
uniform sampler2D uTex;
uniform sampler2D uMan;
uniform sampler2D uRoom;
uniform vec2 uStep;
uniform vec3 uLight;
varying vec2 vAt;
void main() {
  vec2 p = vec2(vAt.x, 1.0 - vAt.y);
  vec2 q = clamp(p, 0.015, 0.985);
  vec4 m = (texture2D(uMan, q + uStep) + texture2D(uMan, q - uStep) + texture2D(uMan, q + vec2(uStep.x, -uStep.y)) + texture2D(uMan, q + vec2(-uStep.x, uStep.y))) * 0.25;
  float a = smoothstep(0.25, 0.92, m.a);
  vec3 own = mix(m.rgb, texture2D(uTex, vAt).rgb, a) * uLight;
  gl_FragColor = vec4(mix(texture2D(uRoom, p).rgb, own, a), 1.0);
}
"""
    }
}
