package com.frederic22.hyperextreme.hook.infinity

import android.content.res.AssetManager
import android.opengl.GLES30
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.regex.Pattern

/**
 * Infinity 专用 GLES30 着色器编译与资产读取器（直接读模块 APK assets，零外部依赖）。
 */
internal class InfinityAssetGl private constructor(
    vertexSrc: String,
    fragmentSrc: String,
) : AutoCloseable {

    constructor(
        assets: AssetManager,
        vertexPath: String,
        fragmentPath: String,
    ) : this(
        source(assets, vertexPath, HashSet()),
        source(assets, fragmentPath, HashSet()),
    )

    val id: Int
    private val uniforms = HashMap<String, Int>()

    init {
        val v = compile(GLES30.GL_VERTEX_SHADER, vertexSrc)
        var f = 0
        var p = 0
        try {
            f = compile(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
            p = GLES30.glCreateProgram()
            GLES30.glAttachShader(p, v)
            GLES30.glAttachShader(p, f)
            GLES30.glLinkProgram(p)
            val result = IntArray(1)
            GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, result, 0)
            if (result[0] == 0) {
                throw IOException("Infinity program link failed: ${GLES30.glGetProgramInfoLog(p)}")
            }
            id = p
        } catch (error: Throwable) {
            if (p != 0) GLES30.glDeleteProgram(p)
            throw error
        } finally {
            GLES30.glDeleteShader(v)
            if (f != 0) GLES30.glDeleteShader(f)
        }
    }

    fun at(name: String): Int = uniforms.getOrPut(name) { GLES30.glGetUniformLocation(id, name) }

    fun use() = GLES30.glUseProgram(id)

    fun f(name: String, value: Float) {
        val loc = at(name)
        if (loc >= 0) GLES30.glUniform1f(loc, value)
    }

    fun matrix(name: String, value: FloatArray) {
        val loc = at(name)
        if (loc >= 0) GLES30.glUniformMatrix4fv(loc, 1, false, value, 0)
    }

    override fun close() {
        GLES30.glDeleteProgram(id)
        uniforms.clear()
    }

    companion object {
        private val INCLUDE_PATTERN = Pattern.compile("#include\\s+<([^>]+)>")

        fun fromSource(vertexSrc: String, fragmentSrc: String): InfinityAssetGl =
            InfinityAssetGl(vertexSrc, fragmentSrc)

        fun bytes(assets: AssetManager, path: String): ByteArray {
            assets.open(path).use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16384)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
                return out.toByteArray()
            }
        }

        fun text(assets: AssetManager, path: String): String =
            String(bytes(assets, path), StandardCharsets.UTF_8)

        private fun source(assets: AssetManager, path: String, stack: MutableSet<String>): String {
            if (!stack.add(path)) throw IOException("Recursive shader include: $path")
            val input = text(assets, path)
            val m = INCLUDE_PATTERN.matcher(input)
            val out = StringBuffer()
            while (m.find()) {
                val inc = m.group(1) ?: continue
                m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(source(assets, inc, stack)))
            }
            m.appendTail(out)
            stack.remove(path)
            return out.toString()
        }

        private fun compile(type: Int, src: String): Int {
            val shader = GLES30.glCreateShader(type)
            GLES30.glShaderSource(shader, src)
            GLES30.glCompileShader(shader)
            val result = IntArray(1)
            GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, result, 0)
            if (result[0] == 0) {
                val msg = GLES30.glGetShaderInfoLog(shader)
                GLES30.glDeleteShader(shader)
                throw IOException("Infinity shader compile failed: $msg")
            }
            return shader
        }
    }
}
