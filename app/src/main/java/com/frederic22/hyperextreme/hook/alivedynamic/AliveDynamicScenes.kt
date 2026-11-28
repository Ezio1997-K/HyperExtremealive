package com.frederic22.hyperextreme.hook.alivedynamic

import android.content.res.AssetManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.opengl.GLES30
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.regex.Matcher
import java.util.regex.Pattern
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/** Alive 动态壁纸资产根前缀，与照片壁纸 / Infinity 资产完全隔离。 */
internal const val ADYN_ASSET_ROOT = "alive_dynamic/"

/** Alive 动态壁纸统一 GLES30 场景抽象。所有 GL / MediaCodec 资源在 [close] 时严格回收。 */
internal interface AliveDynamicScene : AutoCloseable {
    fun change(scene: Int, animate: Boolean)
    fun advance(nowNanos: Long, continuous: Boolean)
    fun active(continuous: Boolean): Boolean
    fun isTransitioning(): Boolean
    fun setVisible(visible: Boolean) = Unit
    fun setContinuous(continuous: Boolean) = Unit
    fun needsGyroscope(): Boolean = false
    fun onGyroscope(vx: Float, vy: Float, vz: Float, timestamp: Long) = Unit
    fun onGyroscopePause() = Unit
    fun render()

    companion object {
        fun create(
            assets: AssetManager,
            variant: Int,
            dark: Boolean,
            keepLock: Boolean,
            continuous: Boolean,
            width: Int,
            height: Int,
            initialScene: Int,
            glHandler: Handler? = null,
            invalidate: () -> Unit = {},
            onGyroIdle: () -> Unit = {},
        ): AliveDynamicScene = when {
            variant in 1..199 -> CosmicScene(assets, variant, dark, width, height, initialScene, keepLock)
            variant in 201..299 -> BubbleScene(assets, variant, dark, width, height, initialScene, keepLock)
            variant in 301..399 -> GradientScene(assets, variant, dark, width, height)
            variant in 401..499 -> FlymeVideoScene(
                assets = assets,
                variant = variant,
                dark = dark,
                width = width,
                height = height,
                continuous = continuous,
                glHandler = requireNotNull(glHandler) { "FlymeVideoScene requires glHandler" },
                invalidate = invalidate,
            )
            variant in 501..599 -> StereoScene(
                assets = assets,
                variant = variant,
                dark = dark,
                width = width,
                height = height,
                initialScene = initialScene,
                keepLock = keepLock,
                glHandler = glHandler,
                onGyroIdle = onGyroIdle,
            )
            else -> throw IOException("Unsupported Alive dynamic variant: $variant")
        }
    }
}

/** 支持 `#include <...>` 递归展开的 GLSL 程序封装（uniform 位置缓存，帧循环零查找开销）。 */
internal class AliveDynamicGl(
    assets: AssetManager,
    vertexPath: String,
    fragmentPath: String,
) : AutoCloseable {

    val id: Int
    private val uniforms = HashMap<String, Int>()

    init {
        val vs = compile(GLES30.GL_VERTEX_SHADER, source(assets, vertexPath, HashSet()))
        var fs = 0
        var prog = 0
        try {
            fs = compile(GLES30.GL_FRAGMENT_SHADER, source(assets, fragmentPath, HashSet()))
            prog = GLES30.glCreateProgram()
            GLES30.glAttachShader(prog, vs)
            GLES30.glAttachShader(prog, fs)
            GLES30.glLinkProgram(prog)
            val status = IntArray(1)
            GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
            if (status[0] == 0) {
                throw IOException("GL link failed ($vertexPath / $fragmentPath): ${GLES30.glGetProgramInfoLog(prog)}")
            }
            id = prog
        } catch (t: Throwable) {
            if (prog != 0) GLES30.glDeleteProgram(prog)
            throw t
        } finally {
            GLES30.glDeleteShader(vs)
            if (fs != 0) GLES30.glDeleteShader(fs)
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

    fun color(name: String, value: FloatArray, offset: Int) {
        val loc = at(name)
        if (loc >= 0) GLES30.glUniform4fv(loc, 1, value, offset)
    }

    override fun close() {
        GLES30.glDeleteProgram(id)
    }

    companion object {
        private val INCLUDE_PATTERN = Pattern.compile("#include\\s+<([^>]+)>")

        fun bytes(assets: AssetManager, relativePath: String): ByteArray {
            val fullPath = if (relativePath.startsWith(ADYN_ASSET_ROOT)) {
                relativePath
            } else {
                ADYN_ASSET_ROOT + relativePath
            }
            assets.open(fullPath).use { input ->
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

        fun text(assets: AssetManager, relativePath: String): String =
            String(bytes(assets, relativePath), StandardCharsets.UTF_8)

        private fun source(assets: AssetManager, relativePath: String, stack: MutableSet<String>): String {
            if (!stack.add(relativePath)) throw IOException("Recursive shader include: $relativePath")
            val input = text(assets, relativePath)
            val m = INCLUDE_PATTERN.matcher(input)
            val out = StringBuffer()
            while (m.find()) {
                val inc = m.group(1) ?: continue
                m.appendReplacement(out, Matcher.quoteReplacement(source(assets, inc, stack)))
            }
            m.appendTail(out)
            stack.remove(relativePath)
            return out.toString()
        }

        private fun compile(type: Int, src: String): Int {
            val shader = GLES30.glCreateShader(type)
            GLES30.glShaderSource(shader, src)
            GLES30.glCompileShader(shader)
            val status = IntArray(1)
            GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                val msg = GLES30.glGetShaderInfoLog(shader)
                GLES30.glDeleteShader(shader)
                throw IOException("GL compile failed: $msg")
            }
            return shader
        }
    }
}

/** 仅按可见帧推进的转场时间轴（避免切态/休眠后时间跳变）。 */
internal class AliveDynamicTransitionTime {
    private var last = -1L
    private var elapsed = 0L

    fun restart() {
        elapsed = 0L
        last = -1L
    }

    fun pause() {
        last = -1L
    }

    fun advance(nowNanos: Long): Float {
        if (last >= 0L) elapsed += max(0L, nowNanos - last)
        last = nowNanos
        return elapsed / 1_000_000f
    }
}

/** 提交前将窗口 alpha 通道清为 1.0，防止 SurfaceFlinger 合成半透明叠亮。 */
internal fun finalizeDynamicOpaqueAlpha() {
    GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
    GLES30.glColorMask(false, false, false, true)
    GLES30.glClearColor(0f, 0f, 0f, 1f)
    GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
    GLES30.glColorMask(true, true, true, true)
    GLES30.glBindVertexArray(0)
    GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    GLES30.glDisable(GLES30.GL_BLEND)
    GLES30.glDisable(GLES30.GL_DEPTH_TEST)
    GLES30.glDisable(GLES30.GL_CULL_FACE)
    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
}

// ───────────────────────────── Cosmic / Phoenix 星云与凤凰球体（1–19 / 101–105）─────────────────────────────

private class CosmicScene(
    assets: AssetManager,
    variant: Int,
    dark: Boolean,
    private val width: Int,
    private val height: Int,
    initialScene: Int,
    private val keepLock: Boolean,
) : AliveDynamicScene {

    private companion object {
        const val SIZE = 95
        val NOISE_UNIFORMS = arrayOf(
            "OffsetSpeedX", "OffsetSpeedY", "TwistScale", "OffsetScale",
            "u_TwistSpeedX", "u_TwistSpeedY", "u_MaskScale",
        )
        val FLOW_UNIFORMS = arrayOf(
            "u_base_color_flow", "u_stripe_color_flow_2",
            "u_stripe_color_flow_1", "u_stripe_color_flow_3",
        )
        val FACTOR2_UNIFORMS = arrayOf(
            "u_stripe_divergent1", "u_stripe_thickness1",
            "u_highlight_thickness1", "u_highlight_strength1",
            "u_positionTime", "u_normalTime",
        )
    }

    private val phoenix = variant in 101..105
    private val viewportAspect = height.toFloat() / width.coerceAtLeast(1).toFloat()

    private val values = FloatArray(SIZE)
    private val states = Array(3) { FloatArray(SIZE) }
    private val from = FloatArray(SIZE)
    private val smooth = Interpolator { t -> (0.5 - 0.5 * cos(Math.PI * t)).toFloat() }
    private var posCurve: Interpolator = smooth
    private var scaleCurve: Interpolator = smooth
    private var bgCurve: Interpolator = smooth
    private var matCurve: Interpolator = smooth
    private var cameraCurve: Interpolator = smooth
    private var flowCurve: Interpolator = smooth
    private var flowFactorsCurve: Interpolator = smooth
    private var noiseCurve: Interpolator = smooth

    private var mode = 0
    private var posMs = 1000
    private var scaleMs = 1000
    private var scaleDelay = 0
    private var bgMs = 1000
    private var matMs = 1000
    private var cameraMs = 1000
    private var flowMs = 1000
    private var flowFactorsMs = 1000
    private var noiseMs = 1000
    private var duration = 1000
    private var lastNanos = 0L
    private val transitionTime = AliveDynamicTransitionTime()
    private var transitioning = false
    private var time = 0f
    private var angle = 0f

    private var sphere: AliveDynamicGl? = null
    private var background: AliveDynamicGl? = null
    private val buffers = IntArray(3)
    private val arrays = IntArray(2)
    private val noiseTex = IntArray(1)
    private val projection = FloatArray(16)
    private val view = FloatArray(16)
    private val pv = FloatArray(16)
    private val model = FloatArray(16)
    private val bgMatrix = FloatArray(16)
    private val colorTmp = FloatArray(4)
    private var indexCount = 0
    private var indexType = GLES30.GL_UNSIGNED_SHORT

    init {
        try {
            loadConfig(assets, variant, dark)
            mode = if (keepLock && initialScene == 2) 1 else initialScene.coerceIn(0, 2)
            System.arraycopy(states[mode], 0, values, 0, SIZE)
            // AOD 圆球定位在锁屏时钟下方（Phoenix 同步调整相机位置）
            followAod(0f, 0.165f)

            val sph = if (phoenix) {
                AliveDynamicGl(assets, "shader/phoenix/cosmicPhoenix_vertex.glsl", "shader/phoenix/cosmicPhoenix_frag.glsl")
            } else {
                AliveDynamicGl(assets, "shader/cosmic/cosmic_vertex.glsl", "shader/cosmic/cosmic_frag.glsl")
            }
            sphere = sph
            val bg = AliveDynamicGl(
                assets,
                "shader/cosmic/gradient_background_vertex.glsl",
                "shader/cosmic/gradient_background_frag.glsl",
            )
            background = bg

            val mesh = ByteBuffer.wrap(AliveDynamicGl.bytes(assets, if (phoenix) "cosmic/phoenix.bin" else "cosmic/sphere.bin"))
                .order(ByteOrder.LITTLE_ENDIAN)
            val vertices = mesh.int
            indexCount = mesh.int
            val stride = if (phoenix) 32 else 12
            val indexBytes = if (phoenix) 4 else 2
            indexType = if (phoenix) GLES30.GL_UNSIGNED_INT else GLES30.GL_UNSIGNED_SHORT
            if (vertices <= 0 || indexCount <= 0 || mesh.remaining() != vertices * stride + indexCount * indexBytes) {
                throw IOException("Invalid Cosmic/Phoenix mesh")
            }
            val posBuf = ByteBuffer.allocateDirect(vertices * stride).order(ByteOrder.nativeOrder())
            repeat(vertices * (stride / 4)) { posBuf.putFloat(mesh.float) }
            posBuf.flip()
            val idxBuf = ByteBuffer.allocateDirect(indexCount * indexBytes).order(ByteOrder.nativeOrder())
            if (phoenix) {
                repeat(indexCount) { idxBuf.putInt(mesh.int) }
            } else {
                repeat(indexCount) { idxBuf.putShort(mesh.short) }
            }
            idxBuf.flip()

            GLES30.glGenVertexArrays(2, arrays, 0)
            GLES30.glGenBuffers(3, buffers, 0)

            GLES30.glBindVertexArray(arrays[0])
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffers[0])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, posBuf.remaining(), posBuf, GLES30.GL_STATIC_DRAW)
            bindAttr(sph, "a_position", 3, stride, 0)
            if (phoenix) {
                bindAttr(sph, "a_normal", 3, stride, 12)
                bindAttr(sph, "a_texCoord0", 2, stride, 24)
            }
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, buffers[1])
            GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, idxBuf.remaining(), idxBuf, GLES30.GL_STATIC_DRAW)

            val quad = floatArrayOf(-1f, 1f, 0f, 0f, 0f, 1f, 1f, 0f, 1f, 0f, -1f, -1f, 0f, 0f, 1f, 1f, -1f, 0f, 1f, 1f)
            val quadBuf = ByteBuffer.allocateDirect(quad.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            quadBuf.put(quad).flip()
            GLES30.glBindVertexArray(arrays[1])
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffers[2])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quad.size * 4, quadBuf, GLES30.GL_STATIC_DRAW)
            bindAttr(bg, "a_position", 3, 20, 0)
            bindAttr(bg, "a_texCoord0", 2, 20, 12)

            GLES30.glBindVertexArray(0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

            Matrix.orthoM(projection, 0, -width / 2f, width / 2f, -height / 2f, height / 2f, 0f, height * 8f)
            Matrix.setLookAtM(view, 0, height * 4f, 0f, 0f, 0f, 0f, 0f, 0f, 1f, 0f)
            Matrix.multiplyMM(pv, 0, projection, 0, view, 0)
            Matrix.setIdentityM(bgMatrix, 0)

            if (phoenix) {
                GLES30.glGenTextures(1, noiseTex, 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, noiseTex[0])
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_REPEAT)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_REPEAT)
                assets.open("${ADYN_ASSET_ROOT}shader/phoenix/Noise6.png").use { input ->
                    val bmp = BitmapFactory.decodeStream(input) ?: throw IOException("Invalid Phoenix Noise6.png")
                    try {
                        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
                    } finally {
                        bmp.recycle()
                    }
                }
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            }
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    private fun followAod(x: Float, y: Float) {
        states[0][0] = x
        states[0][1] = y
        if (phoenix) {
            states[0][92] = -y * 1440f * viewportAspect * states[0][94]
            states[0][93] = x * 1440f * states[0][94]
            if (mode == 0 && !transitioning) {
                values[92] = states[0][92]
                values[93] = states[0][93]
            }
        }
        if (mode == 0 && !transitioning) {
            values[0] = x
            values[1] = y
        }
    }

    private fun loadConfig(assets: AssetManager, variant: Int, dark: Boolean) {
        try {
            val cfg = JSONObject(AliveDynamicGl.text(assets, "cosmic/v$variant${if (dark) "_dark" else ""}.json"))
            val names = arrayOf("aod", "keyguard", "unlock")
            val geometry = arrayOf(
                floatArrayOf(0f, 0.325f, 0.22f, 1f, 1f),
                floatArrayOf(0.764f, -0.206f, 1.181f, 0.8f, 0.8f),
                floatArrayOf(0f, 0f, 1.55f, 0.6f, 1f),
            )
            val factors = arrayOf("stripeDivergent", "stripeThickness", "highlightThickness", "highlightStrength", "alpha")
            val colors = arrayOf("baseColor", "stripeColor1", "stripeColor2", "stripeColor3", "highlightColor")
            for (s in 0 until 3) {
                val v = states[s]
                System.arraycopy(geometry[s], 0, v, 0, 5)
                val obj = cfg.getJSONObject(names[s])
                for (i in 0 until 5) v[5 + i] = obj.getDouble(factors[i]).toFloat()
                for (i in 0 until 5) putColor(v, 10 + 4 * i, obj.getString(colors[i]))
                for (r in 0 until 4) {
                    val g = obj.getJSONObject("rotate_${90 * r}")
                    putColor(v, 30 + r * 8, g.getString("startColor"))
                    putColor(v, 34 + r * 8, g.getString("endColor"))
                }
                if (phoenix) {
                    for (i in NOISE_UNIFORMS.indices) v[62 + i] = obj.getDouble(NOISE_UNIFORMS[i]).toFloat()
                    for (i in FLOW_UNIFORMS.indices) putColor(v, 69 + i * 4, obj.getString(FLOW_UNIFORMS[i]))
                    for (i in FACTOR2_UNIFORMS.indices) v[85 + i] = obj.getDouble(FACTOR2_UNIFORMS[i]).toFloat()
                    val cam = obj.getJSONArray("cameraPos")
                    for (i in 0 until 3) v[91 + i] = cam.getDouble(i).toFloat()
                    v[94] = obj.getDouble("cameraZoom").toFloat()
                }
            }
        } catch (e: JSONException) {
            throw IOException("Invalid Cosmic/Phoenix config for v$variant", e)
        }
    }

    private fun putColor(dst: FloatArray, offset: Int, hex: String) {
        val c = Color.parseColor(hex)
        dst[offset] = Color.red(c) / 255f
        dst[offset + 1] = Color.green(c) / 255f
        dst[offset + 2] = Color.blue(c) / 255f
        dst[offset + 3] = Color.alpha(c) / 255f
    }

    private fun bindAttr(p: AliveDynamicGl, name: String, size: Int, stride: Int, offset: Int) {
        val loc = GLES30.glGetAttribLocation(p.id, name)
        if (loc >= 0) {
            GLES30.glEnableVertexAttribArray(loc)
            GLES30.glVertexAttribPointer(loc, size, GLES30.GL_FLOAT, false, stride, offset)
        }
    }

    override fun change(scene: Int, animate: Boolean) {
        var next = scene.coerceIn(0, 2)
        if (keepLock && next == 2) next = 1
        if (next == mode) return
        val prev = mode
        mode = next
        System.arraycopy(values, 0, from, 0, SIZE)
        transitionTime.restart()
        posMs = 1000; scaleMs = 1000; bgMs = 1000; matMs = 1000; scaleDelay = 0
        posCurve = smooth; scaleCurve = smooth; bgCurve = smooth; matCurve = smooth
        when {
            next == 0 -> {
                val ms = if (prev == 2) 600 else 700
                posMs = ms; scaleMs = ms; bgMs = ms; matMs = ms
                val c = if (prev == 2) PathInterpolator(0.08f, 0.42f, 0.23f, 1.02f)
                else PathInterpolator(0.52f, 0.01f, 0.21f, 0.99f)
                posCurve = c; scaleCurve = c; bgCurve = c
                if (prev == 2) {
                    bgMs = 0
                    matCurve = c
                }
            }
            next == 1 && prev == 0 -> {
                posMs = 1200; scaleMs = 1200; bgMs = 1617; matMs = 700
                posCurve = PathInterpolator(0.15f, 0.06f, 0.21f, 1f)
                scaleCurve = PathInterpolator(0.48f, 0.05f, 0.21f, 1f)
                bgCurve = PathInterpolator(0.15f, 0.46f, 0.42f, 1f)
            }
            next == 2 && prev == 0 -> {
                posMs = 950; scaleMs = 950; bgMs = 1200
                val c = PathInterpolator(0.52f, 0.01f, 0.21f, 0.99f)
                posCurve = c; scaleCurve = c
                bgCurve = PathInterpolator(0.33f, 0f, 0.67f, 1f)
            }
            next == 2 && prev == 1 -> {
                posMs = 450; posCurve = PathInterpolator(0.33f, 0f, 0.67f, 1f)
                scaleMs = 433; scaleDelay = 317; scaleCurve = PathInterpolator(0.34f, 0.03f, 0.16f, 1f)
            }
        }
        duration = max(1000, max(posMs, bgMs))
        transitioning = animate
        if (phoenix) {
            cameraMs = 1000; flowMs = 1000; flowFactorsMs = 1000; noiseMs = 1000
            cameraCurve = smooth; flowCurve = smooth; flowFactorsCurve = smooth; noiseCurve = smooth
            when {
                next == 0 -> {
                    cameraMs = if (prev == 2) 850 else 700
                    flowMs = 700; noiseMs = if (prev == 2) 600 else 700; flowFactorsMs = 10
                    cameraCurve = PathInterpolator(0.25f, 0.1f, if (prev == 2) 0.1f else 0.25f, 1f)
                    flowCurve = PathInterpolator(0.25f, 0.1f, 0.25f, 1f)
                    flowFactorsCurve = posCurve; noiseCurve = posCurve
                }
                prev == 0 -> {
                    cameraMs = if (next == 1) 800 else 750
                    flowMs = if (next == 1) 800 else 950
                    flowFactorsMs = 10
                    noiseMs = if (next == 1) 1200 else 950
                    cameraCurve = PathInterpolator(0.25f, 0.03f, 0.24f, 1f)
                    flowCurve = PathInterpolator(0.25f, 0.1f, 0.25f, 1f)
                    flowFactorsCurve = posCurve; noiseCurve = posCurve
                    if (next == 1) bgMs = 1600
                }
                prev == 1 && next == 2 -> {
                    cameraMs = 500; flowMs = 800; flowFactorsMs = 0; noiseMs = 433
                    val c = PathInterpolator(0.25f, 0.1f, 0.25f, 1f)
                    cameraCurve = c; flowCurve = c
                    flowFactorsCurve = scaleCurve; noiseCurve = scaleCurve
                }
                prev == 2 && next == 1 -> {
                    cameraMs = 500; cameraCurve = PathInterpolator(0.25f, 0.1f, 0.25f, 1f)
                    flowFactorsMs = 10; flowFactorsCurve = PathInterpolator(0.34f, 0.03f, 0.16f, 1f)
                }
            }
            duration = max(duration, max(bgMs, max(cameraMs, max(flowMs, noiseMs))))
        }
        if (!animate) System.arraycopy(states[mode], 0, values, 0, SIZE)
    }

    override fun advance(nowNanos: Long, continuous: Boolean) {
        if (transitioning) {
            val ms = transitionTime.advance(nowNanos)
            for (i in 0 until SIZE) {
                var d = when {
                    i < 2 -> posMs
                    i == 2 -> scaleMs
                    i < 5 -> 1000
                    i < 30 -> matMs
                    else -> bgMs
                }
                var curve = when {
                    i < 2 -> posCurve
                    i == 2 -> scaleCurve
                    i < 5 -> smooth
                    i < 30 -> matCurve
                    else -> bgCurve
                }
                if (phoenix && i >= 62) {
                    d = when {
                        i < 69 -> noiseMs
                        i < 85 -> flowMs
                        i < 91 -> flowFactorsMs
                        else -> cameraMs
                    }
                    curve = when {
                        i < 69 -> noiseCurve
                        i < 85 -> flowCurve
                        i < 91 -> flowFactorsCurve
                        else -> cameraCurve
                    }
                }
                val elapsed = ms - if (i == 2) scaleDelay else 0
                val t = if (d == 0) 1f else curve.getInterpolation((elapsed / d).coerceIn(0f, 1f))
                values[i] = from[i] + (states[mode][i] - from[i]) * t
            }
            if (ms >= duration) {
                System.arraycopy(states[mode], 0, values, 0, SIZE)
                transitioning = false
            }
        }
        val speed = if (transitioning || continuous) 1f else 0f
        val delta = if (lastNanos == 0L) 0f else min(0.05f, max(0f, (nowNanos - lastNanos) / 1_000_000_000f)) * speed
        lastNanos = nowNanos
        time += delta
        angle = (angle + delta * 30f * values[3]) % 360f
    }

    override fun active(continuous: Boolean): Boolean = transitioning || continuous

    override fun isTransitioning(): Boolean = transitioning

    override fun render() {
        val bg = background ?: return
        val sph = sphere ?: return
        val v = values
        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glColorMask(true, true, true, true)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)

        bg.use()
        bg.matrix("u_projectionViewMatrix", bgMatrix)
        GLES30.glUniform2f(bg.at("u_start_pos"), 0f, 0f)
        GLES30.glUniform2f(bg.at("u_end_pos"), 0.5f, 1f)
        computeGradient(v, 0)
        bg.color("u_start_color", colorTmp, 0)
        computeGradient(v, 4)
        bg.color("u_end_color", colorTmp, 0)
        GLES30.glBindVertexArray(arrays[1])
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_CULL_FACE)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        sph.use()
        if (phoenix) {
            val half = 720f * v[94]
            val vertical = half * height / width.toFloat()
            Matrix.orthoM(projection, 0, -half, half, -vertical, vertical, 0f, height * 8f)
            Matrix.setLookAtM(view, 0, v[91], v[92], v[93], v[91] - 1f, v[92], v[93], 0f, 1f, 0f)
            Matrix.multiplyMM(pv, 0, projection, 0, view, 0)
        }
        sph.matrix("u_projectionViewMatrix", pv)
        Matrix.setRotateM(model, 0, if (phoenix) 90f else -angle, 0f, 1f, 0f)
        sph.matrix("u_modelMatrix", model)
        if (phoenix) {
            GLES30.glUniform3f(sph.at("u_eye_position"), 0f, 0f, 1000f)
        } else {
            val rad = Math.toRadians(angle.toDouble())
            GLES30.glUniform3f(sph.at("u_eye_position"), 1000f * cos(rad).toFloat(), 0f, -1000f * sin(rad).toFloat())
        }
        GLES30.glUniform3f(sph.at("u_translation"), v[0] * width, v[1] * height, 0f)
        sph.f("u_scale", v[2] * width * 0.85f)
        val t = time % 7200f
        sph.f("u_time", if (t < 3600f) t else 7200f - t)
        sph.f("u_noise_amplitude", v[4])
        sph.f("u_stripe_divergent", v[5])
        sph.f("u_stripe_thickness", v[6])
        sph.f("u_highlight_thickness", v[7])
        sph.f("u_highlight_strength", v[8])
        sph.f("u_alpha", v[9])
        sph.color("u_base_color", v, 10)
        sph.color("u_stripe_color_1", v, 14)
        sph.color("u_stripe_color_2", v, 18)
        sph.color("u_stripe_color_3", v, 22)
        sph.color("u_highlight_color", v, 26)
        if (phoenix) {
            for (i in NOISE_UNIFORMS.indices) sph.f(NOISE_UNIFORMS[i], v[62 + i])
            for (i in FLOW_UNIFORMS.indices) sph.color(FLOW_UNIFORMS[i], v, 69 + i * 4)
            for (i in FACTOR2_UNIFORMS.indices) sph.f(FACTOR2_UNIFORMS[i], v[85 + i])
            GLES30.glUniform2f(sph.at("u_resolution"), width.toFloat(), height.toFloat())
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, noiseTex[0])
            GLES30.glUniform1i(sph.at("u_Texture2D"), 0)
        }
        GLES30.glBindVertexArray(arrays[0])
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, indexCount, indexType, 0)
        if (phoenix) GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        finalizeDynamicOpaqueAlpha()
    }

    private fun computeGradient(v: FloatArray, end: Int) {
        val quadrant = (angle / 90f).toInt() % 4
        val next = (quadrant + 1) % 4
        val mix = (angle % 90f) / 90f
        for (i in 0 until 4) {
            colorTmp[i] = v[30 + quadrant * 8 + end + i] * (1f - mix) + v[30 + next * 8 + end + i] * mix
        }
    }

    override fun close() {
        sphere?.close(); sphere = null
        background?.close(); background = null
        GLES30.glDeleteBuffers(3, buffers, 0)
        GLES30.glDeleteVertexArrays(2, arrays, 0)
        GLES30.glDeleteTextures(1, noiseTex, 0)
    }
}

// ───────────────────────────── Bubble 气泡流光（v201 波子汽水等）─────────────────────────────

private class BubbleScene(
    assets: AssetManager,
    variant: Int,
    dark: Boolean,
    private val width: Int,
    private val height: Int,
    initialScene: Int,
    private val keepLock: Boolean,
) : AliveDynamicScene {

    private companion object {
        const val STRIDE = 36
        const val SIZE = STRIDE * 3 + 52
        val BG_UNIFORMS = arrayOf(
            "u_color_a_inner", "u_color_a_cp1", "u_color_a_cp2", "u_color_a_cp3", "u_color_a_cp4", "u_color_a_outer",
            "u_color_b_inner", "u_color_b_cp1", "u_color_b_cp2", "u_color_b_cp3", "u_color_b_cp4", "u_color_b_outer",
            "u_vignette_color",
        )
        val LIGHT_COLOR = arrayOf("u_lightColor1", "u_lightColor2", "u_lightColor3")
        val LIGHT_POSITION = arrayOf("u_lightLocation1", "u_lightLocation2", "u_lightLocation3")
        val LIGHT_RADIUS = arrayOf("u_lightRadius1", "u_lightRadius2", "u_lightRadius3")
        val ORDER = intArrayOf(2, 0, 1)
        val OSCILLATION = floatArrayOf(0.5767f, 0.2976f, 0.3787f)
    }

    private val values = FloatArray(SIZE)
    private val from = FloatArray(SIZE)
    private val states = Array(3) { FloatArray(SIZE) }
    private val durations = Array(3) { IntArray(3) }
    private val delays = Array(3) { IntArray(3) }
    private val smooth = Interpolator { t -> (0.5 - 0.5 * cos(Math.PI * t)).toFloat() }
    private val curves = Array(3) { Array<Interpolator>(3) { smooth } }

    private var mode = 0
    private var previous = 0
    private var totalMs = 0
    private var bgDuration = 300
    private var bgDelay = 0
    private var bgCurve: Interpolator = smooth
    private var lastNanos = 0L
    private val transitionTime = AliveDynamicTransitionTime()
    private var moving = false
    private var time = 0f

    private var bubble: AliveDynamicGl? = null
    private var background: AliveDynamicGl? = null
    private val arrays = IntArray(2)
    private val buffers = IntArray(4)
    private val projection = FloatArray(16)
    private val view = FloatArray(16)
    private val pv = FloatArray(16)
    private val bgProjection = FloatArray(16)
    private val transform = FloatArray(16)
    private var sphereCount = 0
    private var diskCount = 0

    init {
        try {
            loadConfig(assets, variant, dark)
            mode = if (keepLock && initialScene == 2) 1 else initialScene.coerceIn(0, 2)
            previous = mode
            System.arraycopy(states[mode], 0, values, 0, SIZE)

            val bub = AliveDynamicGl(assets, "shader/bubble/bubble_vertex.glsl", "shader/bubble/bubble_frag.glsl")
            bubble = bub
            val bg = AliveDynamicGl(assets, "soundviz/disk.vert", "soundviz/disk.frag")
            background = bg

            GLES30.glGenVertexArrays(2, arrays, 0)
            GLES30.glGenBuffers(4, buffers, 0)

            val sphereVerts = FloatArray(49 * 49 * 8)
            val sphereIdx = ShortArray(48 * 48 * 6)
            var at = 0
            for (y in 0..48) {
                for (x in 0..48) {
                    val lat = Math.PI * y / 48.0
                    val lon = 2.0 * Math.PI * x / 48.0
                    val px = (sin(lat) * cos(lon)).toFloat()
                    val py = cos(lat).toFloat()
                    val pz = (sin(lat) * sin(lon)).toFloat()
                    sphereVerts[at++] = px; sphereVerts[at++] = py; sphereVerts[at++] = pz
                    sphereVerts[at++] = px; sphereVerts[at++] = py; sphereVerts[at++] = pz
                    sphereVerts[at++] = 1f - x / 48f; sphereVerts[at++] = y / 48f
                }
            }
            at = 0
            for (y in 0 until 48) {
                for (x in 0 until 48) {
                    val a = y * 49 + x
                    val b = a + 49
                    sphereIdx[at++] = a.toShort()
                    sphereIdx[at++] = (a + 1).toShort()
                    sphereIdx[at++] = b.toShort()
                    sphereIdx[at++] = (a + 1).toShort()
                    sphereIdx[at++] = (b + 1).toShort()
                    sphereIdx[at++] = b.toShort()
                }
            }
            sphereCount = sphereIdx.size
            upload(0, sphereVerts, sphereIdx)
            bindAttr(bub, "a_position", 3, 32, 0)
            bindAttr(bub, "a_normal", 3, 32, 12)
            bindAttr(bub, "a_texCoord0", 2, 32, 24)

            val diskVerts = FloatArray(100 * 2 * 5)
            val diskIdx = ShortArray(99 * 6)
            at = 0
            for (x in 0 until 100) {
                for (y in 0 until 2) {
                    diskVerts[at++] = 7f * x / 99f - 3.5f
                    diskVerts[at++] = y * 4f - 2f
                    diskVerts[at++] = 0f
                    diskVerts[at++] = x / 99f
                    diskVerts[at++] = 1f - y
                }
            }
            at = 0
            for (x in 0 until 99) {
                val a = x * 2
                val b = a + 2
                diskIdx[at++] = a.toShort()
                diskIdx[at++] = (b + 1).toShort()
                diskIdx[at++] = (a + 1).toShort()
                diskIdx[at++] = (b + 1).toShort()
                diskIdx[at++] = a.toShort()
                diskIdx[at++] = b.toShort()
            }
            diskCount = diskIdx.size
            upload(1, diskVerts, diskIdx)
            bindAttr(bg, "a_position", 3, 20, 0)
            bindAttr(bg, "a_texCoord0", 2, 20, 12)

            GLES30.glBindVertexArray(0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

            val worldHeight = 1080f * height / width
            Matrix.orthoM(projection, 0, -540f, 540f, -worldHeight / 2f, worldHeight / 2f, 0f, 2160f)
            Matrix.setLookAtM(view, 0, 0f, 0f, 1080f, 0f, 0f, 0f, 0f, 1f, 0f)
            Matrix.multiplyMM(pv, 0, projection, 0, view, 0)
            val aspect = width.toFloat() / height
            val bgHeight = 19.6f / sqrt(1f + aspect * aspect) * if (width < height) 0.937f else 0.7f
            Matrix.orthoM(bgProjection, 0, -bgHeight * aspect / 2f, bgHeight * aspect / 2f, -bgHeight / 2f, bgHeight / 2f, -1f, 1f)
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    private fun loadConfig(assets: AssetManager, variant: Int, dark: Boolean) {
        try {
            val arr = JSONArray(AliveDynamicGl.text(assets, "bubble/v$variant${if (dark) "_dark" else ""}.json"))
            for (s in 0 until 3) {
                val entry = arr.getJSONObject(s)
                val spheres = entry.getJSONArray("spheres")
                for (b in 0 until 3) {
                    val data = spheres.getJSONArray(b)
                    if (data.length() != STRIDE) throw JSONException("Bubble preset size mismatch")
                    for (i in 0 until STRIDE) states[s][b * STRIDE + i] = data.getDouble(i).toFloat()
                }
                val bg = entry.getJSONArray("background")
                for (i in 0 until 52) states[s][108 + i] = bg.getDouble(i).toFloat()
            }
        } catch (e: JSONException) {
            throw IOException("Invalid Bubble config for v$variant", e)
        }
    }

    private fun upload(slot: Int, vertices: FloatArray, indices: ShortArray) {
        val v = ByteBuffer.allocateDirect(vertices.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        v.put(vertices).flip()
        val idx = ByteBuffer.allocateDirect(indices.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
        idx.put(indices).flip()
        GLES30.glBindVertexArray(arrays[slot])
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffers[slot * 2])
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, vertices.size * 4, v, GLES30.GL_STATIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, buffers[slot * 2 + 1])
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, indices.size * 2, idx, GLES30.GL_STATIC_DRAW)
    }

    private fun bindAttr(p: AliveDynamicGl, name: String, size: Int, stride: Int, offset: Int) {
        val loc = GLES30.glGetAttribLocation(p.id, name)
        if (loc >= 0) {
            GLES30.glEnableVertexAttribArray(loc)
            GLES30.glVertexAttribPointer(loc, size, GLES30.GL_FLOAT, false, stride, offset)
        }
    }

    private fun track(b: Int, comp: Int, ms: Int, wait: Int, curve: Interpolator) {
        durations[b][comp] = ms
        delays[b][comp] = wait
        curves[b][comp] = curve
    }

    override fun change(scene: Int, animate: Boolean) {
        var next = scene.coerceIn(0, 2)
        if (keepLock && next == 2) next = 1
        if (next == mode) return
        previous = mode
        mode = next
        System.arraycopy(values, 0, from, 0, SIZE)
        transitionTime.restart()
        moving = animate
        bgDuration = 300
        bgDelay = 0
        bgCurve = smooth
        for (b in 0 until 3) for (c in 0 until 3) track(b, c, 300, 0, smooth)

        val position = PathInterpolator(0.52f, 0.1f, 0.21f, 0.99f)
        val scale = PathInterpolator(0.52f, 0.07f, 0.21f, 0.99f)
        val linear = PathInterpolator(0.33f, 0f, 0.67f, 1f)
        when {
            previous == 0 -> {
                track(0, 0, 1400, 0, position)
                track(0, 1, 1400, 0, scale)
                track(2, 0, 1400, 260, position)
                track(2, 2, 678, 582, linear)
                bgDuration = 833
                bgDelay = 230
                bgCurve = PathInterpolator(0.17f, 0.17f, 0.67f, 1f)
                if (mode == 2) {
                    track(1, 1, 1850, 0, PathInterpolator(0.4f, 0.15f, 0.24f, 0.98f))
                    track(1, 2, 1850, 0, linear)
                }
            }
            mode == 0 -> {
                track(0, 0, 700, 0, position)
                track(0, 1, 700, 0, PathInterpolator(0.52f, 0.07f, 0.21f, 1.01f))
                track(2, 0, 523, 0, position)
                track(2, 2, 261, 0, linear)
                bgDuration = 523
                bgCurve = linear
            }
            previous == 1 && mode == 2 -> {
                val expand = PathInterpolator(0.4f, -0.15f, 0.24f, 1.02f)
                track(0, 0, 1883, 300, expand)
                track(0, 1, 1883, 300, expand)
                track(1, 1, 1850, 0, PathInterpolator(0.4f, 0.15f, 0.24f, 0.98f))
                track(1, 2, 1850, 0, linear)
                track(2, 0, 1883, 0, expand)
                track(2, 1, 1883, 0, PathInterpolator(0.4f, 0.21f, 0.24f, 0.97f))
                bgDuration = 1200
            }
        }
        totalMs = bgDelay + bgDuration
        for (b in 0 until 3) {
            val longest = max(durations[b][0], max(durations[b][1], durations[b][2]))
            val start = if (previous == 0 && b == 2) 260 else if (previous == 1 && mode == 2 && b == 0) 300 else 0
            for (c in 0 until 3) {
                if (durations[b][c] == 300) {
                    durations[b][c] = longest
                    delays[b][c] = start
                }
                totalMs = max(totalMs, delays[b][c] + durations[b][c])
            }
        }
        if (!animate) System.arraycopy(states[mode], 0, values, 0, SIZE)
    }

    private fun fraction(elapsed: Float, ms: Int, wait: Int, curve: Interpolator): Float =
        curve.getInterpolation(((elapsed - wait) / max(1, ms)).coerceIn(0f, 1f))

    override fun advance(nowNanos: Long, continuous: Boolean) {
        if (moving) {
            val elapsed = transitionTime.advance(nowNanos)
            for (b in 0 until 3) {
                val offset = b * STRIDE
                val longest = max(durations[b][0], max(durations[b][1], durations[b][2]))
                val earliest = min(delays[b][0], min(delays[b][1], delays[b][2]))
                val other = fraction(elapsed, longest, earliest, smooth)
                for (i in 0 until STRIDE) {
                    val comp = when {
                        i < 2 -> 0
                        i == 3 -> 1
                        i == 4 -> 2
                        else -> -1
                    }
                    val t = if (comp < 0) other else fraction(elapsed, durations[b][comp], delays[b][comp], curves[b][comp])
                    values[offset + i] = if (b == 2 && previous == 1 && mode == 2 && i < 2) {
                        val inv = 1f - t
                        val ctrl = if (i == 0) 1006f else 422f
                        inv * inv * from[offset + i] + 2f * t * inv * ctrl + t * t * states[mode][offset + i]
                    } else {
                        from[offset + i] + (states[mode][offset + i] - from[offset + i]) * t
                    }
                }
            }
            val bgT = fraction(elapsed, bgDuration, bgDelay, bgCurve)
            for (i in 108 until SIZE) values[i] = from[i] + (states[mode][i] - from[i]) * bgT
            if (elapsed >= totalMs) {
                System.arraycopy(states[mode], 0, values, 0, SIZE)
                moving = false
            }
        }
        val speed = if (moving || continuous) 1f else 0f
        val delta = if (lastNanos == 0L) 0f else min(0.05f, max(0f, (nowNanos - lastNanos) / 1_000_000_000f)) * speed
        lastNanos = nowNanos
        time += delta * 0.4f
    }

    override fun active(continuous: Boolean): Boolean = moving || continuous

    override fun isTransitioning(): Boolean = moving

    override fun render() {
        val bg = background ?: return
        val bub = bubble ?: return
        val v = values
        val t = 106f + time
        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glColorMask(true, true, true, true)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        GLES30.glColorMask(true, true, true, false)

        bg.use()
        bg.matrix("u_projTrans", bgProjection)
        val rot = (25.0 * 0.5 * (cos(t * 0.025 * 2.0 * Math.PI) + 1.0) * sign(cos(t * 0.025 * Math.PI))).toFloat()
        Matrix.setRotateM(transform, 0, rot, 0f, 0f, 1f)
        Matrix.scaleM(transform, 0, 3.5f, 4.9f, 1f)
        bg.matrix("u_transform", transform)
        bg.f("u_time", t)
        bg.f("u_seed", 40f)
        bg.f("u_phase", 0.65f - (time * 0.01f % 1f) * (2.0 * Math.PI).toFloat())
        GLES30.glUniform2f(bg.at("u_resolution"), width.toFloat(), height.toFloat())
        for (i in BG_UNIFORMS.indices) bg.color(BG_UNIFORMS[i], v, 108 + i * 4)
        GLES30.glBindVertexArray(arrays[1])
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, diskCount, GLES30.GL_UNSIGNED_SHORT, 0)

        bub.use()
        bub.matrix("u_projectionViewMatrix", pv)
        GLES30.glEnable(GLES30.GL_CULL_FACE)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glBindVertexArray(arrays[0])
        for (layer in ORDER) {
            val offset = layer * STRIDE
            if (v[offset + 4] <= 0f) continue
            val phase = time * OSCILLATION[layer] * 3f
            GLES30.glUniform4f(
                bub.at("u_location"),
                v[offset] + sin((phase + 4.2345f).toDouble()).toFloat() * 56f,
                v[offset + 1] + cos((phase + 35.7567f).toDouble()).toFloat() * 56f,
                v[offset + 2],
                v[offset + 3],
            )
            bub.f("u_alpha", v[offset + 4])
            bub.color("u_materialColor", v, offset + 5)
            for (light in 0 until 3) {
                val p = offset + 9 + light * 9
                bub.color(LIGHT_COLOR[light], v, p)
                GLES30.glUniform4f(bub.at(LIGHT_POSITION[light]), v[p + 4], v[p + 5], v[p + 6], v[p + 7])
                bub.f(LIGHT_RADIUS[light], v[p + 8])
            }
            GLES30.glDrawElements(GLES30.GL_TRIANGLES, sphereCount, GLES30.GL_UNSIGNED_SHORT, 0)
        }
        finalizeDynamicOpaqueAlpha()
    }

    override fun close() {
        bubble?.close(); bubble = null
        background?.close(); background = null
        GLES30.glDeleteBuffers(4, buffers, 0)
        GLES30.glDeleteVertexArrays(2, arrays, 0)
    }
}
