package org.orthowalk

import android.opengl.EGL14.*
import android.opengl.EGLConfig
import android.opengl.GLES30.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer

fun floatBuffer(size: Int): FloatBuffer =
    ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

fun intBuffer(size: Int): IntBuffer =
    ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder()).asIntBuffer()

fun FloatBuffer.load(v: FloatArray, n: Int = v.size): FloatBuffer {
    clear(); put(v, 0, n); flip()
    return this
}

/** Runs [work] with a GL context of its own, so it doesn't depend on anything being on screen. */
fun <T> offscreenGl(work: () -> T): T {
    val display = eglGetDisplay(EGL_DEFAULT_DISPLAY)
    eglInitialize(display, IntArray(1), 0, IntArray(1), 0)
    val configs = arrayOfNulls<EGLConfig>(1)
    val es3 = 0x40 // EGL_OPENGL_ES3_BIT, which EGL14 doesn't name
    eglChooseConfig(
        display, intArrayOf(EGL_RENDERABLE_TYPE, es3, EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RED_SIZE, 8, EGL_NONE), 0,
        configs, 0, 1, IntArray(1), 0
    )
    val context = eglCreateContext(display, configs[0], EGL_NO_CONTEXT, intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE), 0)
    val surface = eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE), 0)
    check(eglMakeCurrent(display, surface, surface, context)) { "No offscreen GL context" }
    try {
        return work()
    } finally {
        // The display is shared with the screen, so it is not terminated.
        eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT)
        eglDestroySurface(display, surface)
        eglDestroyContext(display, context)
    }
}

class Program(vertex: String, fragment: String) {
    private val id = glCreateProgram()
    private val uniforms = HashMap<String, Int>()

    init {
        for ((type, src) in listOf(GL_VERTEX_SHADER to vertex, GL_FRAGMENT_SHADER to fragment)) {
            val s = glCreateShader(type)
            glShaderSource(s, src)
            glCompileShader(s)
            val ok = IntArray(1)
            glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "Shader: " + glGetShaderInfoLog(s) }
            glAttachShader(id, s)
            glDeleteShader(s)
        }
        glLinkProgram(id)
        val ok = IntArray(1)
        glGetProgramiv(id, GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "Link: " + glGetProgramInfoLog(id) }
    }

    fun use() = glUseProgram(id)
    fun u(name: String) = uniforms.getOrPut(name) { glGetUniformLocation(id, name) }
}
