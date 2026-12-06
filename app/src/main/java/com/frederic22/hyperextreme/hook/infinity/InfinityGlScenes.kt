package com.frederic22.hyperextreme.hook.infinity

import android.content.res.AssetManager
import android.content.res.Resources
import android.graphics.BitmapFactory
import android.opengl.GLES30
import android.opengl.GLUtils
import android.opengl.Matrix
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Infinity 3 套 GLES30 渲染场景的统一抽象（S8 星云 / N8 七巧板 / 几何多面体）。
 *
 * 所有 VAO / VBO / Texture / Shader 均由场景实例持有并在 [close] 时于 GL 线程严格回收。
 */
internal interface InfinityGlScene : AutoCloseable {
    fun render(motion: InfinityMotion, dark: Boolean, starCount: Int = 6000, enhanced: Boolean = true)

    companion object {
        fun create(assets: AssetManager, variant: Int, width: Int, height: Int): InfinityGlScene =
            if (variant >= 807) {
                InfinityExpansionScene(assets, variant, width, height)
            } else {
                InfinityS8Scene(assets, variant, width, height)
            }
    }
}

private class GlMesh(val vao: Int, val vbo: Int, val count: Int) {
    fun draw(mode: Int) {
        GLES30.glBindVertexArray(vao)
        GLES30.glDrawArrays(mode, 0, count)
    }

    fun drawPrefix(mode: Int, drawCount: Int) {
        val n = drawCount.coerceIn(0, count)
        if (n <= 0) return
        GLES30.glBindVertexArray(vao)
        GLES30.glDrawArrays(mode, 0, n)
    }

    fun close() {
        GLES30.glDeleteBuffers(1, intArrayOf(vbo), 0)
        GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0)
    }
}

private fun createGlMesh(
    data: FloatArray,
    stride: Int,
    shader: InfinityAssetGl,
    names: Array<String>,
    sizes: IntArray,
    strictAllAttrs: Boolean,
): GlMesh {
    if (data.isEmpty() || data.size % stride != 0) throw IOException("Invalid Infinity mesh")
    val vaoArr = IntArray(1)
    val vboArr = IntArray(1)
    GLES30.glGenVertexArrays(1, vaoArr, 0)
    GLES30.glBindVertexArray(vaoArr[0])
    GLES30.glGenBuffers(1, vboArr, 0)
    GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboArr[0])
    val buf = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    buf.put(data).flip()
    GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, data.size * 4, buf, GLES30.GL_STATIC_DRAW)
    var offset = 0
    for (i in names.indices) {
        val loc = GLES30.glGetAttribLocation(shader.id, names[i])
        if (loc >= 0) {
            GLES30.glEnableVertexAttribArray(loc)
            GLES30.glVertexAttribPointer(loc, sizes[i], GLES30.GL_FLOAT, false, stride * 4, offset * 4)
        } else if (strictAllAttrs || i == 0) {
            GLES30.glDeleteBuffers(1, vboArr, 0)
            GLES30.glDeleteVertexArrays(1, vaoArr, 0)
            throw IOException("Missing Infinity attribute ${names[i]}")
        }
        offset += sizes[i]
    }
    return GlMesh(vaoArr[0], vboArr[0], data.size / stride)
}

private fun createGradientMesh(
    positions: FloatArray,
    colors: Array<FloatArray>,
    colorShader: InfinityAssetGl,
): GlMesh {
    val data = FloatArray((positions.size - 1) * 30)
    var at = 0
    val ends = intArrayOf(0, 1, 1, 0, 1, 0)
    val xs = floatArrayOf(-1f, -1f, 1f, -1f, 1f, 1f)
    for (row in 0 until positions.size - 1) {
        for (k in 0 until 6) {
            val p = row + ends[k]
            data[at++] = xs[k]
            data[at++] = 1f - 2f * positions[p] / 2960f
            for (c in 0 until 3) data[at++] = colors[p][c] / 255f
        }
    }
    return createGlMesh(data, 5, colorShader, arrayOf("a_Position", "a_Color"), intArrayOf(2, 3), true)
}

private fun loadGlTexture(assets: AssetManager, path: String): Int {
    val bitmap = assets.open(path).use { BitmapFactory.decodeStream(it) }
        ?: throw IOException("Invalid Infinity texture: $path")
    try {
        val maxSize = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxSize, 0)
        if (bitmap.width > maxSize[0] || bitmap.height > maxSize[0]) {
            throw IOException("Infinity texture exceeds GPU limit: $path")
        }
        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
        return tex[0]
    } finally {
        bitmap.recycle()
    }
}

private fun bindTex0(shader: InfinityAssetGl, uniform: String, texture: Int) {
    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
    val loc = shader.at(uniform)
    if (loc >= 0) GLES30.glUniform1i(loc, 0)
}

/** 提交前强制把窗口 alpha 通道清为 1.0，防止半透明面片叠亮。 */
private fun finalizeOpaqueAlpha() {
    GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
    GLES30.glColorMask(false, false, false, true)
    GLES30.glClearColor(0f, 0f, 0f, 1f)
    GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
    GLES30.glColorMask(true, true, true, true)
    GLES30.glBindVertexArray(0)
    GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    GLES30.glDisable(GLES30.GL_BLEND)
    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
}

/** S8 经典星云场景（801–806）。 */
private class InfinityS8Scene(
    assets: AssetManager,
    variant: Int,
    private val width: Int,
    private val height: Int,
) : InfinityGlScene {

    private val theme = InfinityS8Theme(assets, variant)
    private val programs = ArrayList<InfinityAssetGl>(4)
    private val meshes = ArrayList<GlMesh>(5)
    private val textures = IntArray(2)

    private val color: InfinityAssetGl
    private val texture: InfinityAssetGl
    private val effect: InfinityAssetGl
    private val particle: InfinityAssetGl
    private val background: GlMesh
    private val home: GlMesh
    private val aod: GlMesh
    private val layers: GlMesh
    private val starsOriginal: GlMesh
    private val starsEnhanced: GlMesh

    private val projection = FloatArray(16)
    private val model = FloatArray(16)
    private val mvp = FloatArray(16)

    init {
        try {
            color = prog(assets, "color_vertex_shader.glsl", "color_fragment_shader.glsl")
            texture = prog(assets, "texture_vertext_shader.glsl", "texture_fragment_shader.glsl")
            effect = prog(assets, "simple_texture_vertex_shader.glsl", "simple_texture_fragment_shader.glsl")
            // 启用 Kotlin 内联优化版粒子片元着色器（+0 KB assets 改动）：收紧高斯星核 26->44、外晕 0.36->0.14
            particle = InfinityAssetGl.fromSource(
                InfinityAssetGl.text(assets, "infinity/shaders/particle_vertex_shader.glsl"),
                S8_CRISP_PARTICLE_FRAGMENT_SHADER,
            ).also { programs.add(it) }

            background = addMesh(
                createGlMesh(
                    floatArrayOf(-1f, -1f, 0f, 1f, 1f, -1f, 1f, 1f, -1f, 1f, 0f, 0f, 1f, 1f, 1f, 0f),
                    4, texture, arrayOf("a_Position", "a_TextureCoordinates"), intArrayOf(2, 2), true,
                ),
            )
            home = addMesh(createGradientMesh(theme.homePositions, theme.homeColors, color))
            aod = addMesh(createGradientMesh(theme.aodPositions, theme.aodColors, color))
            val geom = FloatArray(theme.vertices.size * 24)
            for (i in theme.vertices.indices) System.arraycopy(theme.vertices[i], 0, geom, i * 24, 24)
            layers = addMesh(
                createGlMesh(geom, 4, effect, arrayOf("a_Position", "a_MaskTextureCoordinates"), intArrayOf(2, 2), true),
            )
            // 双 VBO 预建：支持「星云视觉增强」热切换零重建、零黑屏闪烁
            starsOriginal = addMesh(
                createGlMesh(
                    buildParticles(enhanced = false), 9, particle,
                    arrayOf("a_Position", "a_Color", "a_Size", "a_HideOnHome"),
                    intArrayOf(3, 4, 1, 1), true,
                ),
            )
            starsEnhanced = addMesh(
                createGlMesh(
                    buildParticles(enhanced = true), 9, particle,
                    arrayOf("a_Position", "a_Color", "a_Size", "a_HideOnHome"),
                    intArrayOf(3, 4, 1, 1), true,
                ),
            )
            textures[0] = loadGlTexture(assets, "${theme.directory}lock-background.png")
            textures[1] = loadGlTexture(assets, "${theme.directory}lock-effect.png")
            Matrix.perspectiveM(projection, 0, 45f, width.toFloat() / height, 1f, 10f)
            GLES30.glBindVertexArray(0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    private fun prog(assets: AssetManager, v: String, f: String): InfinityAssetGl =
        InfinityAssetGl(assets, "infinity/shaders/$v", "infinity/shaders/$f").also { programs.add(it) }

    private fun addMesh(m: GlMesh): GlMesh = m.also { meshes.add(it) }

    private fun buildParticles(enhanced: Boolean): FloatArray {
        val random = Random(0x5838494e46494eL)
        // 固定生成 14,004 颗星点（保持微星 78% / 中星 18% / 主亮星 4% 比例并确定性洗牌）：
        // - enhanced=false：原版 4 主环 + 9 颗散星对照；
        // - enhanced=true：主环保留 ~10,004 颗，第 5 组全屏深空散星扩充至 4,000 颗覆盖上下四象限。
        val total = 14004
        val counts = if (enhanced) {
            intArrayOf(2800, 2800, 2200, 2204, 4000)
        } else {
            intArrayOf(3967, 3967, 3033, 3028, 9)
        }
        val radius = floatArrayOf(1.3f, 1.3f, 1.2f, 1.4f, 0.8f)
        val groupGain = floatArrayOf(1.02f, 0.92f, 0.86f, 0.94f, 0.96f)
        val spread = floatArrayOf(0.22f, 0.42f, 0.44f, 0.62f, 3f)
        val stride = 9
        val data = FloatArray(total * stride)
        var at = 0
        for (group in counts.indices) {
            for (i in 0 until counts[group]) {
                val angle = i.toDouble() / counts[group] * 7.0
                val noise = spread[group]
                if (enhanced && group == 4) {
                    // 全屏深空背景星：大跨度覆盖屏幕上下四象限及左右边缘，随旋转自然视差
                    data[at++] = jitter(random, 4.8f)
                    data[at++] = jitter(random, 5.4f)
                    data[at++] = jitter(random, 2.6f)
                } else {
                    data[at++] = (cos(angle) * radius[group]).toFloat() + jitter(random, if (group == 4) noise * 2f else noise)
                    data[at++] = jitter(random, if (group == 4) noise * 2f else noise)
                    data[at++] = (sin(angle) * radius[group]).toFloat() + jitter(random, noise) * if (group == 4) 0.6f else 1f
                }

                val tier = random.nextFloat()
                val tintPick = random.nextFloat()
                val sizeVal: Float
                val alphaVal: Float
                val rCol: Float
                val gCol: Float
                val bCol: Float
                when {
                    tier < 0.78f -> {
                        // ~78% 远景微星：收细点径为针点 + 抬升底线 alpha，避免在前半环膨胀成灰白污斑
                        sizeVal = (0.38f + random.nextFloat() * 0.20f) * groupGain[group]
                        alphaVal = 0.26f + random.nextFloat() * 0.32f
                        rCol = 0.96f; gCol = 0.98f; bCol = 1.0f
                    }
                    tier < 0.96f -> {
                        // ~18% 中等恒星：清透亮核 + 极淡冷暖色温
                        sizeVal = (0.84f + random.nextFloat() * 0.44f) * groupGain[group]
                        alphaVal = 0.62f + random.nextFloat() * 0.32f
                        when {
                            tintPick < 0.35f -> { rCol = 0.90f; gCol = 0.95f; bCol = 1.0f }
                            tintPick < 0.70f -> { rCol = 0.99f; gCol = 0.99f; bCol = 1.0f }
                            else -> { rCol = 1.0f; gCol = 0.96f; bCol = 0.89f }
                        }
                    }
                    else -> {
                        // ~4% 主亮星：高星等通透白核 + 克制十字星芒
                        sizeVal = (1.56f + random.nextFloat() * 0.64f) * groupGain[group]
                        alphaVal = 0.88f + random.nextFloat() * 0.12f
                        when {
                            tintPick < 0.40f -> { rCol = 0.84f; gCol = 0.92f; bCol = 1.0f }
                            tintPick < 0.72f -> { rCol = 0.96f; gCol = 0.98f; bCol = 1.0f }
                            else -> { rCol = 1.0f; gCol = 0.93f; bCol = 0.82f }
                        }
                    }
                }
                data[at++] = rCol
                data[at++] = gCol
                data[at++] = bCol
                data[at++] = alphaVal
                data[at++] = sizeVal
                data[at++] = if (if (group == 4) i % 3 == 0 else (i % 10 == 0 || i % 10 == 3 || i % 10 == 6)) 1f else 3f
            }
        }
        val shuffleRng = Random(0x53485546464C45L)
        for (i in total - 1 downTo 1) {
            val j = shuffleRng.nextInt(i + 1)
            if (i != j) {
                val bi = i * stride
                val bj = j * stride
                for (k in 0 until stride) {
                    val tmp = data[bi + k]
                    data[bi + k] = data[bj + k]
                    data[bj + k] = tmp
                }
            }
        }
        return data
    }

    private fun jitter(r: Random, spread: Float): Float = (r.nextFloat() - 0.5f) * spread

    override fun render(motion: InfinityMotion, dark: Boolean, starCount: Int, enhanced: Boolean) {
        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)

        val aspect = width.toFloat() / height
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, 0f, 0f, -2.3f)
        Matrix.scaleM(model, 0, aspect * 1.05f, 1.05f, 1f)
        Matrix.multiplyMM(mvp, 0, projection, 0, model, 0)
        InfinityParallax.background(mvp, motion)

        val lock = motion.values[InfinityMotion.LOCK]
        val homeAlpha = motion.values[InfinityMotion.HOME]
        val sum = lock + homeAlpha
        if (sum > 0f) {
            drawGradient(home, sum)
            if (lock > 0f) {
                texture.use()
                texture.matrix("u_Matrix", mvp)
                texture.f("u_Opacity", lock)
                bindTex0(texture, "u_TextureUnit", textures[0])
                background.draw(GLES30.GL_TRIANGLE_STRIP)
            }
        }
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE)
        if (motion.values[InfinityMotion.AOD] > 0f) drawGradient(aod, motion.values[InfinityMotion.AOD])
        drawEffects(motion)
        // 深色压暗 Pass 前移至 drawStars 之前：仅压暗背景与光带，绝不把高光星点压成中灰
        if (dark) {
            GLES30.glBlendFunc(GLES30.GL_ZERO, GLES30.GL_CONSTANT_COLOR)
            GLES30.glBlendColor(0.75f, 0.75f, 0.75f, 1f)
            Matrix.setIdentityM(mvp, 0)
            color.use()
            color.matrix("u_Matrix", mvp)
            color.f("u_Opacity", 1f)
            home.draw(GLES30.GL_TRIANGLES)
        }
        drawStars(motion, aspect, starCount, dark, enhanced)
        finalizeOpaqueAlpha()
    }

    private fun drawGradient(mesh: GlMesh, alpha: Float) {
        color.use()
        color.matrix("u_Matrix", mvp)
        color.f("u_Opacity", alpha)
        mesh.draw(GLES30.GL_TRIANGLES)
    }

    private fun drawEffects(motion: InfinityMotion) {
        val exit = motion.values[InfinityMotion.EXIT]
        if (exit >= 0.9999f) return
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        effect.use()
        bindTex0(effect, "u_MaskUnit", textures[1])
        GLES30.glBindVertexArray(layers.vao)
        for (i in theme.vertices.indices) {
            val show = motion.reveal[i]
            val overallAlpha = show * (1f - exit)
            if (overallAlpha <= 0.001f) continue
            val center = (theme.vertices[i][4] + theme.vertices[i][8]) * 0.5f
            val turn = when {
                theme.index <= 1 -> if (theme.index == 1 && i >= theme.vertices.size / 2) 60f else 40f
                theme.index >= 4 -> 60f
                else -> 0f
            }
            Matrix.setIdentityM(model, 0)
            Matrix.translateM(model, 0, 0f, 0f, -6f)
            Matrix.scaleM(model, 0, 2.4359999f, 2.4359999f, 1f)
            Matrix.translateM(model, 0, center, 0f, 0f)
            Matrix.rotateM(model, 0, (1f - show) * turn, 0f, 1f, 0f)
            Matrix.translateM(model, 0, -center, 0f, 0f)
            Matrix.multiplyMM(mvp, 0, projection, 0, model, 0)
            Matrix.scaleM(mvp, 0, 1f + exit, 1f + exit, 1f)
            Matrix.translateM(mvp, 0, 0.03f, 0f, 0f)
            effect.matrix("u_Matrix", mvp)
            effect.f("u_OverallAlpha", overallAlpha)
            effect.f("a_MovePosition", motion.layerShift(i) + exit * exitX(i))
            effect.f("a_MoveYPosition", exit * exitY(i))
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_FAN, i * 6, 6)
        }
    }

    private fun exitX(i: Int): Float = when (theme.index) {
        0 -> if (i < 8) -0.4f else 0.4f
        1 -> if (i < 8) -0.5f else 0.5f
        2 -> BLUE[i][0]
        4 -> PINK[i][0]
        5 -> SILVER[i][0]
        else -> 0f
    }

    private fun exitY(i: Int): Float = when (theme.index) {
        1 -> if (i < 8) 0.5f else -0.5f
        2 -> BLUE[i][1]
        4 -> PINK[i][1]
        5 -> SILVER[i][1]
        else -> 0f
    }

    private fun drawStars(
        motion: InfinityMotion,
        aspect: Float,
        starCount: Int,
        dark: Boolean,
        enhanced: Boolean,
    ) {
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE)
        val stretch = ((aspect / 0.48648f) - 1f) * 0.6f + 1f
        val side = if (theme.index == 3 || theme.index == 5) -1f else 1f
        val ringOffsetX = if (enhanced) side * 0.62f * stretch else side * 0.87f * stretch
        val ringOffsetY = if (enhanced) 0.30f else 0.36f
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, ringOffsetX, ringOffsetY, -5f)
        Matrix.scaleM(model, 0, stretch, stretch, 2f)
        Matrix.rotateM(model, 0, 36f, 1f, 0f, 0f)
        Matrix.rotateM(model, 0, 4f, 0f, 0f, 1f)
        Matrix.rotateM(model, 0, motion.rotation(), 0f, 1f, 0f)
        Matrix.multiplyMM(mvp, 0, projection, 0, model, 0)
        InfinityParallax.foreground(mvp, motion)

        val lockW = motion.values[InfinityMotion.LOCK]
        val aodW = motion.values[InfinityMotion.AOD]
        val homeW = motion.values[InfinityMotion.HOME]
        val homeStarGain = if (enhanced) 0.98f else 0.425f
        val darkStarScale = if (dark) 0.92f else 1f
        // 锁屏提亮至 1.12 令主星核心达纯白、AOD 保持 1.09 总亮不变、桌面随「星云视觉增强」对比切换
        val particleAlpha = (lockW * 1.12f + aodW * 1.09f + homeW * homeStarGain) * darkStarScale
        val plusAlpha = if (enhanced) {
            max(motion.values[InfinityMotion.PLUS], homeW * 0.85f)
        } else {
            motion.values[InfinityMotion.PLUS]
        }

        val activeStars = if (enhanced) starsEnhanced else starsOriginal
        particle.use()
        particle.matrix("u_Matrix", mvp)
        particle.f("u_ParticleAlpha", particleAlpha)
        particle.f("u_PlusAlpha", plusAlpha)
        particle.f("u_Time", motion.rotation() * 0.08f)
        particle.f("u_ParticleDistance", width / 1080f)
        activeStars.drawPrefix(GLES30.GL_POINTS, starCount.coerceIn(1, activeStars.count))
    }

    override fun close() {
        for (m in meshes) m.close()
        meshes.clear()
        for (p in programs) p.close()
        programs.clear()
        if (textures[0] != 0 || textures[1] != 0) {
            GLES30.glDeleteTextures(2, textures, 0)
            textures[0] = 0
            textures[1] = 0
        }
    }

    companion object {
        /** Kotlin 内联优化版粒子片元着色器（+0 KB assets 增量）：收紧高斯星核与外晕，消除锁屏灰白模糊脏斑。 */
        private const val S8_CRISP_PARTICLE_FRAGMENT_SHADER = """
precision mediump float;
varying vec4 v_Color;
varying float v_Sparkle;

void main()
{
    vec2 p = gl_PointCoord - vec2(0.5);
    float r2 = dot(p, p);
    if (r2 > 0.25) discard;
    float r = sqrt(r2);

    float core = exp(-r2 * 44.0);
    float halo = 1.0 - smoothstep(0.0, 0.5, r);
    halo = halo * halo * 0.14;

    float rays = 0.0;
    if (v_Sparkle > 0.01) {
        float ax = abs(p.x);
        float ay = abs(p.y);
        float hRay = exp(-ay * 38.0) * exp(-ax * 8.0);
        float vRay = exp(-ax * 38.0) * exp(-ay * 8.0);
        rays = (hRay + vRay) * 0.34 * v_Sparkle * (1.0 - smoothstep(0.06, 0.5, r));
    }

    float intensity = clamp(core + halo + rays, 0.0, 1.0);
    vec3 col = mix(v_Color.rgb, vec3(1.0), core * 0.68);
    gl_FragColor = vec4(col, v_Color.a * intensity);
}
"""

        private val BLUE = arrayOf(
            floatArrayOf(0.48f, 0.4f), floatArrayOf(0.08f, 0.76f), floatArrayOf(0.4f, 0.28f),
            floatArrayOf(0.32f, 0.28f), floatArrayOf(0.18f, 0.14f), floatArrayOf(-0.24f, -0.2f),
            floatArrayOf(-0.12f, -0.56f), floatArrayOf(-0.36f, -0.36f),
        )
        private val PINK = arrayOf(
            floatArrayOf(-1.9f, -0.05f), floatArrayOf(-1.1f, 0.3f), floatArrayOf(-0.77f, 0.03f),
            floatArrayOf(-0.46f, 0.75f), floatArrayOf(0.33f, -0.16f), floatArrayOf(0.5f, 0.6f),
            floatArrayOf(0.8f, 0.01f), floatArrayOf(0.88f, 0.16f), floatArrayOf(1.04f, 0f),
            floatArrayOf(1.24f, 0.08f),
        )
        private val SILVER = arrayOf(
            floatArrayOf(1.89f, -0.2f), floatArrayOf(1.09f, 0.32f), floatArrayOf(0.76f, 0.02f),
            floatArrayOf(0.46f, 0.74f), floatArrayOf(-0.32f, -0.16f), floatArrayOf(-0.49f, 0.6f),
            floatArrayOf(-0.8f, 0.09f), floatArrayOf(0.88f, 0.01f), floatArrayOf(1.04f, 0f),
            floatArrayOf(1.24f, 0.08f),
        )
    }
}

/** N8 七巧板光影（807–810）与 Infinity 1.0 几何多面体（811–820）场景。 */
private class InfinityExpansionScene(
    assets: AssetManager,
    variant: Int,
    private val width: Int,
    private val height: Int,
) : InfinityGlScene {

    private val theme = InfinityExpansionTheme(assets, variant)
    private val shaders = ArrayList<InfinityAssetGl>()
    private val meshes = ArrayList<GlMesh>()
    private val textures = ArrayList<Int>()
    private val projection = FloatArray(16)
    private val model = FloatArray(16)
    private val mvp = FloatArray(16)
    private val view = FloatArray(16)
    private val combined = FloatArray(16)

    private val texture: InfinityAssetGl
    private var color: InfinityAssetGl? = null
    private var masked: InfinityAssetGl? = null
    private var plain: InfinityAssetGl? = null
    private var particle: InfinityAssetGl? = null
    private var dot: InfinityAssetGl? = null
    private var line: InfinityAssetGl? = null
    private var face: InfinityAssetGl? = null

    private lateinit var background: GlMesh
    private var home: GlMesh? = null
    private var aod: GlMesh? = null
    private lateinit var stars: GlMesh
    private var points: GlMesh? = null
    private var faces: GlMesh? = null
    private var lines: GlMesh? = null
    private var components: Array<Array<GlMesh>> = emptyArray()
    private var atlas = 0
    private var lockTexture = 0
    private var homeTexture = 0

    init {
        try {
            texture = prog(assets, "infinity/shaders/", "texture_vertext_shader.glsl", "texture_fragment_shader.glsl")
            if (theme.polygon) initPolygon(assets) else initN8(assets)
            GLES30.glBindVertexArray(0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    private fun prog(assets: AssetManager, dir: String, v: String, f: String): InfinityAssetGl =
        InfinityAssetGl(assets, dir + v, dir + f).also { shaders.add(it) }

    private fun addMesh(m: GlMesh): GlMesh = m.also { meshes.add(it) }

    private fun addTex(assets: AssetManager, path: String): Int =
        loadGlTexture(assets, path).also { textures.add(it) }

    private fun initN8(assets: AssetManager) {
        val dir = "infinity/n8-shaders/"
        val cShader = prog(assets, "infinity/shaders/", "color_vertex_shader.glsl", "color_fragment_shader.glsl")
        val mShader = prog(assets, dir, "single_draw_vertex_shader.glsl", "single_draw_fragment_shader.glsl")
        val pShader = prog(assets, dir, "alpha_texture_vertex_shader.glsl", "alpha_texture_fragment_shader.glsl")
        val ptShader = prog(assets, dir, "particle_move_vertex_shader.glsl", "particle_fragment_shader.glsl")
        color = cShader; masked = mShader; plain = pShader; particle = ptShader
        atlas = addTex(assets, theme.atlas)
        background = addMesh(
            createGlMesh(theme.background, 6, texture, arrayOf("a_Position", "a_TextureCoordinates"), intArrayOf(2, 2), false),
        )
        home = addMesh(createGradientMesh(theme.homePositions, theme.homeColors, cShader))
        aod = addMesh(createGradientMesh(theme.aodPositions, theme.aodColors, cShader))
        components = Array(theme.layers.size) { i ->
            val data = theme.layers[i].components
            Array(data.size) { j ->
                addMesh(
                    createGlMesh(
                        data[j].vertices, 6, if (data[j].masked) mShader else pShader,
                        arrayOf("a_Position", "a_TextureCoordinates", "a_TextureCoordinatesMask"),
                        intArrayOf(2, 2, 2), false,
                    ),
                )
            }
        }
        stars = addMesh(
            createGlMesh(
                buildN8Particles(), 7, ptShader,
                arrayOf("a_Position", "a_PointSize", "a_PointAlpha", "a_PlusAlpha", "a_LayerIndex"),
                intArrayOf(3, 1, 1, 1, 1), false,
            ),
        )
        Matrix.perspectiveM(projection, 0, 45f, width.toFloat() / height, 1f, 8f)
    }

    private fun initPolygon(assets: AssetManager) {
        val dir = "infinity/polygon-shaders/"
        val dShader = prog(assets, dir, "dot_vert_shader.glsl", "dot_frag_shader.glsl")
        val lShader = prog(assets, dir, "line_vert_shader.glsl", "line_frag_shader.glsl")
        val fShader = prog(assets, dir, "triangle_vert_shader.glsl", "triangle_frag_shader.glsl")
        dot = dShader; line = lShader; face = fShader
        lockTexture = addTex(assets, "${theme.atlas}lock.webp")
        homeTexture = addTex(assets, "${theme.atlas}home.webp")
        background = addMesh(
            createGlMesh(
                floatArrayOf(-1f, -1f, 0f, 1f, 1f, -1f, 1f, 1f, -1f, 1f, 0f, 0f, 1f, 1f, 1f, 0f),
                4, texture, arrayOf("a_Position", "a_TextureCoordinates"), intArrayOf(2, 2), false,
            ),
        )
        val attrs = arrayOf("aPosition", "aColor", "aGroup", "aStartTime", "aEndTime")
        val sizes = intArrayOf(3, 4, 1, 1, 1)
        val scaledPoints = scaled(theme.points)
        points = addMesh(createGlMesh(scaledPoints, 10, dShader, attrs, sizes, false))
        faces = addMesh(createGlMesh(scaled(theme.faces), 10, fShader, attrs, sizes, false))
        lines = addMesh(createGlMesh(scaled(theme.lines), 10, lShader, attrs, sizes, false))
        stars = addMesh(createGlMesh(buildPolygonStars(scaledPoints), 10, dShader, attrs, sizes, false))
        val near = max(width, height) * 0.5f
        Matrix.frustumM(projection, 0, -width * 0.25f, width * 0.25f, -height * 0.25f, height * 0.25f, near, near * 3f)
        Matrix.setLookAtM(view, 0, 0f, 0f, near * 2f, 0f, 0f, -1f, 0f, 1f, 0f)
        Matrix.multiplyMM(combined, 0, projection, 0, view, 0)
        System.arraycopy(combined, 0, projection, 0, 16)
    }

    private fun scaled(original: FloatArray): FloatArray {
        val result = original.clone()
        val scale = 0.64f * width / 1080f
        var i = 0
        while (i < result.size) {
            result[i] *= scale
            result[i + 1] *= scale
            result[i + 2] *= scale
            i += 10
        }
        return result
    }

    private fun buildN8Particles(): FloatArray {
        val r = Random(0x4e38494e46494eL)
        val resScale = width / 1080f
        val result = FloatArray(3000 * 7)
        for (i in 0 until 3000) {
            val at = i * 7
            result[at] = 1000f + r.nextFloat() * 2.4f
            val bottom = when { i > 2100 -> 0.8f; i > 1500 -> 0.5f; i > 900 -> 0.3f; else -> 0f }
            result[at + 1] = 1.28f * (bottom + r.nextFloat() * (1f - bottom))
            result[at + 2] = 1000f + r.nextFloat() * 6f
            val tier = r.nextFloat()
            val ptSize: Float
            val ptAlpha: Float
            when {
                tier < 0.78f -> {
                    ptSize = (2.6f + r.nextFloat() * 2.0f) * resScale
                    ptAlpha = 0.24f + r.nextFloat() * 0.34f
                }
                tier < 0.96f -> {
                    ptSize = (5.0f + r.nextFloat() * 3.0f) * resScale
                    ptAlpha = 0.52f + r.nextFloat() * 0.30f
                }
                else -> {
                    ptSize = (9.2f + r.nextFloat() * 4.2f) * resScale
                    ptAlpha = 0.80f + r.nextFloat() * 0.20f
                }
            }
            result[at + 3] = ptSize
            result[at + 4] = ptAlpha
            result[at + 5] = if (i % 2 == 0) 1f else 0f
            result[at + 6] = 1f
        }
        return result
    }

    private fun buildPolygonStars(data: FloatArray): FloatArray {
        val r = Random(0x504f4c59494e46L)
        val result = FloatArray(100 * 10)
        val vertexCount = data.size / 10
        for (i in 0 until 100) {
            val at = i * 10
            val source = r.nextInt(vertexCount) * 10
            result[at] = (r.nextFloat() - 0.5f) * width
            result[at + 1] = (r.nextFloat() - 0.5f) * height
            result[at + 2] = max(width, height) * (0.125f + r.nextFloat() * 0.25f)
            System.arraycopy(data, source + 3, result, at + 3, 4)
            result[at + 7] = r.nextInt(5).toFloat()
            result[at + 8] = r.nextFloat() * 0.4f
            result[at + 9] = result[at + 8] + 0.6f
        }
        return result
    }

    override fun render(motion: InfinityMotion, dark: Boolean, starCount: Int, enhanced: Boolean) {
        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        val dim = if (dark) 0.75f else 1f
        if (theme.polygon) renderPolygon(motion as InfinityGeometryMotion, dim) else renderN8(motion, dim)
        finalizeOpaqueAlpha()
    }

    private fun renderN8(motion: InfinityMotion, dim: Float) {
        val aspect = width.toFloat() / height
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, 0f, 0f, -2.3f)
        Matrix.scaleM(model, 0, aspect * 1.05f, 1.05f, 1f)
        Matrix.multiplyMM(mvp, 0, projection, 0, model, 0)
        InfinityParallax.background(mvp, motion)

        drawGradient(home!!, motion.values[InfinityMotion.LOCK] + motion.values[InfinityMotion.HOME], dim)
        if (motion.values[InfinityMotion.LOCK] > 0f) {
            texture.use()
            texture.matrix("u_Matrix", mvp)
            texture.f("u_Opacity", motion.values[InfinityMotion.LOCK] * dim)
            bindTex0(texture, "u_TextureUnit", atlas)
            background.draw(GLES30.GL_TRIANGLE_FAN)
        }
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE)
        drawGradient(aod!!, motion.values[InfinityMotion.AOD], dim)

        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        val exit = motion.values[InfinityMotion.EXIT]
        val density = Resources.getSystem().displayMetrics.density
        for (i in components.indices.reversed()) {
            val data = theme.layers[i]
            val shift = motion.shift[i] * 6f * theme.tiltGain
            val reveal = motion.reveal[i]
            val x = data.position[0] + data.entrance[0] * density / 1440f * (1f - reveal) +
                data.exit[0] * density / 1440f * exit + shift
            val y = data.position[1] - data.entrance[1] * density / 1440f * (1f - reveal) -
                data.exit[1] * density / 1440f * exit + if (theme.variant == 810) shift else -shift
            Matrix.setIdentityM(model, 0)
            Matrix.translateM(model, 0, x, y, -4.95f)
            Matrix.scaleM(model, 0, 1f + exit, 1f + exit, 1f)
            Matrix.multiplyMM(mvp, 0, projection, 0, model, 0)
            for (j in components[i].indices) {
                val comp = data.components[j]
                val opacity = when {
                    comp.role <= 1 -> data.opacity
                    comp.role == 2 -> max(0f, -shift) * 4f
                    else -> max(0f, shift) * 4f
                }
                val alpha = max(0f, 1f - 2f * exit) * reveal * opacity * dim
                if (alpha <= 0f) continue
                val shader = if (comp.masked) masked!! else plain!!
                shader.use()
                shader.matrix("u_Matrix", mvp)
                shader.f("u_Alpha", alpha)
                shader.f("u_MaskMoveX", x * comp.maskMove[0])
                shader.f("u_MaskMoveY", -y * comp.maskMove[1])
                bindTex0(shader, "u_TextureUnit", atlas)
                components[i][j].draw(GLES30.GL_TRIANGLE_FAN)
            }
        }
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE)
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, -1.2f, 0.15f, -9f)
        Matrix.scaleM(model, 0, 1f, 1f, 1.5f)
        Matrix.rotateM(model, 0, 18f, 1f, 0f, 0f)
        Matrix.multiplyMM(mvp, 0, projection, 0, model, 0)
        InfinityParallax.foreground(mvp, motion)
        val pt = particle!!
        pt.use()
        pt.matrix("u_Matrix", mvp)
        pt.f("u_Alpha", motion.starAlpha() * dim * 0.85f)
        pt.f("u_PlusAlpha", 1f - motion.values[InfinityMotion.PLUS])
        GLES30.glUniform3f(pt.at("u_Move"), motion.rotation() * 0.03f, 0f, -motion.rotation() * 0.024f)
        GLES30.glUniform4f(pt.at("u_Max"), 2.4f, 1.28f, 6f, 1f)
        stars.draw(GLES30.GL_POINTS)
    }

    private fun renderPolygon(state: InfinityGeometryMotion, dim: Float) {
        val g = state.geometry
        Matrix.setIdentityM(mvp, 0)
        InfinityParallax.background(mvp, state)
        texture.use()
        texture.matrix("u_Matrix", mvp)
        val lockBg = g[InfinityGeometryMotion.LOCK_BG]
        val homeBg = g[InfinityGeometryMotion.HOME_BG]
        if (lockBg > 0.001f) {
            val total = min(1f, lockBg + homeBg)
            bindTex0(texture, "u_TextureUnit", lockTexture)
            texture.f("u_Opacity", total * dim)
            background.draw(GLES30.GL_TRIANGLE_STRIP)
            if (homeBg > 0f) {
                bindTex0(texture, "u_TextureUnit", homeTexture)
                texture.f("u_Opacity", (homeBg / total) * dim)
                background.draw(GLES30.GL_TRIANGLE_STRIP)
            }
        } else if (homeBg > 0f) {
            bindTex0(texture, "u_TextureUnit", homeTexture)
            texture.f("u_Opacity", homeBg * dim)
            background.draw(GLES30.GL_TRIANGLE_STRIP)
        }

        Matrix.setIdentityM(model, 0)
        val scale = g[InfinityGeometryMotion.SCALE]
        Matrix.scaleM(model, 0, scale, scale, scale)
        Matrix.rotateM(model, 0, g[InfinityGeometryMotion.ROTATE] + state.rotationY(), 0f, 1f, 0f)
        Matrix.rotateM(model, 0, -state.desktopY() * 8f, 1f, 0f, 0f)
        Matrix.multiplyMM(mvp, 0, projection, 0, model, 0)
        InfinityParallax.foreground(mvp, state)
        val starGain = state.aodStarGain()
        // 星点与顶点节点采用加色发光混合，线条与面片恢复标准 alpha 混合
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE)
        drawPolygon(dot!!, stars, GLES30.GL_POINTS, g[InfinityGeometryMotion.STARS] * starGain, g[InfinityGeometryMotion.BRIGHT], state.groups, dim)
        drawPolygon(dot!!, points!!, GLES30.GL_POINTS, max(g[InfinityGeometryMotion.DOTS], state.pulseDots()) * starGain, g[InfinityGeometryMotion.BRIGHT], state.groups, dim)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        drawPolygon(line!!, lines!!, GLES30.GL_LINES, max(g[InfinityGeometryMotion.LINES], state.pulseLines()), 0.1f, state.groups, dim)
        drawPolygon(face!!, faces!!, GLES30.GL_TRIANGLES, g[InfinityGeometryMotion.FACES], 0f, state.groups, dim)
    }

    private fun drawPolygon(
        shader: InfinityAssetGl,
        mesh: GlMesh,
        mode: Int,
        alpha: Float,
        brightness: Float,
        groups: FloatArray,
        dim: Float,
    ) {
        if (alpha <= 0f) return
        shader.use()
        shader.matrix("uWorldMatrix", mvp)
        shader.f("uGlobalAlpha", alpha * dim)
        shader.f("uOverBrightness", brightness)
        shader.f("uPointSizeRatio", 0.64f * width / 1080f * 3f)
        shader.f("uNear", max(width, height) * 0.5f)
        val loc = shader.at("uGroupAlpha")
        if (loc >= 0) GLES30.glUniform1fv(loc, 5, groups, 0)
        mesh.draw(mode)
    }

    private fun drawGradient(mesh: GlMesh, alpha: Float, dim: Float) {
        if (alpha <= 0f) return
        val c = color!!
        c.use()
        c.matrix("u_Matrix", mvp)
        c.f("u_Opacity", alpha * dim)
        mesh.draw(GLES30.GL_TRIANGLES)
    }

    override fun close() {
        for (m in meshes) m.close()
        meshes.clear()
        for (s in shaders) s.close()
        shaders.clear()
        if (textures.isNotEmpty()) {
            GLES30.glDeleteTextures(textures.size, textures.toIntArray(), 0)
            textures.clear()
        }
    }
}
