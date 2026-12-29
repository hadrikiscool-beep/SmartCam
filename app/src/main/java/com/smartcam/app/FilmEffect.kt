package com.smartcam.app

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.ProcessingException
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import com.smartcam.engine.Darkroom
import com.smartcam.engine.Film
import com.smartcam.engine.Lut
import com.smartcam.engine.Plane3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/** Puts the chosen film on the live viewfinder. */
class FilmEffect(private val processor: FilmProcessor, onError: (Throwable) -> Unit) :
    CameraEffect(PREVIEW, processor.executor, processor, { onError(it) })

/**
 * Sits between the camera and the screen, drawing every frame through film.frag. Lives on its own
 * thread, where all GL calls happen.
 */
class FilmProcessor(context: Context) : SurfaceProcessor {
    private val thread = HandlerThread("film").apply { start() }
    private val handler = Handler(thread.looper)
    val executor = Executor { if (!handler.post(it)) throw RejectedExecutionException("film thread has stopped") }

    private val sources = listOf("film.frag", "bright.frag", "blur.frag").map { n -> context.assets.open(n).bufferedReader().use { it.readText() } }
    private val outputs = LinkedHashMap<SurfaceOutput, EGLSurface>()
    private val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val textureMatrix = FloatArray(16)
    private val outputMatrix = FloatArray(16)

    private var display = EGL14.EGL_NO_DISPLAY
    private var gl = EGL14.EGL_NO_CONTEXT
    private lateinit var config: EGLConfig
    private var idle: EGLSurface = EGL14.EGL_NO_SURFACE

    private var filmProgram = 0
    private var brightProgram = 0
    private var blurProgram = 0
    private var lutTexture = 0
    private val glowTextures = IntArray(2)
    private val glowBuffers = IntArray(2)
    private var glowW = 128
    private var glowH = 96

    private val places = HashMap<Pair<Int, String>, Int>()
    private var film = Film.STANDARD
    private var settings = Darkroom.uniforms(film)
    private var pendingLut: Lut? = Lut.of(Film.STANDARD)
    private var frames = 0
    private var released = false

    /** Safe from any thread; takes effect on the next frame. */
    fun load(film: Film, lut: Lut) = handler.post { this.film = film; settings = Darkroom.uniforms(film); pendingLut = lut }

    fun release() = handler.post {
        released = true
        outputs.keys.toList().forEach { it.close() }
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            outputs.values.forEach { EGL14.eglDestroySurface(display, it) }
            EGL14.eglDestroySurface(display, idle)
            EGL14.eglDestroyContext(display, gl)
            EGL14.eglReleaseThread()
        }
        outputs.clear()
        thread.quitSafely()
    }

    override fun onInputSurface(request: SurfaceRequest) {
        if (released) { request.willNotProvideSurface(); return }
        startOrReport()
        val texture = IntArray(1)
        GLES30.glGenTextures(1, texture, 0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture[0])
        smooth(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        val input = SurfaceTexture(texture[0])
        val size = request.resolution
        input.setDefaultBufferSize(size.width, size.height)
        val surface = Surface(input)
        var closed = false
        request.provideSurface(surface, executor) {
            closed = true
            input.setOnFrameAvailableListener(null)
            input.release(); surface.release()
            if (!released) GLES30.glDeleteTextures(1, texture, 0)
        }
        // If drawing ever falls behind, skip to the newest frame rather than lag ever further.
        val paint = Runnable { if (!released && !closed) draw(input, texture[0]) }
        input.setOnFrameAvailableListener({ handler.removeCallbacks(paint); handler.post(paint) }, handler)
    }

    override fun onOutputSurface(output: SurfaceOutput) {
        if (released) { output.close(); return }
        startOrReport()
        val surface = output.getSurface(executor) {
            output.close()
            outputs.remove(output)?.let { EGL14.eglMakeCurrent(display, idle, idle, gl); EGL14.eglDestroySurface(display, it) }
        }
        outputs[output] = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
    }

    private fun draw(input: SurfaceTexture, texture: Int) {
        EGL14.eglMakeCurrent(display, idle, idle, gl)
        input.updateTexImage()
        input.getTransformMatrix(textureMatrix)
        pendingLut?.let { upload(it) }; pendingLut = null
        frames++
        for ((output, surface) in outputs.toList()) {
            output.updateTransformMatrix(outputMatrix, textureMatrix)
            val w = output.size.width; val h = output.size.height
            if (film.glow > 0) glow(texture, w, h)
            if (!EGL14.eglMakeCurrent(display, surface, surface, gl)) { Log.w(TAG, "output went away"); continue }
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, w, h)
            GLES30.glUseProgram(filmProgram)
            bind(filmProgram, "uSource", 0, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
            bind(filmProgram, "uGlowMap", 1, GLES30.GL_TEXTURE_2D, glowTextures[0])
            bind(filmProgram, "uLut", 2, GLES30.GL_TEXTURE_3D, lutTexture)
            GLES30.glUniformMatrix4fv(at(filmProgram, "uTransform"), 1, false, outputMatrix, 0)
            for ((name, v) in settings) {
                if (v.size == 3) GLES30.glUniform3fv(at(filmProgram, name), 1, v, 0) else GLES30.glUniform1f(at(filmProgram, name), v[0])
            }
            GLES30.glUniform2f(at(filmProgram, "uSize"), w.toFloat(), h.toFloat())
            GLES30.glUniform1i(at(filmProgram, "uSeed"), frames / 3) // grain at film speed, not a sizzle
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
            EGLExt.eglPresentationTimeANDROID(display, surface, input.timestamp)
            EGL14.eglSwapBuffers(display, surface)
        }
    }

    /** Leaves the picture's spilled light in glowTextures[0]. */
    private fun glow(texture: Int, w: Int, h: Int) {
        val gw = 128 * w / maxOf(w, h); val gh = 128 * h / maxOf(w, h)
        if (gw != glowW || gh != glowH) { glowW = gw; glowH = gh; sizeGlow() }
        GLES30.glViewport(0, 0, gw, gh)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, glowBuffers[0])
        GLES30.glUseProgram(brightProgram)
        bind(brightProgram, "uSource", 0, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES30.glUniformMatrix4fv(at(brightProgram, "uTransform"), 1, false, outputMatrix, 0)
        GLES30.glUniform2f(at(brightProgram, "uCell"), 1f / gw, 1f / gh)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        GLES30.glUseProgram(blurProgram)
        GLES30.glUniform1fv(at(blurProgram, "uKernel"), Plane3.KERNEL.size, Plane3.KERNEL, 0)
        for (pass in 0..1) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, glowBuffers[1 - pass])
            bind(blurProgram, "uSource", 0, GLES30.GL_TEXTURE_2D, glowTextures[pass])
            GLES30.glUniform2f(at(blurProgram, "uStep"), if (pass == 0) 1f / gw else 0f, if (pass == 0) 0f else 1f / gh)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        }
    }

    private fun upload(lut: Lut) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexture)
        val data = ByteBuffer.allocateDirect(lut.bytes.size).order(ByteOrder.nativeOrder()).put(lut.bytes).apply { rewind() }
        GLES30.glTexSubImage3D(GLES30.GL_TEXTURE_3D, 0, 0, 0, 0, Lut.SIZE, Lut.SIZE, Lut.SIZE, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, data)
        val error = GLES30.glGetError()
        if (error != GLES30.GL_NO_ERROR) Log.w(TAG, "loading a film: GL error $error")
    }

    // ---- setting up ----

    /** CameraX passes this one kind of exception on to the effect's error listener. */
    private fun startOrReport() = try { start() } catch (e: RuntimeException) {
        Log.e(TAG, "starting the film preview", e)
        throw ProcessingException()
    }

    private fun start() {
        if (display != EGL14.EGL_NO_DISPLAY) return
        val d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(EGL14.eglInitialize(d, IntArray(1), 0, IntArray(1), 0)) { "no EGL" }
        val wanted = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE,
        )
        val found = arrayOfNulls<EGLConfig>(1); val count = IntArray(1)
        check(EGL14.eglChooseConfig(d, wanted, 0, found, 0, 1, count, 0) && count[0] > 0) { "no EGL config" }
        config = found[0]!!
        gl = EGL14.eglCreateContext(d, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        check(gl != EGL14.EGL_NO_CONTEXT) { "no OpenGL ES 3" }
        idle = EGL14.eglCreatePbufferSurface(d, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(d, idle, idle, gl)) { "EGL would not start" }
        display = d

        val external = "#extension GL_OES_EGL_image_external_essl3 : require\n#define SOURCE samplerExternalOES\n"
        filmProgram = program(external + sources[0])
        brightProgram = program(external + sources[1])
        blurProgram = program(sources[2])
        val t = IntArray(1); GLES30.glGenTextures(1, t, 0); lutTexture = t[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexture)
        smooth(GLES30.GL_TEXTURE_3D)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexStorage3D(GLES30.GL_TEXTURE_3D, 1, GLES30.GL_RGBA8, Lut.SIZE, Lut.SIZE, Lut.SIZE)
        GLES30.glGenTextures(2, glowTextures, 0); GLES30.glGenFramebuffers(2, glowBuffers, 0)
        sizeGlow()
    }

    private fun sizeGlow() = repeat(2) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, glowTextures[it])
        smooth(GLES30.GL_TEXTURE_2D)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, glowW, glowH, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, glowBuffers[it])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, glowTextures[it], 0)
    }

    private fun smooth(target: Int) {
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    private fun at(program: Int, name: String) = places.getOrPut(program to name) { GLES30.glGetUniformLocation(program, name) }

    private fun bind(program: Int, name: String, unit: Int, target: Int, texture: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(target, texture)
        GLES30.glUniform1i(at(program, name), unit)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    private fun program(fragment: String): Int {
        fun shader(type: Int, text: String) = GLES30.glCreateShader(type).also {
            GLES30.glShaderSource(it, "#version 300 es\n$text"); GLES30.glCompileShader(it)
            val ok = IntArray(1); GLES30.glGetShaderiv(it, GLES30.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { GLES30.glGetShaderInfoLog(it) }
        }
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, shader(GLES30.GL_VERTEX_SHADER, VERTEX)); GLES30.glAttachShader(p, shader(GLES30.GL_FRAGMENT_SHADER, fragment))
        GLES30.glLinkProgram(p)
        val ok = IntArray(1); GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { GLES30.glGetProgramInfoLog(p) }
        return p
    }

    private companion object {
        const val TAG = "SmartCam"
        /** One triangle that covers the screen. */
        const val VERTEX = "out vec2 vUv;\nvoid main() { vUv = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2); gl_Position = vec4(vUv * 2.0 - 1.0, 0.0, 1.0); }"
    }
}
