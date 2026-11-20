package io.github.koedx.amvc.engine.gl

import android.opengl.GLES11Ext
import android.opengl.GLES20
import io.github.koedx.amvc.engine.geom.OutputProfile
import io.github.koedx.amvc.engine.geom.Placement
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Draws a decoder frame (external OES texture) into the small AMV frame in one pass, using a
 * grid of bilinear taps per output pixel so the whole source footprint is averaged (an area
 * downscale rather than point sampling, which would alias at ratios like 1920 -> 128).
 *
 * Output rows read back top-down, so row 0 is the top of the picture.
 * Requires a current GL ES 2 context (see [EglCore]); all calls on that thread.
 */
class DownscaleRenderer(
    private val profile: OutputProfile,
    private val placement: Placement,
    private val taps: Int,
) {
    /** Texture name to wrap in a SurfaceTexture for the decoder's output. */
    val oesTexture: Int

    /** RGBA readback of the whole frame, top row first. Reused for every frame. */
    val pixels: ByteBuffer = ByteBuffer.allocateDirect(profile.frameWidth * profile.frameHeight * 4).order(ByteOrder.nativeOrder())

    private val program: Int
    private val fbo: Int
    private val fboTexture: Int
    private val aPos: Int
    private val aUv: Int
    private val uTexMatrix: Int
    private val uStep: Int
    private val quad: FloatBuffer

    init {
        require(taps in 1..16)
        oesTexture = genTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)

        fboTexture = genTexture(GLES20.GL_TEXTURE_2D)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, profile.frameWidth, profile.frameHeight, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
        )
        val ids = IntArray(1)
        GLES20.glGenFramebuffers(1, ids, 0)
        fbo = ids[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTexture, 0)
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        check(status == GLES20.GL_FRAMEBUFFER_COMPLETE) { "framebuffer incomplete: 0x${Integer.toHexString(status)}" }

        program = buildProgram(VERTEX_SHADER, fragmentShader(taps))
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aUv = GLES20.glGetAttribLocation(program, "aUv")
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uStep = GLES20.glGetUniformLocation(program, "uStep")

        // Texture coordinates are in displayed-picture space: (0,0) bottom-left, (1,1) top-right,
        // narrowed by the crop. The picture's top goes to framebuffer row 0 so readback is top-down.
        val u0 = placement.cropLeft.toFloat()
        val u1 = (1.0 - placement.cropRight).toFloat()
        val vTop = (1.0 - placement.cropTop).toFloat()
        val vBottom = placement.cropBottom.toFloat()
        val data = floatArrayOf(
            // x,  y,   u,  v
            -1f, -1f, u0, vTop,
            1f, -1f, u1, vTop,
            -1f, 1f, u0, vBottom,
            1f, 1f, u1, vBottom,
        )
        quad = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(data); position(0) }
        checkGl("renderer setup")
    }

    /** Renders the latest decoder frame. [texMatrix] comes from SurfaceTexture.getTransformMatrix. */
    fun draw(texMatrix: FloatArray) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, profile.frameWidth, profile.frameHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glViewport(placement.destX, placement.destY, placement.destWidth, placement.destHeight)

        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
        GLES20.glUniform2f(
            uStep,
            (placement.keptWidth / placement.destWidth / taps).toFloat(),
            (placement.keptHeight / placement.destHeight / taps).toFloat(),
        )
        quad.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aPos)
        quad.position(2)
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aUv)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** Copies the rendered frame into [pixels]. This waits for the GPU to finish the frame. */
    fun readBack() {
        pixels.position(0)
        GLES20.glReadPixels(0, 0, profile.frameWidth, profile.frameHeight, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
    }

    /** Waits for the GPU without reading pixels back (to separate render cost from readback cost). */
    fun finish() = GLES20.glFinish()

    fun release() {
        GLES20.glDeleteProgram(program)
        GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        GLES20.glDeleteTextures(2, intArrayOf(fboTexture, oesTexture), 0)
    }

    private fun genTexture(target: Int): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(target, ids[0])
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun buildProgram(vs: String, fs: String): Int {
        val v = compile(GLES20.GL_VERTEX_SHADER, vs)
        val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] == GLES20.GL_TRUE) { "program link failed: ${GLES20.glGetProgramInfoLog(p)}" }
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        return p
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] == GLES20.GL_TRUE) { "shader compile failed: ${GLES20.glGetShaderInfoLog(s)}" }
        return s
    }

    private fun checkGl(where: String) {
        val e = GLES20.glGetError()
        check(e == GLES20.GL_NO_ERROR) { "GL error 0x${Integer.toHexString(e)} in $where" }
    }

    private companion object {
        const val VERTEX_SHADER = """
attribute vec2 aPos;
attribute vec2 aUv;
varying vec2 vUv;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vUv = aUv;
}
"""

        // High precision where available: 1920+ texels need more than fp16 can address exactly.
        fun fragmentShader(taps: Int) = """
#extension GL_OES_EGL_image_external : require
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
#define TAPS $taps
uniform samplerExternalOES uTex;
uniform mat4 uTexMatrix;
uniform vec2 uStep;
varying vec2 vUv;
void main() {
    vec4 sum = vec4(0.0);
    for (int y = 0; y < TAPS; y++) {
        for (int x = 0; x < TAPS; x++) {
            vec2 o = (vec2(float(x), float(y)) + 0.5 - float(TAPS) * 0.5) * uStep;
            vec2 uv = (uTexMatrix * vec4(vUv + o, 0.0, 1.0)).xy;
            sum += texture2D(uTex, uv);
        }
    }
    gl_FragColor = sum / float(TAPS * TAPS);
}
"""
    }
}
