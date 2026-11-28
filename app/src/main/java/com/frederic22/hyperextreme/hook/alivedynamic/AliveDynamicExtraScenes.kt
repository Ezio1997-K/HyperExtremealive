package com.frederic22.hyperextreme.hook.alivedynamic

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.GLES30
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.withSign

// ───────────────────────────── Gradient 流彩渐变（301–303：大漠 / 极光 / 远海）─────────────────────────────

internal class GradientScene(
    assets: AssetManager,
    variant: Int,
    dark: Boolean,
    private val width: Int,
    private val height: Int,
) : AliveDynamicScene {

    private companion object {
        const val COLUMNS = 100
        val COLOR_NAMES = arrayOf(
            "a_inner", "b_inner", "a_cp1", "b_cp1", "a_cp2", "b_cp2",
            "a_cp3", "b_cp3", "a_cp4", "b_cp4", "a_cp5", "b_cp5",
            "a_cp6", "b_cp6", "a_outer", "b_outer",
        )
    }

    private val splines = arrayOfNulls<GradientSpline>(6)
    private val palette = FloatArray(64)
    private val initial = Array(6) { FloatArray(5) }
    private val points = Array(6) { FloatArray(5) }
    private val waves = Array(6) { FloatArray(5) }
    private var seconds = 0.0
    private var shapeSeconds = 0.0
    private var lastNanos = -1L

    private var shader: AliveDynamicGl? = null
    private val vao = IntArray(1)
    private val vbo = IntArray(1)
    private val projection = FloatArray(16)
    private val coeffLocs = Array(6) { IntArray(4) }

    init {
        val slug = when (variant) {
            301 -> "damos"
            302 -> "jiguang"
            303 -> "yuanhai"
            else -> throw IOException("Unknown Gradient variant: $variant")
        }
        try {
            loadConfig(assets, slug)
            val s = AliveDynamicGl(assets, "shader/gradient/gradient.vert", "shader/gradient/gradient.frag")
            shader = s

            val vertices = ByteBuffer.allocateDirect(COLUMNS * 2 * 4 * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
            for (col in 0 until COLUMNS) {
                val u = col / (COLUMNS - 1).toFloat()
                vertices.put(u * 2f - 1f).put(-1f).put(u).put(1f)
                vertices.put(u * 2f - 1f).put(1f).put(u).put(0f)
            }
            vertices.flip()

            GLES30.glGenVertexArrays(1, vao, 0)
            GLES30.glBindVertexArray(vao[0])
            GLES30.glGenBuffers(1, vbo, 0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[0])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, vertices.remaining() * 4, vertices, GLES30.GL_STATIC_DRAW)
            bindAttr(s, "a_position", 0)
            bindAttr(s, "a_texCoord0", 8)
            GLES30.glBindVertexArray(0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

            Matrix.setIdentityM(projection, 0)
            if (width > height) {
                val aspect = width / height.toFloat()
                projection[5] = aspect * aspect
            }

            s.use()
            s.matrix("u_projection_view_matrix", projection)
            s.f("u_dark_strength", if (dark) 1f else 0f)
            for (i in COLOR_NAMES.indices) {
                s.color("u_color_${COLOR_NAMES[i]}", palette, i * 4)
            }
            for (curve in 0 until 6) {
                val sp = splines[curve]!!
                for (seg in 0 until 4) {
                    val prefix = "u_spline${curve + 1}.func${seg + 1}"
                    s.f("$prefix.from", sp.knots[seg])
                    s.f("$prefix.to", sp.knots[seg + 1])
                    coeffLocs[curve][seg] = s.at("$prefix.coefficients")
                }
            }
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    private fun loadConfig(assets: AssetManager, slug: String) {
        try {
            val cfg = JSONObject(AliveDynamicGl.text(assets, "gradient/$slug.json"))
            val colors = cfg.getJSONObject("colors")
            for (i in COLOR_NAMES.indices) {
                val rgba = colors.getJSONArray(COLOR_NAMES[i])
                for (c in 0 until 4) palette[i * 4 + c] = rgba.getDouble(c).toFloat()
            }
            val splineObj = cfg.getJSONObject("splines")
            for (curve in 0 until 6) {
                val src = splineObj.getJSONObject("spline${curve + 1}")
                val xArr = src.getJSONArray("x")
                val yArr = src.getJSONArray("y")
                val knots = FloatArray(5) { i -> xArr.getDouble(i).toFloat() / 1080f }
                for (i in 0 until 5) initial[curve][i] = yArr.getDouble(i).toFloat()
                splines[curve] = GradientSpline(knots)
            }
            updateSplines(0f)
        } catch (e: JSONException) {
            throw IOException("Invalid Gradient config: $slug", e)
        }
    }

    private fun bindAttr(s: AliveDynamicGl, name: String, offset: Int) {
        val loc = GLES30.glGetAttribLocation(s.id, name)
        if (loc < 0) throw IOException("Missing Gradient attribute: $name")
        GLES30.glEnableVertexAttribArray(loc)
        GLES30.glVertexAttribPointer(loc, 2, GLES30.GL_FLOAT, false, 16, offset)
    }

    private fun wave(x: Float, amplitude: Float, frequency: Float, phase: Float, center: Float): Float =
        (amplitude * sin((frequency * x + phase).toDouble()) + center).toFloat()

    private fun mixWave(x: Float, t: Float, modulation: Double): Float =
        0.5f + 0.5f * wave(
            x,
            (sin(modulation * t) * 0.20000000298023224 + 0.8).toFloat(),
            ((sin(t * 0.22 + 444.0) * 0.20000000298023224 + 0.8) * 0.0029088822193443775).toFloat(),
            t * 0.6f + 1.5707964f,
            0f,
        )

    private fun updateSplines(t: Float) {
        val phase = t % 30f
        var blend = when {
            phase < 5f -> phase / 5f
            phase < 25f -> 1f
            else -> (30f - phase) / 5f
        }
        if (phase < 5f) blend = blend * blend * (3f - 2f * blend)
        val knots0 = splines[0]!!.knots
        for (p in 0 until 5) {
            val x = knots0[p] * 1080f
            waves[0][p] = wave(
                x,
                ((sin(t * 0.5) * 0.20000000298023224 + 0.8) * -100.0).toFloat(),
                ((sin(t * 0.3) * 0.4000000059604645 + 0.6) * 0.005817764438688755).toFloat(),
                t + 1.5707964f,
                300f,
            )
            waves[4][p] = wave(
                x,
                ((sin(t * 0.2) * 0.20000000298023224 + 0.8) * -525.0).toFloat(),
                ((sin(t * 0.32) * 0.20000000298023224 + 0.8) * 0.0029088822193443775).toFloat(),
                t * 0.6f + 1.5707964f,
                1375f,
            )
            waves[5][p] = wave(
                x,
                ((sin(t * 0.3) * 0.20000000298023224 + 0.8) * -100.0).toFloat(),
                ((sin(t * 0.3) * 0.4000000059604645 + 0.6) * 0.005817764438688755).toFloat(),
                -t,
                2050f,
            )
            waves[2][p] = waves[0][p] + 100f + (waves[4][p] - waves[0][p] - 300f) * mixWave(x, t, 0.4)
            waves[1][p] = waves[0][p] + 50f + (waves[2][p] - waves[0][p] - 100f) * mixWave(x, t, 0.2)
            waves[3][p] = waves[2][p] + 100f + (waves[4][p] - waves[2][p] - 200f) * mixWave(x, t, 0.3)
            for (c in 0 until 6) {
                points[c][p] = (initial[c][p] + (waves[c][p] - initial[c][p]) * blend) / 2340f
            }
        }
        for (c in 0 until 6) {
            splines[c]!!.interpolate(points[c])
        }
    }

    override fun change(scene: Int, animate: Boolean) {
        if (scene == 0) {
            lastNanos = -1L
        }
    }

    /** 预览用：直接推进到指定秒数，使 AOD / 锁屏 / 桌面三态呈现不同流动相位。 */
    internal fun seekPreviewSeconds(sec: Float) {
        seconds = sec.toDouble()
        shapeSeconds = sec.toDouble()
        updateSplines(sec)
    }

    override fun advance(nowNanos: Long, continuous: Boolean) {
        if (lastNanos >= 0L) {
            val delta = max(0.0, (nowNanos - lastNanos) / 1_000_000_000.0)
            val speed = if (continuous) 1.0 else 0.0
            seconds += delta * speed
            shapeSeconds += min(0.05, delta) * speed
        }
        lastNanos = nowNanos
        updateSplines(shapeSeconds.toFloat())
    }

    override fun active(continuous: Boolean): Boolean = continuous

    override fun isTransitioning(): Boolean = false

    override fun render() {
        val s = shader ?: return
        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glColorMask(true, true, true, true)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        s.use()
        s.f("u_time", seconds.toFloat())
        for (curve in 0 until 6) {
            val coeffs = splines[curve]!!.coefficients
            for (seg in 0 until 4) {
                val loc = coeffLocs[curve][seg]
                if (loc >= 0) GLES30.glUniform4fv(loc, 1, coeffs, seg * 4)
            }
        }
        GLES30.glBindVertexArray(vao[0])
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, COLUMNS * 2)
        finalizeDynamicOpaqueAlpha()
    }

    override fun close() {
        shader?.close(); shader = null
        GLES30.glDeleteBuffers(1, vbo, 0)
        GLES30.glDeleteVertexArrays(1, vao, 0)
    }
}

private class GradientSpline(x: FloatArray) {
    val knots: FloatArray = x.clone()
    val coefficients: FloatArray
    private val span: DoubleArray
    private val upper: DoubleArray
    private val rhs: DoubleArray
    private val curvature: DoubleArray

    init {
        require(x.size >= 3) { "Spline needs at least three knots" }
        val n = x.size
        coefficients = FloatArray((n - 1) * 4)
        span = DoubleArray(n - 1)
        upper = DoubleArray(n)
        rhs = DoubleArray(n)
        curvature = DoubleArray(n)
        for (i in 0 until n) {
            require(x[i].isFinite() && (i == 0 || x[i] > x[i - 1])) { "Spline knots must increase" }
            if (i > 0) span[i - 1] = (x[i] - x[i - 1]).toDouble()
        }
    }

    fun interpolate(y: FloatArray) {
        val n = knots.size - 1
        for (i in 1 until n) {
            val diag = 2.0 * (span[i - 1] + span[i]) - span[i - 1] * upper[i - 1]
            upper[i] = span[i] / diag
            rhs[i] = (3.0 * (((y[i + 1] - y[i]).toDouble() / span[i]) - ((y[i] - y[i - 1]).toDouble() / span[i - 1])) - span[i - 1] * rhs[i - 1]) / diag
        }
        curvature[n] = 0.0
        for (i in n - 1 downTo 0) {
            curvature[i] = rhs[i] - upper[i] * curvature[i + 1]
            val off = i * 4
            coefficients[off] = y[i]
            coefficients[off + 1] = (((y[i + 1] - y[i]).toDouble() / span[i]) - span[i] * (curvature[i + 1] + 2.0 * curvature[i]) / 3.0).toFloat()
            coefficients[off + 2] = curvature[i].toFloat()
            coefficients[off + 3] = ((curvature[i + 1] - curvature[i]) / (3.0 * span[i])).toFloat()
        }
    }
}

// ───────────────────────────── Stereo 3D 立体（501–503：山境 / 丘壑 / 层峦）─────────────────────────────

internal class StereoScene(
    assets: AssetManager,
    variant: Int,
    dark: Boolean,
    private val width: Int,
    private val height: Int,
    initialScene: Int,
    private val keepLock: Boolean,
    private val glHandler: Handler? = null,
    private val onGyroIdle: () -> Unit = {},
) : AliveDynamicScene {

    private companion object {
        const val STILLNESS_TIMEOUT_MS = 750L
    }

    private var sceneMode = initialScene.coerceIn(0, 2)
    private var scale = if (sceneMode == 2 && !keepLock) 1f else 0.87f
    private var fromScale = scale
    private var targetScale = scale
    private var elapsed = 0f
    private var duration = 0f
    private var unlock = false

    private var x = 0f
    private var y = 0f
    private var z = 1f
    private var rx = 0f
    private var ry = 0f
    private var rz = 0f
    private var quiet = 1f
    private var sensorAge = 1f
    private var lastNanos = -1L
    private var sensorStamp = -1L
    private var moving = false
    private var stillnessTask: Runnable? = null

    private var split: AliveDynamicGl? = null
    private var compose: AliveDynamicGl? = null
    private val textures = IntArray(3)
    private val framebuffer = IntArray(1)
    private val vaos = IntArray(2)
    private val vbo = IntArray(1)
    private val crop = FloatArray(16)
    private val flip = FloatArray(16)
    private var cropX = 0.96f
    private var cropY = 0.96f

    init {
        val version = if (variant in 501..503) variant - 497 else variant
        if (version !in 4..6) throw IOException("Unknown Stereo variant: $variant")
        try {
            val sp = AliveDynamicGl(assets, "stereo/vertex_split.glsl", "stereo/fragment_mixformanual.glsl")
            split = sp
            val cp = AliveDynamicGl(assets, "stereo/vertex.glsl", "stereo/fragment_blur.glsl")
            compose = cp

            GLES30.glGenTextures(3, textures, 0)
            val main = loadBitmap(assets, "stereo/mz_stereo_main_v$version.webp")
            val imageW = main.width
            val imageH = main.height
            uploadTexture(textures[0], main)

            var depth = loadBitmap(assets, "stereo/mz_stereo_depth_v$version.png")
            if (depth.width < imageW) {
                val scaled = Bitmap.createScaledBitmap(depth, imageW, imageH, true)
                if (scaled !== depth) depth.recycle()
                depth = scaled
            }
            uploadTexture(textures[1], depth)

            cropX = 0.96f
            cropY = 0.96f
            if (imageW / imageH.toFloat() > width / height.toFloat()) {
                cropX *= imageH * width.toFloat() / (height * imageW.toFloat())
            } else {
                cropY *= imageW * height.toFloat() / (width * imageH.toFloat())
            }

            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textures[2])
            applyTexParams()
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, width, height, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
            GLES30.glGenFramebuffers(1, framebuffer, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer[0])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, textures[2], 0)
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                throw IOException("Stereo framebuffer incomplete")
            }
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

            val verts = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            verts.put(floatArrayOf(-1f, 1f, 0f, 0f, 1f, 1f, 1f, 0f, -1f, -1f, 0f, 1f, 1f, -1f, 1f, 1f)).flip()
            GLES30.glGenBuffers(1, vbo, 0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[0])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, 64, verts, GLES30.GL_STATIC_DRAW)
            GLES30.glGenVertexArrays(2, vaos, 0)
            setupVao(0, sp)
            setupVao(1, cp)
            GLES30.glBindVertexArray(0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

            Matrix.setIdentityM(flip, 0)
            flip[5] = -1f
            flip[10] = -1f

            sp.use()
            sp.matrix("uMVPMatrix", flip)
            sp.f("focus", 0.6f)
            GLES30.glUniform1i(sp.at("texture"), 0)
            GLES30.glUniform1i(sp.at("depthtexture"), 1)

            cp.use()
            cp.f("focus", 0.6f)
            cp.f("u_dark_strength", if (dark) 1f else 0f)
            GLES30.glUniform1i(cp.at("texture"), 0)
            GLES30.glUniform1i(cp.at("oritexture"), 1)
            GLES30.glUniform1i(cp.at("needrepeat"), 0)
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    private fun loadBitmap(assets: AssetManager, relativePath: String): Bitmap {
        val full = ADYN_ASSET_ROOT + relativePath
        return assets.open(full).use { input ->
            val opts = BitmapFactory.Options().apply {
                inScaled = false
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeStream(input, null, opts)
                ?: throw IOException("Invalid Stereo texture: $full")
        }
    }

    private fun applyTexParams() {
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    private fun uploadTexture(tex: Int, bmp: Bitmap) {
        try {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
            applyTexParams()
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
        } finally {
            bmp.recycle()
        }
    }

    private fun setupVao(idx: Int, prog: AliveDynamicGl) {
        GLES30.glBindVertexArray(vaos[idx])
        bindAttr(prog, "aPosition", 0)
        bindAttr(prog, "aTextureCoordinate", 8)
    }

    private fun bindAttr(prog: AliveDynamicGl, name: String, offset: Int) {
        val loc = GLES30.glGetAttribLocation(prog.id, name)
        if (loc < 0) throw IOException("Missing Stereo attribute: $name")
        GLES30.glEnableVertexAttribArray(loc)
        GLES30.glVertexAttribPointer(loc, 2, GLES30.GL_FLOAT, false, 16, offset)
    }

    private fun shiftX(): Float = (-2f * x).coerceIn(-1f, 1f) * 0.04f
    private fun shiftY(): Float = (-y).coerceIn(-1f, 1f) * 0.04f

    override fun needsGyroscope(): Boolean = true

    override fun setVisible(visible: Boolean) {
        if (visible && sceneMode != 0) {
            resetStillnessTimer()
        } else {
            cancelStillnessTimer()
        }
    }

    private fun resetStillnessTimer() {
        val h = glHandler ?: return
        cancelStillnessTimer()
        val task = Runnable {
            stillnessTask = null
            onGyroscopePause()
            onGyroIdle()
        }
        stillnessTask = task
        h.postDelayed(task, STILLNESS_TIMEOUT_MS)
    }

    private fun cancelStillnessTimer() {
        stillnessTask?.let { glHandler?.removeCallbacks(it) }
        stillnessTask = null
    }

    override fun onGyroscope(vx: Float, vy: Float, vz: Float, timestamp: Long) {
        if (sceneMode == 0 || !vx.isFinite() || !vy.isFinite() || !vz.isFinite()) return
        if (sensorStamp < 0L || timestamp <= sensorStamp || timestamp - sensorStamp > 500_000_000L) {
            sensorStamp = timestamp
            sensorAge = 0f
            return
        }
        sensorStamp = timestamp
        sensorAge = 0f
        rx = vx; ry = vy; rz = vz
        if (vx * vx + vy * vy + vz * vz > 0.0004f) {
            quiet = 0f
            moving = true
            resetStillnessTimer()
        }
    }

    override fun onGyroscopePause() {
        cancelStillnessTimer()
        lastNanos = -1L
        sensorStamp = -1L
        sensorAge = 1f
        rx = 0f; ry = 0f; rz = 0f
        quiet = 1f
    }

    override fun change(scene: Int, animate: Boolean) {
        val next = scene.coerceIn(0, 2)
        sceneMode = next
        fromScale = scale
        targetScale = if (next == 2 && !keepLock) 1f else 0.87f
        elapsed = 0f
        unlock = next == 2
        duration = if (animate) (if (unlock) 1.15f else 0.1f) else 0f
        if (duration == 0f) scale = targetScale
        if (next == 0) {
            cancelStillnessTimer()
            rx = 0f; ry = 0f; rz = 0f
            quiet = 1f
        } else {
            resetStillnessTimer()
        }
    }

    override fun advance(nowNanos: Long, continuous: Boolean) {
        val dt = if (lastNanos < 0L) 0f else min(0.05f, max(0f, (nowNanos - lastNanos) * 1e-9f))
        lastNanos = nowNanos
        if (elapsed < duration) {
            elapsed = min(duration, elapsed + dt)
            val t = elapsed / duration
            val eased = if (unlock) unlockCurve(t) else (0.5f - 0.5f * cos(Math.PI * t).toFloat())
            scale = fromScale + (targetScale - fromScale) * eased
        }
        sensorAge += dt
        if (sensorAge > 0.25f) {
            rx = 0f; ry = 0f; rz = 0f
        }
        val length = sqrt(rx * rx + ry * ry + rz * rz)
        if (length < 0.02f) quiet += dt else quiet = 0f
        if (sceneMode == 0 || quiet >= 0.75f) {
            x = returnAxis(x, dt)
            y = returnAxis(y, dt)
            z = sqrt(max(0f, 1f - x * x - y * y)).withSign(if (z < 0f) -1f else 1f)
            moving = x != 0f || y != 0f
        } else if (length > 0f && dt > 0f) {
            val gain = if (length > 0.1f) 1f else length
            val angle = -length * dt * gain
            val ax = rx / length; val ay = ry / length; val az = rz / length
            val c = cos(angle.toDouble()).toFloat()
            val s = sin(angle.toDouble()).toFloat()
            val dot = ax * x + ay * y + az * z
            val nx = x * c + (ay * z - az * y) * s + ax * dot * (1f - c)
            val ny = y * c + (az * x - ax * z) * s + ay * dot * (1f - c)
            z = z * c + (ax * y - ay * x) * s + az * dot * (1f - c)
            x = nx; y = ny
            moving = true
        }
    }

    private fun returnAxis(value: Float, dt: Float): Float {
        val amount = max(abs(value) * 0.3f, 0.18f) * dt
        return if (abs(value) <= amount) 0f else value - amount.withSign(value)
    }

    private fun unlockCurve(t: Float): Float {
        if (t <= 0f) return 0f
        if (t >= 1f) return 1f
        var lo = 0f; var hi = 1f; var u = 0.5f
        repeat(16) {
            u = (lo + hi) * 0.5f
            val a = 1f - u
            val cx = 3f * a * a * u * 0.2f + 3f * a * u * u * 0.25f + u * u * u
            if (cx < t) lo = u else hi = u
        }
        val a = 1f - u
        return 3f * a * a * u * 0.65f + 3f * a * u * u + u * u * u
    }

    override fun active(continuous: Boolean): Boolean = elapsed < duration || moving || x != 0f || y != 0f

    override fun isTransitioning(): Boolean = elapsed < duration

    override fun render() {
        val sp = split ?: return
        val cp = compose ?: return
        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glColorMask(true, true, true, true)

        val sxVal = shiftX()
        val syVal = shiftY()

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer[0])
        sp.use()
        bindTex(0, textures[0])
        bindTex(1, textures[1])
        GLES30.glUniform2f(sp.at("shift"), sxVal, syVal)
        GLES30.glBindVertexArray(vaos[0])
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        cp.use()
        bindTex(0, textures[2])
        bindTex(1, textures[0])
        val sx = cropX * scale
        val sy = cropY * scale
        Matrix.setIdentityM(crop, 0)
        crop[0] = sx
        crop[5] = sy
        crop[12] = (1f - sx) * 0.5f
        crop[13] = (1f - sy) * 0.5f
        cp.matrix("uTexMatrix", crop)
        GLES30.glUniform2f(cp.at("shift"), sxVal, syVal)
        GLES30.glBindVertexArray(vaos[1])
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        finalizeDynamicOpaqueAlpha()
    }

    private fun bindTex(unit: Int, tex: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
    }

    override fun close() {
        cancelStillnessTimer()
        split?.close(); split = null
        compose?.close(); compose = null
        GLES30.glDeleteTextures(3, textures, 0)
        GLES30.glDeleteFramebuffers(1, framebuffer, 0)
        GLES30.glDeleteBuffers(1, vbo, 0)
        GLES30.glDeleteVertexArrays(2, vaos, 0)
    }
}
