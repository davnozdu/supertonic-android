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
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import java.io.File
import java.nio.ByteBuffer

/** Ретушь видеооткрытки: лицо отдохнувшее, но своё. Маленькая нейросеть находит лица, видеочип уводит красноту и тени под глазами и
 * чуть выравнивает кожу. Форма лица, глаза, губы и мимика не меняются. Всё на телефоне, кадры никуда не уходят. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class CardRetouch : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean) = Program(context, useHdr)

    class Program(context: Context, useHdr: Boolean) : BaseGlShaderProgram(useHdr, 1) {
        private val model: CompiledModel
        private val program: GlProgram
        private val small: GlProgram
        private val track = CardFace.Track()
        private var width = 1; private var height = 1
        private var texture = 0; private var frame = 0
        private val pixels = ByteBuffer.allocateDirect(SIDE * SIDE * 4)
        private val rgba = ByteArray(SIDE * SIDE * 4)
        private val input = FloatArray(CardFace.INPUT * CardFace.INPUT * 3)

        init {
            val file = File(context.noBackupFilesDir, "face_blaze.tflite")
            if (file.length() != MODEL_SIZE) context.assets.open("face_blaze.tflite").use { i -> file.outputStream().use { i.copyTo(it) } }
            // На процессоре без LiteRT это ошибка библиотеки, а не исключение: видео тогда остаётся как снято.
            model = try { CompiledModel.create(file.path, CompiledModel.Options(Accelerator.CPU).apply { cpuOptions = CompiledModel.CpuOptions(1, null, null) }, null) }
                catch (e: Throwable) { throw VideoFrameProcessingException(e) }
            try {
                fun made(fragment: String) = GlProgram(VERTEX, fragment).apply { setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE) }
                program = made(FRAGMENT); small = made(COPY)
            } catch (e: GlUtil.GlException) { model.close(); throw VideoFrameProcessingException(e) }
        }
        private val inputs = model.createInputBuffers()
        private val outputs = model.createOutputBuffers()

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            width = inputWidth; height = inputHeight; program.setFloatsUniform("uSize", floatArrayOf(width.toFloat(), height.toFloat())); return Size(width, height)
        }

        /** Кадр вписывается в квадрат и читается назад: нейросети хватает 128 точек. */
        private fun look(tex: Int): List<CardFace.Face> {
            val target = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, target, 0)
            if (frame == 0) { texture = GlUtil.createTexture(SIDE, SIDE, false); frame = GlUtil.createFboForTexture(texture) }
            val longest = maxOf(width, height).toFloat()
            GlUtil.focusFramebufferUsingCurrentContext(frame, SIDE, SIDE)
            small.use(); small.setSamplerTexIdUniform("uTex", tex, 0); small.setFloatsUniform("uFit", floatArrayOf(longest / width, longest / height)); small.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            pixels.rewind(); GLES20.glReadPixels(0, 0, SIDE, SIDE, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels); GlUtil.checkGlError()
            GlUtil.focusFramebufferUsingCurrentContext(target[0], width, height)
            // У OpenGL первая строка нижняя.
            for (y in 0 until SIDE) { pixels.position((SIDE - 1 - y) * SIDE * 4); pixels.get(rgba, y * SIDE * 4, SIDE * 4) }
            val half = SIDE / CardFace.INPUT
            for (y in 0 until CardFace.INPUT) for (x in 0 until CardFace.INPUT) for (c in 0 until 3) {
                var s = 0; for (j in 0 until half) for (i in 0 until half) s += rgba[((y * half + j) * SIDE + x * half + i) * 4 + c].toInt() and 255
                input[(y * CardFace.INPUT + x) * 3 + c] = s / (127.5f * half * half) - 1f
            }
            inputs[0].writeFloat(input); model.run(inputs, outputs)
            val a = outputs[0].readFloat(); val b = outputs[1].readFloat()
            val seen = if (a.size > b.size) CardFace.decode(a, b) else CardFace.decode(b, a)
            for (f in seen) f.tone = CardFace.tone(rgba, SIDE, f)
            return track.next(seen)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                val faces = look(inputTexId); val longest = maxOf(width, height).toFloat()
                fun x(v: Float) = (v - 0.5f) * longest / width + 0.5f
                fun y(v: Float) = 0.5f - (v - 0.5f) * longest / height
                val eyes = FloatArray(12); val mouth = FloatArray(12); val tone = FloatArray(9)
                for ((i, f) in faces.withIndex()) {
                    val p = f.points; eyes[i * 4] = x(p[0]); eyes[i * 4 + 1] = y(p[1]); eyes[i * 4 + 2] = x(p[2]); eyes[i * 4 + 3] = y(p[3])
                    mouth[i * 4] = x(p[4]); mouth[i * 4 + 1] = y(p[5]); mouth[i * 4 + 2] = f.power.coerceIn(0f, 1f); f.tone.copyInto(tone, i * 3)
                }
                program.use(); program.setSamplerTexIdUniform("uTex", inputTexId, 0); program.bindAttributesAndUniforms()
                // Массивы ставятся напрямую: у GlProgram для них нет размера.
                GLES20.glUniform4fv(program.getUniformLocation("uEyes"), 3, eyes, 0); GLES20.glUniform4fv(program.getUniformLocation("uMouth"), 3, mouth, 0); GLES20.glUniform3fv(program.getUniformLocation("uTone"), 3, tone, 0)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4); GlUtil.checkGlError()
            } catch (e: Exception) { throw VideoFrameProcessingException(e, presentationTimeUs) }
        }

        override fun release() {
            super.release()
            inputs.forEach { it.close() }; outputs.forEach { it.close() }; model.close()
            try { program.delete(); small.delete(); if (frame != 0) { GlUtil.deleteFbo(frame); GlUtil.deleteTexture(texture) } } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e) }
        }
    }

    private companion object {
        const val SIDE = 256
        const val MODEL_SIZE = 229_746L
        const val VERTEX = """attribute vec4 aFramePosition;
varying vec2 vAt;
void main() { gl_Position = aFramePosition; vAt = aFramePosition.xy * 0.5 + 0.5; }
"""
        const val COPY = """precision highp float;
uniform sampler2D uTex;
uniform vec2 uFit;
varying vec2 vAt;
void main() {
  vec2 p = (vAt - 0.5) * uFit + 0.5;
  vec2 off = step(vec2(1.0), p) + step(p, vec2(0.0));
  gl_FragColor = off.x + off.y > 0.0 ? vec4(0.0, 0.0, 0.0, 1.0) : texture2D(uTex, p);
}
"""
        /** Сглаживание с сохранением границ; краснота сводится к ровному тону этого же лица, тень под глазами светлеет до него. */
        const val FRAGMENT = """precision highp float;
uniform sampler2D uTex;
uniform vec2 uSize;
uniform vec4 uEyes[3];
uniform vec4 uMouth[3];
uniform vec3 uTone[3];
varying vec2 vAt;
const vec3 LUMA = vec3(0.299, 0.587, 0.114);
float oval(vec2 p, vec2 r, float soft) { return 1.0 - smoothstep(1.0 - soft, 1.0 + soft, length(p / r)); }
void main() {
  vec4 source = texture2D(uTex, vAt);
  vec3 c = source.rgb;
  float face = 0.0; float under = 0.0; float lips = 0.0; float eyes = 0.0; vec3 tone = vec3(0.0); float wide = 0.0;
  for (int i = 0; i < 3; i++) {
    float power = uMouth[i].z;
    if (power <= 0.0) continue;
    vec2 a = uEyes[i].xy * uSize; vec2 b = uEyes[i].zw * uSize; vec2 m = uMouth[i].xy * uSize;
    vec2 middle = (a + b) * 0.5; float d = length(b - a); vec2 x = (b - a) / d; vec2 y = vec2(x.y, -x.x);
    if (dot(m - middle, y) < 0.0) y = -y;
    vec2 q = vAt * uSize - middle; vec2 p = vec2(dot(q, x), dot(q, y)) / d; vec2 s = vec2(abs(p.x), p.y);
    float f = oval(p - vec2(0.0, 0.35), vec2(1.15, 1.6), 0.22) * power;
    if (f > face) { face = f; tone = uTone[i]; wide = d;
      under = oval(s - vec2(0.48, 0.27), vec2(0.36, 0.2), 0.5);
      eyes = oval(s - vec2(0.5, 0.0), vec2(0.27, 0.12), 0.3);
      lips = oval(p - vec2(dot(m - middle, x), dot(m - middle, y)) / d, vec2(0.42, 0.2), 0.3); }
  }
  if (face <= 0.003) { gl_FragColor = source; return; }
  float l = dot(c, LUMA); vec2 unit = wide * 0.011 / uSize;
  vec3 sum = c; float all = 1.0; vec3 far = vec3(0.0); float fars = 0.0001;
  for (int ring = 1; ring <= 4; ring++) {
    float r = float(ring);
    for (int i = 0; i < 8; i++) {
      float t = (float(i) + 0.5 * mod(r, 2.0)) * 0.7853982;
      vec3 n = texture2D(uTex, vAt + vec2(cos(t), sin(t)) * unit * r * (r < 3.5 ? 1.0 : 2.2)).rgb;
      float e = dot(n, LUMA) - l; float w = exp(-e * e * 160.0);
      if (ring < 4) { float k = w * exp(-r * r * 0.1); sum += n * k; all += k; } else { far += n * w; fars += w; }
    }
  }
  vec3 even = sum / all; vec3 broad = mix(even, far / fars, min(fars * 0.2, 0.6));
  float y = dot(broad, LUMA); float cr = broad.r - y; float cb = broad.b - y;
  float skin = smoothstep(0.01, 0.06, cr) * (1.0 - smoothstep(0.0, 0.03, cb)) * smoothstep(0.1, 0.25, y) * face * (1.0 - eyes);
  float toneY = dot(tone, LUMA); float toneR = tone.r - toneY; float toneB = tone.b - toneY;
  vec3 done = mix(c, even, 0.5 * skin);
  float red = max(0.0, cr - toneR * 0.72) * 0.55 * skin * (1.0 - lips);
  float dark = max(0.0, toneY * 1.02 - y) * under * smoothstep(toneY * 0.45, toneY * 0.7, y) * face * (1.0 - eyes);
  float light = dark * 0.55 + done.g * (1.0 - done.g) * 0.16 * skin;
  done += vec3(light);
  done.r -= red; done.g += red * 0.3; done.b -= red * 0.1;
  float calm = under * skin * 0.35;
  float now = dot(done, LUMA); done = mix(done, vec3(now) + vec3(toneR * 0.8, 0.0, toneB) - dot(vec3(toneR * 0.8, 0.0, toneB), LUMA), calm);
  gl_FragColor = vec4(clamp(done, 0.0, 1.0), source.a);
}
"""
    }
}
