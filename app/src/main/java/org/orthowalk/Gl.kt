package org.orthowalk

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
