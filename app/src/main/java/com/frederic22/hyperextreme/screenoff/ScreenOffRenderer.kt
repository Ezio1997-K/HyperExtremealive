package com.frederic22.hyperextreme.screenoff

import android.graphics.Bitmap
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * 熄屏特效硬件加速 2D Canvas 渲染器（支持全部 17 种动画）。
 *
 * 设计原则：
 * 1. [prepare] 阶段一次性预计算粒子、碎片、条带几何数据；
 * 2. [draw] 阶段零位图分配、零大数组分配，确保 120Hz 流畅渲染；
 * 3. 同一个渲染器同时驱动「App 内全屏实时预览」和「SystemUI 真实熄屏覆盖层」。
 */
class ScreenOffRenderer(
    val effect: ScreenOffEffect,
    val config: ScreenOffConfig,
    seed: Long = System.nanoTime(),
    private val customOriginNormX: Float? = null,
    private val customOriginNormY: Float? = null,
) {
    private val rng = Random(seed)

    private var width = 1f
    private var height = 1f
    private var originX = 0.5f
    private var originY = 0.5f
    internal val resolvedOriginX: Float get() = originX
    internal val resolvedOriginY: Float get() = originY
    private var maxDist = 1f
    private var source: Bitmap? = null

    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val srcRect = Rect()
    private val dstRect = RectF()
    private val tempMatrix = Matrix()
    private val camera = Camera()
    private val tempPath = Path()
    private val edgePath = Path()

    // Reusable per-effect precomputed state
    private var shards: Array<CrackShard> = emptyArray()
    private var crackRingRadii: FloatArray = FloatArray(0)
    private var particles: Array<Particle> = emptyArray()
    private var strips: Array<Strip> = emptyArray()
    private var tiles: Array<Tile> = emptyArray()
    private var inkLobes: FloatArray = FloatArray(0)
    private var waveNoise: FloatArray = FloatArray(0)
    private var redFilter: ColorMatrixColorFilter? = null
    private var cyanFilter: ColorMatrixColorFilter? = null

    private class CrackShard(
        val path: Path,
        val cx: Float,
        val cy: Float,
        val vx: Float,
        val vy: Float,
        val vRot: Float,
        val delay: Float,
    )

    private class Particle(
        val x: Float,
        val y: Float,
        val size: Float,
        val color: Int,
        val delay: Float,
        val vx: Float,
        val vy: Float,
        val phase: Float,
        val angle: Float,
        val radius: Float,
    )

    private class Strip(
        val index: Int,
        val delay: Float,
        val speed: Float,
        val tilt: Float,
        val dir: Float,
    )

    private class Tile(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val srcLeft: Int,
        val srcTop: Int,
        val srcRight: Int,
        val srcBottom: Int,
        val delay: Float,
    )

    fun prepare(viewWidth: Int, viewHeight: Int, bitmap: Bitmap?) {
        width = max(1, viewWidth).toFloat()
        height = max(1, viewHeight).toFloat()
        source = bitmap?.takeUnless { it.isRecycled }
        val zone = ScreenOffZone.fromIndex(config.zone)
        val (ox, oy) = if (
            zone == ScreenOffZone.FOLLOW_TAP &&
            customOriginNormX != null &&
            customOriginNormY != null &&
            customOriginNormX.isFinite() &&
            customOriginNormY.isFinite()
        ) {
            (customOriginNormX.coerceIn(0.02f, 0.98f) * width) to
                (customOriginNormY.coerceIn(0.02f, 0.98f) * height)
        } else {
            zone.resolveOrigin(width, height, rng)
        }
        originX = ox
        originY = oy
        maxDist = max(
            1f,
            max(
                max(hypot(ox, oy), hypot(width - ox, oy)),
                max(hypot(ox, height - oy), hypot(width - ox, height - oy)),
            ),
        )

        shards = emptyArray()
        crackRingRadii = FloatArray(0)
        particles = emptyArray()
        strips = emptyArray()
        tiles = emptyArray()
        inkLobes = FloatArray(0)
        waveNoise = FloatArray(0)

        when (effect) {
            ScreenOffEffect.CRACK -> prepareCrack()
            ScreenOffEffect.PIXEL -> prepareGridParticles(baseCols = 22)
            ScreenOffEffect.ASH -> {
                prepareGridParticles(baseCols = 28)
                prepareWaveNoise(count = 29)
            }
            ScreenOffEffect.SAND -> {
                prepareGridParticles(baseCols = 32)
                prepareWaveNoise(count = 33)
            }
            ScreenOffEffect.THANOS -> {
                prepareGridParticles(baseCols = 30)
                prepareThanosLobes(count = 28)
            }
            ScreenOffEffect.VORTEX -> prepareGridParticles(baseCols = 26)
            ScreenOffEffect.SLICE -> prepareStrips(baseCount = 12)
            ScreenOffEffect.MELT -> prepareStrips(baseCount = 18)
            ScreenOffEffect.TILES -> prepareTiles()
            ScreenOffEffect.INK -> prepareInk()
            ScreenOffEffect.GLITCH -> prepareGlitch()
            else -> Unit
        }
    }

    fun draw(canvas: Canvas, rawProgress: Float) {
        val t = rawProgress.coerceIn(0f, 1f)
        canvas.drawColor(Color.BLACK)
        if (t >= 1f) return

        val bmp = source
        if (bmp == null || bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) {
            drawFallbackFade(canvas, t)
            return
        }

        when (effect) {
            ScreenOffEffect.CRACK -> drawCrack(canvas, bmp, t)
            ScreenOffEffect.PIXEL -> drawPixel(canvas, bmp, t)
            ScreenOffEffect.SLICE -> drawSlice(canvas, bmp, t)
            ScreenOffEffect.CRT -> drawCrt(canvas, bmp, t)
            ScreenOffEffect.ASH -> drawAsh(canvas, bmp, t)
            ScreenOffEffect.SAND -> drawSand(canvas, bmp, t)
            ScreenOffEffect.MELT -> drawMelt(canvas, bmp, t)
            ScreenOffEffect.THANOS -> drawThanos(canvas, bmp, t)
            ScreenOffEffect.FLICKER -> drawFlicker(canvas, bmp, t)
            ScreenOffEffect.FLIP -> drawFlip(canvas, bmp, t)
            ScreenOffEffect.GLITCH -> drawGlitch(canvas, bmp, t)
            ScreenOffEffect.INK -> drawInk(canvas, bmp, t)
            ScreenOffEffect.PEEL -> drawPeel(canvas, bmp, t)
            ScreenOffEffect.SWIRL -> drawSwirl(canvas, bmp, t)
            ScreenOffEffect.TILES -> drawTiles(canvas, bmp, t)
            ScreenOffEffect.VORTEX -> drawVortex(canvas, bmp, t)
            ScreenOffEffect.WAVE -> drawWave(canvas, bmp, t)
        }
    }

    private fun drawFallbackFade(canvas: Canvas, t: Float) {
        fillPaint.reset()
        fillPaint.color = Color.argb(((1f - t) * 200f).toInt().coerceIn(0, 255), 32, 36, 48)
        canvas.drawRect(0f, 0f, width, height, fillPaint)
    }

    private fun drawFullBitmap(canvas: Canvas, bmp: Bitmap, alpha: Int = 255) {
        bmpPaint.alpha = alpha.coerceIn(0, 255)
        bmpPaint.colorFilter = null
        srcRect.set(0, 0, bmp.width, bmp.height)
        dstRect.set(0f, 0f, width, height)
        canvas.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
    }

    // ------------------------------------------------------------------ 1. CRACK (碎屏)

    private fun prepareCrack() {
        val rays = (10 * config.particleScale).toInt().coerceIn(6, 20)
        val rings = (3 * config.particleScale).toInt().coerceIn(2, 5)
        val angles = FloatArray(rays) { i ->
            val base = (i.toFloat() / rays) * (2f * PI.toFloat())
            base + (rng.nextFloat() - 0.5f) * (PI.toFloat() / rays)
        }.apply { sort() }

        val radii = FloatArray(rings + 1)
        radii[0] = 0f
        for (r in 1..rings) {
            val frac = r.toFloat() / rings
            radii[r] = if (r == rings) maxDist * 1.15f else maxDist * frac * (0.75f + rng.nextFloat() * 0.25f)
        }
        crackRingRadii = radii

        val list = ArrayList<CrackShard>(rays * rings)
        for (r in 0 until rings) {
            val r0 = radii[r]
            val r1 = radii[r + 1]
            for (i in 0 until rays) {
                val a0 = angles[i]
                val a1 = if (i + 1 < rays) angles[i + 1] else angles[0] + 2f * PI.toFloat()
                val p = Path()
                val x00 = originX + cos(a0) * r0
                val y00 = originY + sin(a0) * r0
                val x10 = originX + cos(a1) * r0
                val y10 = originY + sin(a1) * r0
                val x11 = originX + cos(a1) * r1
                val y11 = originY + sin(a1) * r1
                val x01 = originX + cos(a0) * r1
                val y01 = originY + sin(a0) * r1
                if (r == 0) {
                    p.moveTo(originX, originY)
                    p.lineTo(x01, y01)
                    p.lineTo(x11, y11)
                    p.close()
                } else {
                    p.moveTo(x00, y00)
                    p.lineTo(x01, y01)
                    p.lineTo(x11, y11)
                    p.lineTo(x10, y10)
                    p.close()
                }
                val midA = (a0 + a1) * 0.5f
                val midR = (r0 + min(r1, maxDist)) * 0.5f
                val cx = originX + cos(midA) * midR
                val cy = originY + sin(midA) * midR
                val blast = (60f + rng.nextFloat() * 140f) * config.intensity
                list.add(
                    CrackShard(
                        path = p,
                        cx = cx,
                        cy = cy,
                        vx = cos(midA) * blast,
                        vy = sin(midA) * blast - 60f * config.intensity,
                        vRot = (rng.nextFloat() - 0.5f) * 90f * config.intensity,
                        delay = (r.toFloat() / rings) * 0.14f + rng.nextFloat() * 0.08f,
                    ),
                )
            }
        }
        shards = list.toTypedArray()
    }

    private fun drawCrack(canvas: Canvas, bmp: Bitmap, t: Float) {
        val crackEnd = 0.34f
        if (t < crackEnd) {
            val ct = (t / crackEnd).coerceIn(0f, 1f)
            drawFullBitmap(canvas, bmp, 255)
            // Impact glow
            val glowRadius = maxDist * 0.35f * easeOutCubic(ct) * config.intensity
            if (glowRadius > 1f) {
                fillPaint.reset()
                fillPaint.shader = RadialGradient(
                    originX,
                    originY,
                    glowRadius,
                    Color.argb(((1f - ct * 0.5f) * 180).toInt(), 220, 240, 255),
                    Color.TRANSPARENT,
                    Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(originX, originY, glowRadius, fillPaint)
                fillPaint.shader = null
            }
            // Crack lines
            strokePaint.color = Color.argb((easeOutCubic(ct) * 235).toInt(), 245, 250, 255)
            strokePaint.strokeWidth = 2.4f
            canvas.save()
            canvas.clipRect(0f, 0f, width, height)
            val reach = maxDist * 1.2f * easeOutCubic(ct)
            tempPath.reset()
            tempPath.addCircle(originX, originY, reach, Path.Direction.CW)
            canvas.clipPath(tempPath)
            for (s in shards) {
                canvas.drawPath(s.path, strokePaint)
            }
            canvas.restore()
        } else {
            val ft = ((t - crackEnd) / (1f - crackEnd)).coerceIn(0f, 1f)
            val gravity = height * 1.45f * config.intensity
            for (s in shards) {
                val lt = ((ft - s.delay) / (1f - s.delay)).coerceIn(0f, 1f)
                if (lt >= 1f) continue
                val dx = s.vx * lt
                val dy = s.vy * lt + 0.5f * gravity * lt * lt
                val rot = s.vRot * lt
                val alpha = ((1f - lt * lt) * 255).toInt().coerceIn(0, 255)
                canvas.save()
                canvas.translate(dx, dy)
                canvas.rotate(rot, s.cx, s.cy)
                canvas.clipPath(s.path)
                drawFullBitmap(canvas, bmp, alpha)
                strokePaint.color = Color.argb((alpha * 0.7f).toInt(), 235, 245, 255)
                strokePaint.strokeWidth = 1.8f
                canvas.drawPath(s.path, strokePaint)
                canvas.restore()
            }
        }
    }

    // ------------------------------------------------------------------ Grid Particles (PIXEL / ASH / SAND / THANOS / VORTEX)

    private fun prepareGridParticles(baseCols: Int) {
        val bmp = source?.takeUnless { it.isRecycled } ?: return
        val cols = (baseCols * config.particleScale).toInt().coerceIn(10, 48)
        val cellW = width / cols
        val rows = max(1, (height / cellW).toInt()).coerceIn(10, 96)
        val cellH = height / rows
        val list = ArrayList<Particle>(cols * rows)

        val bw = bmp.width
        val bh = bmp.height
        for (r in 0 until rows) {
            val py = (r + 0.5f) * cellH
            val sy = ((r + 0.5f) / rows * bh).toInt().coerceIn(0, bh - 1)
            for (c in 0 until cols) {
                val px = (c + 0.5f) * cellW
                val sx = ((c + 0.5f) / cols * bw).toInt().coerceIn(0, bw - 1)
                val color = bmp.getPixel(sx, sy)
                val dist = hypot(px - originX, py - originY)
                val distNorm = (dist / maxDist).coerceIn(0f, 1f)
                val angle = atan2(py - originY, px - originX)
                list.add(
                    Particle(
                        x = px,
                        y = py,
                        size = max(cellW, cellH),
                        color = color,
                        delay = (distNorm * 0.45f + rng.nextFloat() * 0.25f).coerceIn(0f, 0.72f),
                        vx = (rng.nextFloat() - 0.5f) * 2f,
                        vy = (rng.nextFloat() - 0.5f) * 2f,
                        phase = rng.nextFloat() * 2f * PI.toFloat(),
                        angle = angle,
                        radius = dist,
                    ),
                )
            }
        }
        particles = list.toTypedArray()
    }

    private fun prepareWaveNoise(count: Int) {
        waveNoise = FloatArray(count) { rng.nextFloat() - 0.5f }
    }

    private fun prepareThanosLobes(count: Int) {
        waveNoise = FloatArray(count) { 0.80f + rng.nextFloat() * 0.40f }
    }

    // ------------------------------------------------------------------ 2. PIXEL (像素消散)

    private fun drawPixel(canvas: Canvas, bmp: Bitmap, t: Float) {
        val mix = smoothstep(0f, 0.16f, t)
        if (mix < 0.999f) {
            drawFullBitmap(canvas, bmp, ((1f - mix) * 255f).toInt().coerceIn(0, 255))
        }
        if (mix <= 0.001f) return

        fillPaint.reset()
        val jitterAmp = width * 0.08f * config.intensity
        for (p in particles) {
            val effDelay = (0.08f + p.delay * 0.78f).coerceIn(0.08f, 0.82f)
            val lt = ((t - effDelay) / (1f - effDelay)).coerceIn(0f, 1f)
            if (lt >= 1f) continue
            val scale = (1f - easeInQuad(lt)).coerceIn(0f, 1f)
            val half = p.size * 0.52f * scale
            if (half < 0.4f) continue
            val jx = p.vx * jitterAmp * lt * lt
            val jy = p.vy * jitterAmp * lt * lt
            fillPaint.color = p.color
            fillPaint.alpha = (mix * (1f - lt * 0.85f) * 255f).toInt().coerceIn(0, 255)
            canvas.drawRect(p.x + jx - half, p.y + jy - half, p.x + jx + half, p.y + jy + half, fillPaint)
        }
    }

    // ------------------------------------------------------------------ 3. SLICE (百叶窗)

    private fun prepareStrips(baseCount: Int) {
        val count = (baseCount * config.particleScale).toInt().coerceIn(6, 32)
        strips = Array(count) { i ->
            Strip(
                index = i,
                delay = (i.toFloat() / count) * 0.28f + rng.nextFloat() * 0.14f,
                speed = 0.75f + rng.nextFloat() * 0.65f,
                tilt = (rng.nextFloat() - 0.5f) * 14f * config.intensity,
                dir = if (i % 2 == 0) 1f else -1f,
            )
        }
    }

    private fun drawSlice(canvas: Canvas, bmp: Bitmap, t: Float) {
        val count = strips.size
        if (count == 0) return
        val stripH = height / count
        val srcStripH = bmp.height.toFloat() / count
        for (s in strips) {
            val lt = ((t - s.delay * 0.6f) / (1f - s.delay * 0.6f)).coerceIn(0f, 1f)
            if (lt >= 1f) continue
            val e = easeInCubic(lt)
            val top = s.index * stripH
            val dx = s.dir * width * 1.15f * e * config.intensity
            val dy = sin(s.index.toFloat()) * 16f * e
            val rot = s.tilt * e
            val alpha = ((1f - lt * 0.85f) * 255).toInt().coerceIn(0, 255)

            srcRect.set(0, (s.index * srcStripH).toInt(), bmp.width, ((s.index + 1) * srcStripH).toInt().coerceAtLeast(1))
            dstRect.set(0f, top, width, top + stripH + 1f)
            bmpPaint.alpha = alpha
            bmpPaint.colorFilter = null

            canvas.save()
            canvas.translate(dx, dy)
            canvas.rotate(rot, width * 0.5f, top + stripH * 0.5f)
            canvas.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
            canvas.restore()
        }
    }

    // ------------------------------------------------------------------ 4. CRT (CRT 关机)

    private fun drawCrt(canvas: Canvas, bmp: Bitmap, t: Float) {
        val phase1 = 0.52f
        val phase2 = 0.86f
        val lineH = (4f * config.particleScale).coerceIn(2f, 10f)
        if (t < phase1) {
            val pt = easeInCubic((t / phase1).coerceIn(0f, 1f))
            val curH = height * (1f - pt) + lineH * pt
            val top = (height - curH) * 0.5f
            srcRect.set(0, 0, bmp.width, bmp.height)
            dstRect.set(0f, top, width, top + curH)
            bmpPaint.alpha = 255
            bmpPaint.colorFilter = null
            canvas.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
            // Bright phosphor wash as it compresses
            fillPaint.reset()
            fillPaint.color = Color.argb((pt * 190).toInt().coerceIn(0, 255), 220, 240, 255)
            canvas.drawRect(dstRect, fillPaint)
        } else if (t < phase2) {
            val pt = easeOutCubic(((t - phase1) / (phase2 - phase1)).coerceIn(0f, 1f))
            val curW = width * (1f - pt) + lineH * 1.8f * pt
            val left = (width - curW) * 0.5f
            val cy = height * 0.5f
            val h = lineH * (1f - pt * 0.35f)
            fillPaint.reset()
            fillPaint.color = Color.argb(120, 180, 225, 255)
            canvas.drawRoundRect(left - 8f, cy - h * 1.8f, left + curW + 8f, cy + h * 1.8f, h, h, fillPaint)
            fillPaint.color = Color.WHITE
            canvas.drawRoundRect(left, cy - h * 0.5f, left + curW, cy + h * 0.5f, h * 0.5f, h * 0.5f, fillPaint)
        } else {
            val pt = ((t - phase2) / (1f - phase2)).coerceIn(0f, 1f)
            val r = (1f - pt) * 18f * config.intensity
            if (r > 0.5f) {
                fillPaint.reset()
                fillPaint.shader = RadialGradient(
                    width * 0.5f,
                    height * 0.5f,
                    r * 2.5f,
                    Color.argb(((1f - pt) * 255).toInt(), 255, 255, 255),
                    Color.TRANSPARENT,
                    Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(width * 0.5f, height * 0.5f, r * 2.5f, fillPaint)
                fillPaint.shader = null
            }
        }
    }

    // ------------------------------------------------------------------ 5. ASH (灰烬升腾)

    private fun drawAsh(canvas: Canvas, bmp: Bitmap, t: Float) {
        val waveEnd = 0.78f
        val intensityClamped = config.intensity.coerceIn(0.6f, 1.5f)
        val jaggedAmp = height * 0.055f * intensityClamped
        val pad = jaggedAmp * 1.15f
        val segs = max(1, waveNoise.size - 1)

        // Retain crisp HD image above the bottom-to-top organic jagged burn wavefront
        if (t < waveEnd) {
            val waveT = (t / waveEnd).coerceIn(0f, 1f)
            val baseY = (height + pad) - (height + 2f * pad) * waveT

            tempPath.reset()
            edgePath.reset()
            for (i in 0..segs) {
                val ex = (i.toFloat() / segs) * width
                val noise = if (i < waveNoise.size) waveNoise[i] else 0f
                val ey = baseY + (noise + 0.35f * sin(i * 0.9f + t * 10f)) * jaggedAmp
                if (i == 0) {
                    tempPath.moveTo(ex, ey)
                    edgePath.moveTo(ex, ey)
                } else {
                    tempPath.lineTo(ex, ey)
                    edgePath.lineTo(ex, ey)
                }
            }
            tempPath.lineTo(width, 0f)
            tempPath.lineTo(0f, 0f)
            tempPath.close()

            canvas.save()
            canvas.clipPath(tempPath)
            drawFullBitmap(canvas, bmp, 255)
            canvas.restore()

            // Subtle warm ember line softening the burn seam (0 alpha at Frame 0)
            val seamEnv = smoothstep(0.01f, 0.07f, t) * (1f - smoothstep(waveEnd - 0.08f, waveEnd, t))
            if (seamEnv > 0.01f) {
                strokePaint.strokeCap = Paint.Cap.ROUND
                strokePaint.strokeJoin = Paint.Join.ROUND
                strokePaint.strokeWidth = (13f * intensityClamped).coerceIn(6f, 20f)
                strokePaint.color = Color.argb((seamEnv * 85f).toInt().coerceIn(0, 255), 255, 88, 24)
                canvas.drawPath(edgePath, strokePaint)
                strokePaint.strokeWidth = (3.2f * intensityClamped).coerceIn(2f, 5.5f)
                strokePaint.color = Color.argb((seamEnv * 185f).toInt().coerceIn(0, 255), 255, 190, 96)
                canvas.drawPath(edgePath, strokePaint)
            }
        }

        // Draw ONLY active detached ash/ember particles along & behind the wavefront
        fillPaint.reset()
        val lift = height * 0.42f * config.intensity
        val drift = width * 0.14f * config.intensity
        val totalSpan = height + 2f * pad
        for (p in particles) {
            val segIdx = ((p.x / width) * segs).toInt().coerceIn(0, segs)
            val localOffset = if (segIdx < waveNoise.size) waveNoise[segIdx] * jaggedAmp else 0f
            val hitT = ((height + pad - (p.y - localOffset)) / totalSpan) * waveEnd
            val startT = (hitT + p.vx * 0.025f).coerceIn(0.005f, waveEnd)
            val life = min(0.42f, (1f - startT).coerceAtLeast(0.08f))
            val lt = (t - startT) / life
            if (lt <= 0f || lt >= 1f) continue

            val e = easeInQuad(lt)
            val x = p.x + sin(p.phase + lt * 7.5f) * drift * lt + p.vx * width * 0.02f * lt
            val y = p.y - lift * e
            val half = max(0.8f, p.size * (0.24f + 0.14f * (1f - lt)) * (1f - lt * 0.55f))
            val ember = (sin(min(1f, lt * 1.4f) * PI.toFloat()) * 0.72f).coerceIn(0f, 1f)
            fillPaint.color = blendColor(p.color, Color.rgb(255, 118, 42), ember)
            fillPaint.alpha = (smoothstep(0f, 0.08f, lt) * (1f - lt) * 255f).toInt().coerceIn(0, 255)
            canvas.drawRect(x - half, y - half, x + half, y + half, fillPaint)
        }
    }

    // ------------------------------------------------------------------ 6. SAND (风沙吹散)

    private fun drawSand(canvas: Canvas, bmp: Bitmap, t: Float) {
        val waveEnd = 0.78f
        val intensityClamped = config.intensity.coerceIn(0.6f, 1.5f)
        val waveAmp = width * 0.085f * intensityClamped
        val pad = waveAmp * 1.2f
        val segs = max(1, waveNoise.size - 1)

        // Retain crisp HD image on the unblown right side of the wavy wind front
        if (t < waveEnd) {
            val waveT = (t / waveEnd).coerceIn(0f, 1f)
            val baseX = -pad + (width + 2f * pad) * waveT

            tempPath.reset()
            for (i in 0..segs) {
                val ey = (i.toFloat() / segs) * height
                val noise = if (i < waveNoise.size) waveNoise[i] else 0f
                val ex = baseX + (noise * 0.65f + 0.35f * sin(i * 0.55f - t * 9f)) * waveAmp
                if (i == 0) tempPath.moveTo(ex, ey) else tempPath.lineTo(ex, ey)
            }
            tempPath.lineTo(width, height)
            tempPath.lineTo(width, 0f)
            tempPath.close()

            canvas.save()
            canvas.clipPath(tempPath)
            drawFullBitmap(canvas, bmp, 255)
            canvas.restore()
        }

        // Draw ONLY active fine sand grains peeling off along & behind the wind front
        fillPaint.reset()
        val windX = width * 0.85f * config.intensity
        val gustY = height * 0.12f * config.intensity
        val totalSpan = width + 2f * pad
        for (p in particles) {
            val segIdx = ((p.y / height) * segs).toInt().coerceIn(0, segs)
            val localOffset = if (segIdx < waveNoise.size) waveNoise[segIdx] * 0.65f * waveAmp else 0f
            val hitT = (((p.x - localOffset) + pad) / totalSpan) * waveEnd
            val startT = (hitT + p.vy * 0.025f).coerceIn(0.005f, waveEnd)
            val life = min(0.38f, (1f - startT).coerceAtLeast(0.08f))
            val lt = (t - startT) / life
            if (lt <= 0f || lt >= 1f) continue

            val e = easeInCubic(lt)
            val x = p.x + windX * e * (0.72f + abs(p.vx) * 0.45f)
            val y = p.y + sin(p.phase + lt * 8.5f) * gustY * lt - gustY * 0.42f * e
            val radius = max(0.85f, p.size * (0.20f + 0.14f * (1f - lt)) * (1f - lt * 0.5f))
            fillPaint.color = p.color
            fillPaint.alpha = (smoothstep(0f, 0.08f, lt) * (1f - lt * 0.92f) * 255f).toInt().coerceIn(0, 255)
            canvas.drawCircle(x, y, radius, fillPaint)
        }
    }

    // ------------------------------------------------------------------ 7. MELT (条带垂落)

    private fun drawMelt(canvas: Canvas, bmp: Bitmap, t: Float) {
        val count = strips.size
        if (count == 0) return
        val stripW = width / count
        val srcStripW = bmp.width.toFloat() / count
        for (s in strips) {
            val lt = ((t - s.delay * 0.55f) / (1f - s.delay * 0.55f)).coerceIn(0f, 1f)
            if (lt >= 1f) continue
            val e = easeInCubic(lt)
            val left = s.index * stripW
            val dy = height * 1.15f * e * s.speed * config.intensity
            val rot = s.tilt * 0.45f * e
            val alpha = ((1f - lt * 0.7f) * 255).toInt().coerceIn(0, 255)

            srcRect.set((s.index * srcStripW).toInt(), 0, ((s.index + 1) * srcStripW).toInt().coerceAtLeast(1), bmp.height)
            dstRect.set(left, 0f, left + stripW + 1f, height)
            bmpPaint.alpha = alpha
            bmpPaint.colorFilter = null

            canvas.save()
            canvas.translate(0f, dy)
            canvas.rotate(rot, left + stripW * 0.5f, height * 0.5f)
            canvas.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
            canvas.restore()
        }
    }

    // ------------------------------------------------------------------ 8. THANOS (崩解成尘)

    private fun drawThanos(canvas: Canvas, bmp: Bitmap, t: Float) {
        val waveEnd = 0.80f
        val maxWaveRadius = maxDist * 1.45f
        val lobes = max(8, waveNoise.size)
        val intensityClamped = config.intensity.coerceIn(0.6f, 1.4f)

        // Retain crisp HD image outside the expanding organic dissolution boundary
        if (t < waveEnd) {
            val waveT = (t / waveEnd).coerceIn(0f, 1f)
            val baseR = maxWaveRadius * easeInQuad(waveT)
            if (baseR <= 1f) {
                drawFullBitmap(canvas, bmp, 255)
            } else {
                tempPath.reset()
                for (i in 0 until lobes) {
                    val angle = (i.toFloat() / lobes) * (2f * PI.toFloat())
                    val lobe = if (i < waveNoise.size) waveNoise[i] else 1f
                    val wobble = lobe + sin(angle * 4f + t * 5.5f) * 0.06f * intensityClamped
                    val r = baseR * wobble
                    val x = originX + cos(angle) * r
                    val y = originY + sin(angle) * r
                    if (i == 0) tempPath.moveTo(x, y) else tempPath.lineTo(x, y)
                }
                tempPath.close()

                canvas.save()
                canvas.clipOutPath(tempPath)
                drawFullBitmap(canvas, bmp, 255)
                canvas.restore()
            }
        }

        // Emit fine dust particles only after the organic boundary sweeps past them
        fillPaint.reset()
        val spread = max(width, height) * 0.36f * config.intensity
        val twoPi = 2f * PI.toFloat()
        for (p in particles) {
            val normAngle = (((p.angle / twoPi) % 1f) + 1f) % 1f
            val lobeIdx = (normAngle * lobes).toInt().coerceIn(0, lobes - 1)
            val localScale = if (lobeIdx < waveNoise.size) waveNoise[lobeIdx] else 1f
            val hitWaveT = sqrt((p.radius / (maxWaveRadius * localScale)).coerceIn(0f, 1f))
            val startT = (hitWaveT * waveEnd + p.vx * 0.025f).coerceIn(0.005f, waveEnd)
            val life = min(0.42f, (1f - startT).coerceAtLeast(0.08f))
            val lt = (t - startT) / life
            if (lt <= 0f || lt >= 1f) continue

            val e = easeOutCubic(lt)
            val dx = (cos(p.angle) * 0.58f + 0.32f + p.vx * 0.38f) * spread * e
            val dy = (sin(p.angle) * 0.42f - 0.42f + p.vy * 0.38f) * spread * e
            val half = max(0.75f, p.size * (0.22f + 0.14f * (1f - lt)) * (1f - lt * 0.62f))
            fillPaint.color = p.color
            fillPaint.alpha = (smoothstep(0f, 0.08f, lt) * (1f - lt) * 255f).toInt().coerceIn(0, 255)
            canvas.drawRect(p.x + dx - half, p.y + dy - half, p.x + dx + half, p.y + dy + half, fillPaint)
        }
    }

    // ------------------------------------------------------------------ 9. FLICKER (故障闪烁)

    private fun drawFlicker(canvas: Canvas, bmp: Bitmap, t: Float) {
        val pulse = sin(t * 42f * config.intensity)
        val visible = when {
            t > 0.88f -> false
            t > 0.65f -> pulse > 0.35f
            t > 0.35f -> pulse > -0.2f
            else -> pulse > -0.65f
        }
        if (visible) {
            val alpha = ((1f - t * 0.65f) * 255).toInt().coerceIn(0, 255)
            drawFullBitmap(canvas, bmp, alpha)
            // Scanline overlay
            fillPaint.reset()
            fillPaint.color = Color.argb((t * 140).toInt().coerceIn(0, 180), 0, 0, 0)
            var y = 0f
            val step = (6f * config.particleScale).coerceIn(3f, 14f)
            while (y < height) {
                canvas.drawRect(0f, y, width, y + step * 0.45f, fillPaint)
                y += step
            }
            if (pulse > 0.85f) {
                fillPaint.color = Color.argb(90, 255, 255, 255)
                canvas.drawRect(0f, 0f, width, height, fillPaint)
            }
        }
    }

    // ------------------------------------------------------------------ 10. FLIP (空间翻转)

    private fun drawFlip(canvas: Canvas, bmp: Bitmap, t: Float) {
        val e = easeInCubic(t)
        val deg = 90f * e
        val scale = 1f - 0.18f * e
        canvas.save()
        camera.save()
        camera.rotateY(deg)
        camera.getMatrix(tempMatrix)
        camera.restore()
        tempMatrix.preTranslate(-width * 0.5f, -height * 0.5f)
        tempMatrix.postScale(scale, scale)
        tempMatrix.postTranslate(width * 0.5f, height * 0.5f)
        canvas.concat(tempMatrix)
        drawFullBitmap(canvas, bmp, ((1f - e * 0.3f) * 255).toInt())
        fillPaint.reset()
        fillPaint.color = Color.argb((e * 210).toInt().coerceIn(0, 255), 0, 0, 0)
        canvas.drawRect(0f, 0f, width, height, fillPaint)
        canvas.restore()
    }

    // ------------------------------------------------------------------ 11. GLITCH (故障风)

    private fun prepareGlitch() {
        val redCm = ColorMatrix(
            floatArrayOf(
                1f, 0f, 0f, 0f, 0f,
                0f, 0.2f, 0f, 0f, 0f,
                0f, 0f, 0.2f, 0f, 0f,
                0f, 0f, 0f, 0.7f, 0f,
            ),
        )
        val cyanCm = ColorMatrix(
            floatArrayOf(
                0.2f, 0f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f, 0f,
                0f, 0f, 1f, 0f, 0f,
                0f, 0f, 0f, 0.7f, 0f,
            ),
        )
        redFilter = ColorMatrixColorFilter(redCm)
        cyanFilter = ColorMatrixColorFilter(cyanCm)
        prepareStrips(baseCount = 14)
    }

    private fun drawGlitch(canvas: Canvas, bmp: Bitmap, t: Float) {
        val alpha = ((1f - easeInQuad(t)) * 255).toInt().coerceIn(0, 255)
        val shift = width * 0.08f * sin(t * 28f) * t * config.intensity

        // Base shifted slices
        val count = max(1, strips.size)
        val stripH = height / count
        val srcStripH = bmp.height.toFloat() / count
        for (i in 0 until count) {
            val s = strips[i]
            val tear = sin(t * 36f + s.index * 2.1f) * width * 0.14f * t * config.intensity
            srcRect.set(0, (i * srcStripH).toInt(), bmp.width, ((i + 1) * srcStripH).toInt().coerceAtLeast(1))
            dstRect.set(tear, i * stripH, width + tear, (i + 1) * stripH + 1f)
            bmpPaint.alpha = alpha
            bmpPaint.colorFilter = null
            canvas.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
        }
        // RGB chromatic ghosts
        srcRect.set(0, 0, bmp.width, bmp.height)
        bmpPaint.alpha = (alpha * 0.55f).toInt()
        bmpPaint.colorFilter = redFilter
        dstRect.set(shift, 0f, width + shift, height)
        canvas.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
        bmpPaint.colorFilter = cyanFilter
        dstRect.set(-shift, 0f, width - shift, height)
        canvas.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
        bmpPaint.colorFilter = null

        // Digital blackout bars
        fillPaint.reset()
        fillPaint.color = Color.BLACK
        for (i in 0 until 6) {
            val barY = ((sin(t * 17f + i * 3.7f) * 0.5f + 0.5f) * height)
            val barH = height * (0.03f + t * 0.12f)
            canvas.drawRect(0f, barY, width, barY + barH, fillPaint)
        }
    }

    // ------------------------------------------------------------------ 12. INK (墨水晕染)

    private fun prepareInk() {
        val lobes = 18
        inkLobes = FloatArray(lobes) { 0.8f + rng.nextFloat() * 0.45f }
    }

    private fun drawInk(canvas: Canvas, bmp: Bitmap, t: Float) {
        drawFullBitmap(canvas, bmp, 255)
        val e = easeInOutCubic(t)
        val baseR = maxDist * 1.25f * e
        if (baseR <= 1f) return

        tempPath.reset()
        val lobes = max(6, inkLobes.size)
        for (i in 0..lobes) {
            val idx = i % lobes
            val angle = (idx.toFloat() / lobes) * (2f * PI.toFloat())
            val wobble = inkLobes[idx] + sin(angle * 3f + t * 6f) * 0.08f * config.intensity
            val r = baseR * wobble
            val x = originX + cos(angle) * r
            val y = originY + sin(angle) * r
            if (i == 0) tempPath.moveTo(x, y) else tempPath.lineTo(x, y)
        }
        tempPath.close()

        fillPaint.reset()
        fillPaint.color = Color.argb(90, 20, 28, 42)
        canvas.save()
        canvas.scale(1.04f, 1.04f, originX, originY)
        canvas.drawPath(tempPath, fillPaint)
        canvas.restore()

        fillPaint.color = Color.BLACK
        canvas.drawPath(tempPath, fillPaint)
    }

    // ------------------------------------------------------------------ 13. PEEL (揭页)

    private fun drawPeel(canvas: Canvas, bmp: Bitmap, t: Float) {
        val e = easeInOutCubic(t)
        val diag = width + height
        val cut = diag * (1f - e)

        // Remaining flat page region: x + y <= cut
        tempPath.reset()
        tempPath.moveTo(0f, 0f)
        tempPath.lineTo(min(width, cut), 0f)
        if (cut > width) {
            tempPath.lineTo(width, min(height, cut - width))
        }
        if (cut > height) {
            tempPath.lineTo(min(width, cut - height), height)
        }
        tempPath.lineTo(0f, min(height, cut))
        tempPath.close()

        canvas.save()
        canvas.clipPath(tempPath)
        drawFullBitmap(canvas, bmp, 255)
        canvas.restore()

        // Curled highlight fold along x + y = cut
        val foldW = (42f * config.intensity).coerceIn(18f, 90f)
        val x1 = min(width, cut)
        val y1 = max(0f, cut - width)
        val x2 = max(0f, cut - height)
        val y2 = min(height, cut)
        strokePaint.color = Color.argb(((1f - t * 0.5f) * 210).toInt(), 235, 240, 250)
        strokePaint.strokeWidth = foldW * (1f - abs(e - 0.5f) * 1.4f).coerceAtLeast(0.15f)
        canvas.drawLine(x1, y1, x2, y2, strokePaint)
    }

    // ------------------------------------------------------------------ 14. SWIRL (旋涡)

    private fun drawSwirl(canvas: Canvas, bmp: Bitmap, t: Float) {
        val rings = (9 * config.particleScale).toInt().coerceIn(5, 16)
        val e = easeInCubic(t)
        for (i in rings - 1 downTo 0) {
            val frac = (i + 1f) / rings
            val r = maxDist * frac * (1f - e * 0.88f)
            if (r < 1f) continue
            val rot = (1f - frac * 0.5f) * 320f * e * config.intensity
            val scale = (1f - e * 0.92f).coerceAtLeast(0.01f)
            val alpha = ((1f - e * 0.85f) * 255).toInt().coerceIn(0, 255)

            tempPath.reset()
            tempPath.addCircle(originX, originY, r, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(tempPath)
            canvas.translate(originX, originY)
            canvas.rotate(rot)
            canvas.scale(scale, scale)
            canvas.translate(-originX, -originY)
            drawFullBitmap(canvas, bmp, alpha)
            canvas.restore()
        }
    }

    // ------------------------------------------------------------------ 15. TILES (瓦片翻转)

    private fun prepareTiles() {
        val bmp = source ?: return
        val cols = (6 * config.particleScale).toInt().coerceIn(4, 12)
        val tileW = width / cols
        val rows = max(1, (height / tileW).toInt()).coerceIn(6, 22)
        val tileH = height / rows
        val srcW = bmp.width.toFloat() / cols
        val srcH = bmp.height.toFloat() / rows

        val list = ArrayList<Tile>(cols * rows)
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val cx = (c + 0.5f) * tileW
                val cy = (r + 0.5f) * tileH
                val distNorm = (hypot(cx - originX, cy - originY) / maxDist).coerceIn(0f, 1f)
                list.add(
                    Tile(
                        left = c * tileW,
                        top = r * tileH,
                        right = (c + 1) * tileW,
                        bottom = (r + 1) * tileH,
                        srcLeft = (c * srcW).toInt(),
                        srcTop = (r * srcH).toInt(),
                        srcRight = ((c + 1) * srcW).toInt().coerceAtLeast(1),
                        srcBottom = ((r + 1) * srcH).toInt().coerceAtLeast(1),
                        delay = distNorm * 0.52f,
                    ),
                )
            }
        }
        tiles = list.toTypedArray()
    }

    private fun drawTiles(canvas: Canvas, bmp: Bitmap, t: Float) {
        bmpPaint.colorFilter = null
        for (tile in tiles) {
            val lt = ((t - tile.delay) / (1f - tile.delay)).coerceIn(0f, 1f)
            if (lt >= 1f) continue
            val e = easeInCubic(lt)
            val scaleX = cos(e * (PI.toFloat() * 0.5f)).coerceAtLeast(0f)
            if (scaleX < 0.02f) continue
            val cx = (tile.left + tile.right) * 0.5f
            val cy = (tile.top + tile.bottom) * 0.5f
            srcRect.set(tile.srcLeft, tile.srcTop, tile.srcRight, tile.srcBottom)
            dstRect.set(tile.left, tile.top, tile.right, tile.bottom)
            bmpPaint.alpha = ((1f - e * 0.4f) * 255).toInt().coerceIn(0, 255)
            canvas.save()
            canvas.scale(scaleX, 1f - e * 0.12f, cx, cy)
            canvas.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
            canvas.restore()
        }
    }

    // ------------------------------------------------------------------ 16. VORTEX (黑洞吸入)

    private fun drawVortex(canvas: Canvas, bmp: Bitmap, t: Float) {
        val e = easeInCubic(t)
        // Shrinking background pull (starts at full 255 alpha & 1.0 scale on Frame 0)
        val bgEnd = 0.66f
        if (t < bgEnd) {
            val bt = (t / bgEnd).coerceIn(0f, 1f)
            val be = easeInQuad(bt)
            val s = 1f - be * 0.84f
            canvas.save()
            canvas.translate(originX, originY)
            canvas.rotate(be * 135f * config.intensity)
            canvas.scale(s, s)
            canvas.translate(-originX, -originY)
            drawFullBitmap(canvas, bmp, ((1f - be) * 255f).toInt().coerceIn(0, 255))
            canvas.restore()
        }
        // Spiraling fine particles into singularity (skip inactive on Frame 0, smooth fade-in)
        fillPaint.reset()
        for (p in particles) {
            val startT = (0.04f + p.delay * 0.42f).coerceIn(0.04f, 0.55f)
            val lt = ((t - startT) / (1f - startT)).coerceIn(0f, 1f)
            if (lt <= 0f || lt >= 1f) continue
            val pe = easeInQuad(lt)
            val r = p.radius * (1f - pe)
            val a = p.angle + pe * 5.2f * config.intensity
            val x = originX + cos(a) * r
            val y = originY + sin(a) * r
            val radius = max(0.85f, p.size * 0.28f * (1f - pe * 0.78f))
            val fadeIn = smoothstep(0f, 0.16f, lt)
            fillPaint.color = p.color
            fillPaint.alpha = (fadeIn * (1f - pe * 0.75f) * 255f).toInt().coerceIn(0, 255)
            canvas.drawCircle(x, y, radius, fillPaint)
        }
        // Glowing event horizon ring (smooth fade-in so Frame 0 stays unblemished)
        val horizonEnv = smoothstep(0.02f, 0.14f, t) * (1f - e)
        val horizonR = maxDist * 0.14f * horizonEnv * config.intensity
        if (horizonR > 1f) {
            strokePaint.color = Color.argb((horizonEnv * 210f).toInt().coerceIn(0, 255), 130, 170, 255)
            strokePaint.strokeWidth = 3f
            canvas.drawCircle(originX, originY, horizonR, strokePaint)
            fillPaint.color = Color.argb((horizonEnv * 255f).toInt().coerceIn(0, 255), 0, 0, 0)
            canvas.drawCircle(originX, originY, horizonR * 0.85f, fillPaint)
        }
    }

    // ------------------------------------------------------------------ 17. WAVE (波纹扩散)

    private fun drawWave(canvas: Canvas, bmp: Bitmap, t: Float) {
        val e = easeOutCubic(t)
        val waveR = maxDist * 1.25f * e
        val fadeAlpha = ((1f - easeInQuad(t)) * 255).toInt().coerceIn(0, 255)
        drawFullBitmap(canvas, bmp, fadeAlpha)

        // Expanding dark core behind the wave front
        fillPaint.reset()
        val darkR = (waveR - maxDist * 0.12f).coerceAtLeast(0f)
        if (darkR > 1f) {
            fillPaint.shader = RadialGradient(
                originX,
                originY,
                darkR,
                intArrayOf(Color.BLACK, Color.BLACK, Color.TRANSPARENT),
                floatArrayOf(0f, 0.78f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawCircle(originX, originY, darkR, fillPaint)
            fillPaint.shader = null
        }

        // Specular concentric ripple crests
        val crestCount = 3
        for (i in 0 until crestCount) {
            val r = waveR - i * (36f * config.particleScale)
            if (r > 2f && r < maxDist * 1.3f) {
                val a = (((1f - t) * (1f - i * 0.28f)) * 210).toInt().coerceIn(0, 255)
                strokePaint.color = Color.argb(a, 200, 230, 255)
                strokePaint.strokeWidth = (4.5f - i * 1.1f) * config.intensity
                canvas.drawCircle(originX, originY, r, strokePaint)
            }
        }
    }

    // ------------------------------------------------------------------ Math helpers

    private fun easeInQuad(x: Float): Float = x * x
    private fun easeInCubic(x: Float): Float = x * x * x
    private fun easeOutCubic(x: Float): Float = 1f - (1f - x).pow(3)
    private fun easeInOutCubic(x: Float): Float =
        if (x < 0.5f) 4f * x * x * x else 1f - (-2f * x + 2f).pow(3) / 2f

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        if (edge1 <= edge0) return if (x >= edge1) 1f else 0f
        val u = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return u * u * (3f - 2f * u)
    }

    private fun blendColor(c1: Int, c2: Int, ratio: Float): Int {
        val r = ratio.coerceIn(0f, 1f)
        val inv = 1f - r
        val red = (Color.red(c1) * inv + Color.red(c2) * r).toInt().coerceIn(0, 255)
        val green = (Color.green(c1) * inv + Color.green(c2) * r).toInt().coerceIn(0, 255)
        val blue = (Color.blue(c1) * inv + Color.blue(c2) * r).toInt().coerceIn(0, 255)
        return Color.rgb(red, green, blue)
    }
}
