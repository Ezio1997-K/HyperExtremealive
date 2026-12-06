package com.frederic22.hyperextreme.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.GLES30
import android.util.LruCache
import android.util.Size
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.frederic22.hyperextreme.data.AliveDynamicStyleSpec
import com.frederic22.hyperextreme.data.MaskPrefs
import com.frederic22.hyperextreme.hook.alivedynamic.AliveDynamicScene
import com.frederic22.hyperextreme.hook.alivedynamic.GradientScene
import com.frederic22.hyperextreme.hook.infinity.InfinityGeometryMotion
import com.frederic22.hyperextreme.hook.infinity.InfinityGlScene
import com.frederic22.hyperextreme.hook.infinity.InfinityMotion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class TriStateBitmaps(
    val aod: Bitmap?,
    val lock: Bitmap?,
    val desk: Bitmap?,
)

/**
 * 轻量离屏 EGL Pbuffer 三态（AOD / 锁屏 / 桌面）缩略图生成器 + [LruCache] 内存缓存。
 *
 * * 固定 `240×534` 低分辨率离屏单帧渲染，每轮渲染结束后立刻销毁场景与 EGL 上下文（零常驻 GPU 资源）；
 * * FlymeVideo 基于内置缩略图直接合成 AOD 压暗 / 锁屏 / 桌面三态，秒出图零黑屏；
 * * 串行加锁保护离屏 EGL 上下文，避免多线程并发抢占驱动。
 */
internal object TriStatePreviewRenderer {

    private const val PREVIEW_W = 240
    private const val PREVIEW_H = 534
    private const val HOME_COVER_W = 1080
    private const val HOME_COVER_H = 2400
    private const val HOME_COVER_DIR = "infinity_home_covers"
    private const val HOME_COVER_JPEG_QUALITY = 92

    private val mutex = Mutex()

    // 缓存最近 16 组三态缩略图（不主动 recycle，避免 Compose Crossfade 持有引用抛异常）
    private val cache = LruCache<String, TriStateBitmaps>(16)

    fun cachedInfinity(
        variant: Int,
        dark: Boolean,
        starCount: Int = MaskPrefs.INFINITY_STAR_DEFAULT,
        s8Enhanced: Boolean = true,
    ): TriStateBitmaps? =
        cache.get(infinityKey(variant, dark, starCount, s8Enhanced))

    fun cachedAliveDynamic(variant: Int, dark: Boolean, keepLock: Boolean): TriStateBitmaps? =
        cache.get(adynKey(variant, dark, keepLock))

    suspend fun renderInfinity(
        ctx: Context,
        variant: Int,
        dark: Boolean,
        starCount: Int = MaskPrefs.INFINITY_STAR_DEFAULT,
        s8Enhanced: Boolean = true,
    ): TriStateBitmaps {
        val normStars = MaskPrefs.normalizeInfinityStarCount(starCount)
        val key = infinityKey(variant, dark, normStars, s8Enhanced)
        cache.get(key)?.let { return it }
        val result = mutex.withLock {
            currentCoroutineContext().ensureActive()
            cache.get(key)?.let { return@withLock it }
            try {
                renderInPbuffer(PREVIEW_W, PREVIEW_H) {
                    val scene = InfinityGlScene.create(ctx.applicationContext.assets, variant, PREVIEW_W, PREVIEW_H)
                    try {
                        val motion = if (variant >= 811) {
                            InfinityGeometryMotion(variant, 0)
                        } else {
                            InfinityMotion(variant, 0)
                        }

                        currentCoroutineContext().ensureActive()
                        motion.change(0, animate = false)
                        motion.advance(1_000_000_000L)
                        scene.render(motion, dark, normStars, s8Enhanced)
                        val aod = readPixelsBitmap(PREVIEW_W, PREVIEW_H)

                        currentCoroutineContext().ensureActive()
                        motion.change(1, animate = false)
                        motion.advance(2_000_000_000L)
                        scene.render(motion, dark, normStars, s8Enhanced)
                        val lockBmp = readPixelsBitmap(PREVIEW_W, PREVIEW_H)

                        currentCoroutineContext().ensureActive()
                        motion.change(2, animate = false)
                        motion.advance(3_000_000_000L)
                        scene.render(motion, dark, normStars, s8Enhanced)
                        val deskBmp = readPixelsBitmap(PREVIEW_W, PREVIEW_H)

                        TriStateBitmaps(aod = aod, lock = lockBmp, desk = deskBmp)
                    } finally {
                        runCatching { scene.close() }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                TriStateBitmaps(null, null, null)
            }
        }
        if (result.lock != null) cache.put(key, result)
        return result
    }

    /**
     * 按需生成主页用高清 Infinity 封面（`1080×2400` 锁屏态单帧离屏 Pbuffer 渲染，+0 KB 资源增量）：
     * - 优先命中磁盘缓存 `cacheDir/infinity_home_covers/<key>.jpg`；
     * - 首次未命中时在调用方 IO 线程持 [mutex] 渲染 1 帧并原子落盘，结束后立即销毁 EGL 上下文与临时 Bitmap；
     * - 任意异常安全返回 `null`，由调用方回退内置缩略图 `coverFile`。
     */
    suspend fun getOrRenderInfinityHomeCover(
        ctx: Context,
        variant: Int,
        dark: Boolean,
        starCount: Int = MaskPrefs.INFINITY_STAR_DEFAULT,
        s8Enhanced: Boolean = true,
    ): File? {
        val app = ctx.applicationContext ?: ctx
        val normStars = MaskPrefs.normalizeInfinityStarCount(starCount)
        val dir = File(app.cacheDir, HOME_COVER_DIR)
        val out = File(dir, infinityHomeCoverFileName(variant, dark, normStars, s8Enhanced))
        if (out.isFile && out.length() > 0L) return out

        return mutex.withLock {
            currentCoroutineContext().ensureActive()
            if (out.isFile && out.length() > 0L) return@withLock out
            var bmp: Bitmap? = null
            val tmp = File(dir, "${out.name}.tmp")
            try {
                dir.mkdirs()
                bmp = renderInPbuffer(HOME_COVER_W, HOME_COVER_H) {
                    val scene = InfinityGlScene.create(app.assets, variant, HOME_COVER_W, HOME_COVER_H)
                    try {
                        val motion = if (variant >= 811) {
                            InfinityGeometryMotion(variant, 1)
                        } else {
                            InfinityMotion(variant, 1)
                        }
                        currentCoroutineContext().ensureActive()
                        motion.change(1, animate = false)
                        motion.advance(2_000_000_000L)
                        scene.render(motion, dark, normStars, s8Enhanced)
                        readPixelsBitmap(HOME_COVER_W, HOME_COVER_H)
                    } finally {
                        runCatching { scene.close() }
                    }
                }
                val encodedOk = FileOutputStream(tmp).use { fos ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, HOME_COVER_JPEG_QUALITY, fos)
                }
                if (encodedOk && tmp.isFile && tmp.length() > 0L) {
                    if (out.exists()) out.delete()
                    if (tmp.renameTo(out)) out else tmp.takeIf { it.isFile && it.length() > 0L }
                } else {
                    runCatching { tmp.delete() }
                    null
                }
            } catch (e: CancellationException) {
                runCatching { tmp.delete() }
                throw e
            } catch (_: Throwable) {
                runCatching { tmp.delete() }
                null
            } finally {
                bmp?.let { if (!it.isRecycled) runCatching { it.recycle() } }
            }
        }
    }

    internal fun infinityHomeCoverFileName(
        variant: Int,
        dark: Boolean,
        starCount: Int,
        s8Enhanced: Boolean,
    ): String {
        val d = if (dark) 1 else 0
        return if (variant < 807) {
            val normStars = MaskPrefs.normalizeInfinityStarCount(starCount)
            val e = if (s8Enhanced) 1 else 0
            "v${variant}_d${d}_s${normStars}_e${e}.jpg"
        } else {
            "v${variant}_d${d}.jpg"
        }
    }

    suspend fun renderAliveDynamic(
        ctx: Context,
        variant: Int,
        dark: Boolean,
        keepLock: Boolean,
    ): TriStateBitmaps {
        val key = adynKey(variant, dark, keepLock)
        cache.get(key)?.let { return it }
        val result = mutex.withLock {
            currentCoroutineContext().ensureActive()
            cache.get(key)?.let { return@withLock it }
            val entry = AliveDynamicStyleSpec.entryOf(variant)
            if (entry?.family == AliveDynamicStyleSpec.Family.VIDEO) {
                return@withLock synthesizeVideoTriState(ctx, entry.previewAsset, dark)
            }
            try {
                renderInPbuffer(PREVIEW_W, PREVIEW_H) {
                    val scene = AliveDynamicScene.create(
                        assets = ctx.applicationContext.assets,
                        variant = variant,
                        dark = dark,
                        keepLock = keepLock,
                        continuous = true,
                        width = PREVIEW_W,
                        height = PREVIEW_H,
                        initialScene = 0,
                    )
                    try {
                        val gradScene = scene as? GradientScene
                        val isStereo = variant in 501..599

                        // 0: AOD
                        currentCoroutineContext().ensureActive()
                        scene.change(0, animate = false)
                        if (gradScene != null) gradScene.seekPreviewSeconds(0f)
                        else scene.advance(1_000_000_000L, continuous = false)
                        scene.render()
                        var aod = readPixelsBitmap(PREVIEW_W, PREVIEW_H)
                        if (gradScene != null || isStereo) {
                            aod = applyDim(aod, 0.55f)
                        }

                        // 1: 锁屏
                        currentCoroutineContext().ensureActive()
                        scene.change(1, animate = false)
                        if (gradScene != null) gradScene.seekPreviewSeconds(6f)
                        else scene.advance(2_000_000_000L, continuous = false)
                        scene.render()
                        val lockBmp = readPixelsBitmap(PREVIEW_W, PREVIEW_H)

                        // 2: 桌面
                        currentCoroutineContext().ensureActive()
                        scene.change(2, animate = false)
                        if (gradScene != null) gradScene.seekPreviewSeconds(14f)
                        else scene.advance(3_000_000_000L, continuous = false)
                        scene.render()
                        val deskBmp = readPixelsBitmap(PREVIEW_W, PREVIEW_H)

                        TriStateBitmaps(aod = aod, lock = lockBmp, desk = deskBmp)
                    } finally {
                        runCatching { scene.close() }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                TriStateBitmaps(null, null, null)
            }
        }
        if (result.lock != null) cache.put(key, result)
        return result
    }

    private fun synthesizeVideoTriState(ctx: Context, assetPath: String, dark: Boolean): TriStateBitmaps {
        val raw = runCatching {
            ctx.applicationContext.assets.open(assetPath).use { input ->
                val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                BitmapFactory.decodeStream(input, null, opts)
            }
        }.getOrNull() ?: return TriStateBitmaps(null, null, null)
        return try {
            val darkGain = if (dark) 0.72f else 1f
            val aod = renderCropped(raw, PREVIEW_W, PREVIEW_H, zoom = 1f, brightness = 0.44f * darkGain)
            val lock = renderCropped(raw, PREVIEW_W, PREVIEW_H, zoom = 1f, brightness = 1f * darkGain)
            val desk = renderCropped(raw, PREVIEW_W, PREVIEW_H, zoom = 1.07f, brightness = 1.03f * darkGain)
            TriStateBitmaps(aod = aod, lock = lock, desk = desk)
        } finally {
            raw.recycle()
        }
    }

    private fun renderCropped(src: Bitmap, w: Int, h: Int, zoom: Float, brightness: Float): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val srcAspect = src.width / src.height.toFloat()
        val dstAspect = w / h.toFloat()
        var cropW = src.width.toFloat()
        var cropH = src.height.toFloat()
        if (srcAspect > dstAspect) {
            cropW = src.height * dstAspect
        } else {
            cropH = src.width / dstAspect
        }
        cropW /= zoom
        cropH /= zoom
        val cx = src.width * 0.5f
        val cy = src.height * 0.5f
        val srcRect = Rect(
            (cx - cropW * 0.5f).toInt().coerceIn(0, src.width),
            (cy - cropH * 0.5f).toInt().coerceIn(0, src.height),
            (cx + cropW * 0.5f).toInt().coerceIn(1, src.width),
            (cy + cropH * 0.5f).toInt().coerceIn(1, src.height),
        )
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        if (brightness < 0.999f || brightness > 1.001f) {
            val cm = ColorMatrix().apply { setScale(brightness, brightness, brightness, 1f) }
            paint.colorFilter = ColorMatrixColorFilter(cm)
        }
        canvas.drawBitmap(src, srcRect, Rect(0, 0, w, h), paint)
        return out
    }

    private fun applyDim(src: Bitmap, factor: Float): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            val cm = ColorMatrix().apply { setScale(factor, factor, factor, 1f) }
            colorFilter = ColorMatrixColorFilter(cm)
        }
        canvas.drawBitmap(src, 0f, 0f, paint)
        src.recycle()
        return out
    }

    private inline fun <T> renderInPbuffer(width: Int, height: Int, block: () -> T): T {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != null && display != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
        val ver = IntArray(2)
        check(EGL14.eglInitialize(display, ver, 0, ver, 1)) { "eglInitialize failed" }

        var surface = EGL14.EGL_NO_SURFACE
        var context = EGL14.EGL_NO_CONTEXT
        try {
            val cfgAttr = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_DEPTH_SIZE, 16,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            check(EGL14.eglChooseConfig(display, cfgAttr, 0, configs, 0, 1, num, 0) && num[0] > 0) {
                "eglChooseConfig(Pbuffer ES3) failed"
            }
            val cfg = configs[0]!!
            surface = EGL14.eglCreatePbufferSurface(
                display,
                cfg,
                intArrayOf(EGL14.EGL_WIDTH, width, EGL14.EGL_HEIGHT, height, EGL14.EGL_NONE),
                0,
            )
            check(surface != null && surface != EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface failed" }
            context = EGL14.eglCreateContext(
                display,
                cfg,
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE),
                0,
            )
            check(context != null && context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext(ES3) failed" }
            check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent failed" }
            return block()
        } finally {
            runCatching {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            }
            if (surface != null && surface != EGL14.EGL_NO_SURFACE) {
                runCatching { EGL14.eglDestroySurface(display, surface) }
            }
            if (context != null && context != EGL14.EGL_NO_CONTEXT) {
                runCatching { EGL14.eglDestroyContext(display, context) }
            }
            runCatching { EGL14.eglTerminate(display) }
        }
    }

    private fun readPixelsBitmap(width: Int, height: Int): Bitmap {
        val rowStride = width * 4
        val raw = ByteBuffer.allocateDirect(rowStride * height).order(ByteOrder.nativeOrder())
        GLES30.glFinish()
        GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, raw)

        // OpenGL 原点在左下，逐行翻转并组装为 ARGB_8888（仅分配单行缓冲区，避免高分辨率双倍拷贝）
        val rowBuf = ByteArray(rowStride)
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            raw.position((height - 1 - y) * rowStride)
            raw.get(rowBuf)
            val dstRow = y * width
            for (x in 0 until width) {
                val p = x * 4
                val r = rowBuf[p].toInt() and 0xFF
                val g = rowBuf[p + 1].toInt() and 0xFF
                val b = rowBuf[p + 2].toInt() and 0xFF
                pixels[dstRow + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun infinityKey(
        variant: Int,
        dark: Boolean,
        starCount: Int,
        s8Enhanced: Boolean,
    ): String =
        if (variant < 807) {
            "inf:$variant:$dark:${MaskPrefs.normalizeInfinityStarCount(starCount)}:$s8Enhanced"
        } else {
            "inf:$variant:$dark"
        }

    private fun adynKey(variant: Int, dark: Boolean, keepLock: Boolean): String =
        "adyn:$variant:$dark:$keepLock"
}

// ───────────────────────────── 与上游 AliveGroupSheet 1:1 对齐的三态卡 + 纯净开关行 ─────────────────────────────

private const val TRI_SLOT_SCALE = 0.8f
private val TRI_SLOT_GAP = 12.dp

/**
 * 顶部「AOD / 锁屏 / 桌面」三张等大横向预览卡片（100% 复用上游 [AliveGroupSheet] 尺寸、圆角、间距与底部标签，无删除角标）。
 */
@Composable
internal fun TriStatePreviewRow(
    bitmaps: TriStateBitmaps?,
    fallback: Bitmap?,
    screen: Size,
    scrollState: ScrollState,
) {
    val density = LocalDensity.current
    val slotW: Dp = with(density) { (screen.width * CARD_WIDTH_RATIO * TRI_SLOT_SCALE).toDp() }
    val slotH: Dp = with(density) { (slotW.value * screen.height / screen.width).dp }
    val slotRadiusPx = rememberCardRadiusPx(
        with(density) { slotW.toPx() },
        screen.width.toFloat(),
    )
    val slotRadius: Dp = with(density) { slotRadiusPx.toDp() }
    val surface = rememberGlassCardSurface()

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(scrollState),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(TRI_SLOT_GAP),
        ) {
            TriStateSlotCard(
                title = "AOD",
                bitmap = bitmaps?.aod ?: fallback,
                width = slotW,
                height = slotH,
                radius = slotRadius,
                surface = surface,
            )
            TriStateSlotCard(
                title = "锁屏",
                bitmap = bitmaps?.lock ?: fallback,
                width = slotW,
                height = slotH,
                radius = slotRadius,
                surface = surface,
            )
            TriStateSlotCard(
                title = "桌面",
                bitmap = bitmaps?.desk ?: fallback,
                width = slotW,
                height = slotH,
                radius = slotRadius,
                surface = surface,
            )
        }
    }
}

@Composable
private fun TriStateSlotCard(
    title: String,
    bitmap: Bitmap?,
    width: Dp,
    height: Dp,
    radius: Dp,
    surface: androidx.compose.ui.graphics.Color,
) {
    Column(
        modifier = Modifier.width(width),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(width, height)
                .squircleClip(radius)
                .background(surface)
                .then(
                    if (bitmap != null) {
                        Modifier.squircleStroke({ CARD_STROKE_WIDTH }, { CARD_STROKE }, radius)
                    } else {
                        Modifier
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Crossfade(
                targetState = bitmap,
                animationSpec = tween(COVER_FADE_MS),
                label = "triSlot_$title",
            ) { bmp ->
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.size(width, height),
                    )
                } else {
                    Box(Modifier.size(width, height))
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = title,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** 对齐上游 [AliveGroupSheet] 的纯净单行开关（无灰色副标题小字）。 */
@Composable
internal fun CleanSheetSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MiuixTheme.textStyles.headline1,
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}
