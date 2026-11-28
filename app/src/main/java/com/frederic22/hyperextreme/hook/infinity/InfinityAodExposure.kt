package com.frederic22.hyperextreme.hook.infinity

import android.opengl.GLES30
import com.frederic22.hyperextreme.hook.HookRuntime
import kotlin.math.abs

/**
 * Infinity 专属 AOD 画面曝光后处理（GLES30 懒初始化离屏 FBO + 曲线重映射）。
 *
 * * 未开启自定义息屏亮度或亮屏态（`exposure ≈ 1.0`）时，**不分配任何纹理/FBO/着色器，零额外开销**；
 * * 仅在 AOD 态且 `|exposure - 1.0| >= 0.001` 时通过 `glBlitFramebuffer` 捕获当前帧并执行
 *   非线性提亮 / 线性压暗曲线（与旧仓 `presentation.frag` 100% 一致），最终以 `alpha = 1.0` 写回默认帧缓冲；
 * * [close] 在渲染器停止时于 GL 线程严格释放全部句柄。
 */
internal class InfinityAodExposure : AutoCloseable {

    private var program = 0
    private var uTexture = -1
    private var uExposure = -1
    private var vao = 0
    private var fbo = 0
    private var tex = 0
    private var texW = 0
    private var texH = 0
    private var failed = false

    fun apply(exposure: Float, width: Int, height: Int) {
        if (failed || width <= 0 || height <= 0) return
        if (!exposure.isFinite() || abs(exposure - 1f) < 0.001f) return
        if (!ensureResources(width, height)) return

        // 1. 将默认 FBO 0 的渲染结果复制到离屏纹理
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, 0)
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, fbo)
        GLES30.glBlitFramebuffer(
            0, 0, width, height,
            0, 0, width, height,
            GLES30.GL_COLOR_BUFFER_BIT,
            GLES30.GL_NEAREST,
        )

        // 2. 全屏三角形重映射曝光曲线并写回 FBO 0（保持不透明 alpha = 1.0）
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glColorMask(true, true, true, true)
        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        if (uTexture >= 0) GLES30.glUniform1i(uTexture, 0)
        if (uExposure >= 0) GLES30.glUniform1f(uExposure, exposure.coerceIn(0.1f, 8f))
        GLES30.glBindVertexArray(vao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)

        GLES30.glBindVertexArray(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glUseProgram(0)
    }

    internal fun onResize(width: Int, height: Int) {
        if (failed || width <= 0 || height <= 0) return
        if (program != 0 || fbo != 0 || tex != 0) {
            ensureResources(width, height)
        }
    }

    internal fun ensureResources(width: Int, height: Int): Boolean {
        if (program == 0) {
            val prog = linkProgram(VERT_SRC, FRAG_SRC)
            if (prog == 0) {
                failed = true
                return false
            }
            program = prog
            uTexture = GLES30.glGetUniformLocation(program, "uTexture")
            uExposure = GLES30.glGetUniformLocation(program, "uExposure")
            val vaoArr = IntArray(1)
            GLES30.glGenVertexArrays(1, vaoArr, 0)
            vao = vaoArr[0]
        }

        if (fbo == 0 || tex == 0 || texW != width || texH != height) {
            releaseFbo()
            val texArr = IntArray(1)
            val fboArr = IntArray(1)
            GLES30.glGenTextures(1, texArr, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texArr[0])
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D,
                0,
                GLES30.GL_RGBA8,
                width,
                height,
                0,
                GLES30.GL_RGBA,
                GLES30.GL_UNSIGNED_BYTE,
                null,
            )
            GLES30.glGenFramebuffers(1, fboArr, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboArr[0])
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER,
                GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D,
                texArr[0],
                0,
            )
            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                GLES30.glDeleteFramebuffers(1, fboArr, 0)
                GLES30.glDeleteTextures(1, texArr, 0)
                failed = true
                HookRuntime.log("INFINITY AOD 曝光 FBO 不完整：0x${status.toString(16)}")
                return false
            }
            tex = texArr[0]
            fbo = fboArr[0]
            texW = width
            texH = height
        }
        return true
    }

    private fun releaseFbo() {
        if (fbo != 0) {
            GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            fbo = 0
        }
        if (tex != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
            tex = 0
        }
        texW = 0
        texH = 0
    }

    override fun close() {
        releaseFbo()
        if (vao != 0) {
            GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0)
            vao = 0
        }
        if (program != 0) {
            GLES30.glDeleteProgram(program)
            program = 0
        }
        uTexture = -1
        uExposure = -1
        failed = false
    }

    private fun compileShader(type: Int, src: String): Int {
        val id = GLES30.glCreateShader(type)
        if (id == 0) return 0
        GLES30.glShaderSource(id, src)
        GLES30.glCompileShader(id)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            HookRuntime.log("INFINITY AOD 曝光着色器编译失败：${GLES30.glGetShaderInfoLog(id)}")
            GLES30.glDeleteShader(id)
            return 0
        }
        return id
    }

    private fun linkProgram(vertSrc: String, fragSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertSrc)
        if (vs == 0) return 0
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragSrc)
        if (fs == 0) {
            GLES30.glDeleteShader(vs)
            return 0
        }
        val prog = GLES30.glCreateProgram()
        if (prog == 0) {
            GLES30.glDeleteShader(vs)
            GLES30.glDeleteShader(fs)
            return 0
        }
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            HookRuntime.log("INFINITY AOD 曝光程序链接失败：${GLES30.glGetProgramInfoLog(prog)}")
            GLES30.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    companion object {
        private const val VERT_SRC = """#version 300 es
out vec2 vUv;
void main() {
    vec2 p = vec2((gl_VertexID & 1) << 2, (gl_VertexID & 2) << 1) - 1.0;
    vUv = p * 0.5 + 0.5;
    gl_Position = vec4(p, 0.0, 1.0);
}
"""

        private const val FRAG_SRC = """#version 300 es
precision mediump float;
uniform sampler2D uTexture;
uniform float uExposure;
in vec2 vUv;
out vec4 fragColor;
void main() {
    vec3 source = texture(uTexture, vUv).rgb;
    vec3 adjusted = uExposure <= 1.0
        ? source * uExposure
        : vec3(1.0) - pow(max(vec3(0.0), vec3(1.0) - source), vec3(uExposure));
    fragColor = vec4(clamp(adjusted, 0.0, 1.0), 1.0);
}
"""
    }
}
