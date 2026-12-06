package com.frederic22.hyperextreme.screenoff

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import com.frederic22.hyperextreme.R
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 为全部 17 种熄屏动画生成确定性的示意缩略图，以及预览页使用的标准场景底图。
 *
 * 直接复用 [ScreenOffRenderer] 在每种动画最具代表性的关键帧绘制，
 * 既零额外资源体积，又能 100% 准确反映真实动画观感。
 */
object ScreenOffThumbnails {
    private const val THUMB_W = 216
    private const val THUMB_H = 384
    private const val PREVIEW_TARGET_W = 720
    private const val PREVIEW_TARGET_H = 1560
    private const val MAX_DECODE_EDGE = 2048
    private const val MAX_DECODE_PIXELS = 4_000_000L

    private data class VersionedBitmap(
        val version: Long,
        val stamp: Long,
        val bitmap: Bitmap,
    )

    private val cacheVersion = AtomicLong(1L)
    private val cache = ConcurrentHashMap<ScreenOffEffect, VersionedBitmap>()

    @Volatile
    private var cachedBaseThumb: VersionedBitmap? = null

    @Volatile
    private var cachedBaseThumbFallback: Bitmap? = null

    @Volatile
    private var cachedDefaultPreview: Bitmap? = null

    @Volatile
    private var cachedPreviewScene: Bitmap? = null

    @Volatile
    private var cachedCustomPreview: VersionedBitmap? = null

    fun customPreviewFile(context: Context): File =
        File(context.filesDir, "screenoff/preview_bg.jpg")

    fun hasCustomPreview(context: Context): Boolean =
        customPreviewFile(context).isFile

    private fun currentBgStamp(context: Context?): Long {
        if (context == null) return 0L
        val file = customPreviewFile(context)
        return if (file.isFile) {
            file.lastModified() * 31L + file.length()
        } else {
            0L
        }
    }

    internal fun computeSafeInSampleSize(rawW: Int, rawH: Int): Int {
        if (rawW <= 0 || rawH <= 0) return 1
        var sample = 1
        while (
            (rawW / (sample * 2) >= PREVIEW_TARGET_W && rawH / (sample * 2) >= PREVIEW_TARGET_H) ||
            max(rawW, rawH) / sample > MAX_DECODE_EDGE ||
            (rawW.toLong() / sample) * (rawH.toLong() / sample) > MAX_DECODE_PIXELS
        ) {
            sample *= 2
            if (sample >= 64) break
        }
        return sample
    }

    fun getPreviewSceneBitmap(context: Context? = null): Bitmap {
        if (context != null) {
            val ver = cacheVersion.get()
            val stamp = currentBgStamp(context)
            if (stamp != 0L) {
                cachedCustomPreview?.takeIf {
                    it.version == ver && it.stamp == stamp && !it.bitmap.isRecycled
                }?.let { return it.bitmap }
                val file = customPreviewFile(context)
                if (file.isFile) {
                    val decoded = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
                    if (decoded != null && !decoded.isRecycled) {
                        if (cacheVersion.get() == ver && currentBgStamp(context) == stamp) {
                            cachedCustomPreview = VersionedBitmap(ver, stamp, decoded)
                        }
                        return decoded
                    }
                }
            }
            cachedDefaultPreview?.takeIf { !it.isRecycled }?.let { return it }
            decodeHomeSampleCenterCrop(context, 540, 1170)?.let {
                cachedDefaultPreview = it
                return it
            }
        }
        cachedPreviewScene?.takeIf { !it.isRecycled }?.let { return it }
        return createSampleSceneBitmap(540, 1170).also { cachedPreviewScene = it }
    }

    fun saveCustomPreviewBitmap(context: Context, uri: Uri): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) return@runCatching null

        val sample = computeSafeInSampleSize(rawW, rawH)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        } ?: return@runCatching null

        val cropped = try {
            centerCropBitmap(decoded, PREVIEW_TARGET_W, PREVIEW_TARGET_H)
        } finally {
            if (decoded.width != PREVIEW_TARGET_W || decoded.height != PREVIEW_TARGET_H) {
                if (!decoded.isRecycled) runCatching { decoded.recycle() }
            }
        }

        val outFile = customPreviewFile(context)
        outFile.parentFile?.mkdirs()
        val tmpOut = File(outFile.parentFile, "preview_bg.tmp")
        FileOutputStream(tmpOut).use { fos ->
            cropped.compress(Bitmap.CompressFormat.JPEG, 90, fos)
        }
        if (!tmpOut.renameTo(outFile)) {
            tmpOut.copyTo(outFile, overwrite = true)
            tmpOut.delete()
        }
        val newVer = cacheVersion.incrementAndGet()
        val newStamp = currentBgStamp(context)
        cachedCustomPreview = VersionedBitmap(newVer, newStamp, cropped)
        cachedBaseThumb = null
        cache.clear()
        clearThumbDiskCache(context)
        cropped
    }.getOrNull()

    fun clearCustomPreviewBitmap(context: Context) {
        runCatching { customPreviewFile(context).delete() }
        cacheVersion.incrementAndGet()
        cachedCustomPreview = null
        cachedBaseThumb = null
        cache.clear()
        clearThumbDiskCache(context)
    }

    /** 将 17 种特效关键帧缓存为 JPEG 文件（`cacheDir/screenoff_thumbs/`），直接复用 `CoverCarousel`。 */
    fun getOrWriteThumbFile(context: Context, effect: ScreenOffEffect): File {
        val dir = File(context.applicationContext.cacheDir, "screenoff_thumbs")
        if (!dir.isDirectory) dir.mkdirs()
        val ver = cacheVersion.get()
        val stamp = currentBgStamp(context)
        val target = File(dir, "v3_${effect.key}_$stamp.jpg")
        if (target.isFile && target.length() > 0L) return target
        val bmp = getOrRender(effect, context)
        val tmp = File(dir, "v3_${effect.key}_${stamp}_$ver.tmp")
        runCatching {
            FileOutputStream(tmp).use { fos ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 90, fos)
            }
            // 写盘前校验版本与背景时间戳仍一致，避免旧后台任务覆写新底图缓存
            if (cacheVersion.get() == ver && currentBgStamp(context) == stamp) {
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            } else {
                tmp.delete()
            }
        }
        return target
    }

    private fun clearThumbDiskCache(context: Context) {
        runCatching {
            File(context.applicationContext.cacheDir, "screenoff_thumbs").deleteRecursively()
        }
    }

    fun getOrRender(effect: ScreenOffEffect, context: Context? = null): Bitmap {
        val ver = cacheVersion.get()
        val stamp = currentBgStamp(context)
        cache[effect]?.takeIf {
            it.version == ver && it.stamp == stamp && !it.bitmap.isRecycled
        }?.let { return it.bitmap }
        val base = getBaseThumb(context, ver, stamp)
        val out = Bitmap.createBitmap(THUMB_W, THUMB_H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val cfg = ScreenOffConfig(
            enabled = true,
            effectKey = effect.key,
            durationMs = 550,
            particleScale = 1.0f,
            intensity = 1.15f,
            zone = ScreenOffZone.CENTER.index,
        )
        val renderer = ScreenOffRenderer(effect, cfg, seed = effect.ordinal * 997L + 42L)
        renderer.prepare(THUMB_W, THUMB_H, base)
        renderer.draw(canvas, signatureProgress(effect))
        if (cacheVersion.get() == ver && currentBgStamp(context) == stamp) {
            cache[effect] = VersionedBitmap(ver, stamp, out)
        }
        return out
    }

    /** 每种特效最具辨识度的示意帧进度。 */
    fun signatureProgress(effect: ScreenOffEffect): Float = when (effect) {
        ScreenOffEffect.CRACK -> 0.56f
        ScreenOffEffect.PIXEL -> 0.46f
        ScreenOffEffect.SLICE -> 0.42f
        ScreenOffEffect.CRT -> 0.56f
        ScreenOffEffect.ASH -> 0.46f
        ScreenOffEffect.SAND -> 0.44f
        ScreenOffEffect.MELT -> 0.44f
        ScreenOffEffect.THANOS -> 0.48f
        ScreenOffEffect.FLICKER -> 0.40f
        ScreenOffEffect.FLIP -> 0.46f
        ScreenOffEffect.GLITCH -> 0.46f
        ScreenOffEffect.INK -> 0.48f
        ScreenOffEffect.PEEL -> 0.48f
        ScreenOffEffect.SWIRL -> 0.44f
        ScreenOffEffect.TILES -> 0.46f
        ScreenOffEffect.VORTEX -> 0.48f
        ScreenOffEffect.WAVE -> 0.48f
    }

    private fun getBaseThumb(context: Context? = null, ver: Long = cacheVersion.get(), stamp: Long = currentBgStamp(context)): Bitmap {
        if (context != null) {
            cachedBaseThumb?.takeIf {
                it.version == ver && it.stamp == stamp && !it.bitmap.isRecycled
            }?.let { return it.bitmap }
            val base = if (stamp != 0L && hasCustomPreview(context)) {
                centerCropBitmap(getPreviewSceneBitmap(context), THUMB_W, THUMB_H)
            } else {
                decodeHomeSampleCenterCrop(context, THUMB_W, THUMB_H)
                    ?: createSampleSceneBitmap(THUMB_W, THUMB_H)
            }
            if (cacheVersion.get() == ver && currentBgStamp(context) == stamp) {
                cachedBaseThumb = VersionedBitmap(ver, stamp, base)
            }
            return base
        }
        cachedBaseThumbFallback?.takeIf { !it.isRecycled }?.let { return it }
        return createSampleSceneBitmap(THUMB_W, THUMB_H).also { cachedBaseThumbFallback = it }
    }

    private fun decodeHomeSampleCenterCrop(context: Context, targetW: Int, targetH: Int): Bitmap? = runCatching {
        val res = context.applicationContext?.resources ?: context.resources
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeResource(res, R.drawable.home_sample, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) return@runCatching null

        var sample = 1
        while (rawW / (sample * 2) >= targetW && rawH / (sample * 2) >= targetH) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeResource(res, R.drawable.home_sample, opts)
            ?: return@runCatching null
        val cropped = centerCropBitmap(decoded, targetW, targetH)
        if (cropped !== decoded && !decoded.isRecycled) decoded.recycle()
        cropped
    }.getOrNull()

    private fun centerCropBitmap(src: Bitmap, targetW: Int, targetH: Int): Bitmap {
        if (src.width == targetW && src.height == targetH) return src
        val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val scale = max(targetW.toFloat() / src.width.toFloat(), targetH.toFloat() / src.height.toFloat())
        val cropW = (targetW / scale).roundToInt().coerceIn(1, src.width)
        val cropH = (targetH / scale).roundToInt().coerceIn(1, src.height)
        val left = ((src.width - cropW) / 2).coerceAtLeast(0)
        val top = ((src.height - cropH) / 2).coerceAtLeast(0)
        val srcRect = Rect(left, top, (left + cropW).coerceAtMost(src.width), (top + cropH).coerceAtMost(src.height))
        val dstRect = Rect(0, 0, targetW, targetH)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(src, srcRect, dstRect, paint)
        return out
    }

    /**
     * 绘制高对比度、层次丰富的锁屏壁纸示意底图（暮光渐变 + 光晕 + 山峦剪影 + 时钟 + 底部胶囊），
     * 供 17 张示意图和实时预览界面共用。
     */
    fun createSampleSceneBitmap(width: Int, height: Int): Bitmap {
        val w = width.coerceAtLeast(64)
        val h = height.coerceAtLeast(64)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val wf = w.toFloat()
        val hf = h.toFloat()
        val p = Paint(Paint.ANTI_ALIAS_FLAG)

        // 1. Rich twilight sky gradient
        p.shader = LinearGradient(
            0f,
            0f,
            wf * 0.4f,
            hf,
            intArrayOf(
                Color.rgb(20, 29, 68),
                Color.rgb(58, 49, 134),
                Color.rgb(122, 74, 168),
                Color.rgb(232, 132, 118),
            ),
            floatArrayOf(0f, 0.36f, 0.70f, 1f),
            Shader.TileMode.CLAMP,
        )
        c.drawRect(0f, 0f, wf, hf, p)

        // 2. Soft celestial glow orb
        val orbX = wf * 0.68f
        val orbY = hf * 0.34f
        val orbR = wf * 0.42f
        p.shader = RadialGradient(
            orbX,
            orbY,
            orbR,
            intArrayOf(
                Color.argb(235, 255, 224, 186),
                Color.argb(120, 248, 162, 138),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP,
        )
        c.drawCircle(orbX, orbY, orbR, p)
        p.shader = null

        // 3. Layered mountain silhouettes
        val backHill = Path().apply {
            moveTo(0f, hf * 0.66f)
            cubicTo(wf * 0.28f, hf * 0.56f, wf * 0.52f, hf * 0.68f, wf, hf * 0.58f)
            lineTo(wf, hf)
            lineTo(0f, hf)
            close()
        }
        p.color = Color.argb(215, 36, 32, 78)
        c.drawPath(backHill, p)

        val frontHill = Path().apply {
            moveTo(0f, hf * 0.74f)
            cubicTo(wf * 0.32f, hf * 0.80f, wf * 0.68f, hf * 0.67f, wf, hf * 0.76f)
            lineTo(wf, hf)
            lineTo(0f, hf)
            close()
        }
        p.color = Color.rgb(22, 22, 46)
        c.drawPath(frontHill, p)

        // 4. Stylized lockscreen clock
        p.color = Color.argb(235, 255, 255, 255)
        p.textAlign = Paint.Align.CENTER
        p.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        p.textSize = wf * 0.24f
        c.drawText("09:41", wf * 0.5f, hf * 0.24f, p)

        p.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        p.color = Color.argb(185, 235, 240, 255)
        p.textSize = wf * 0.068f
        c.drawText("11月22日 星期日", wf * 0.5f, hf * 0.295f, p)

        // 5. Frosted notification / dock bar for clear geometric reference
        p.color = Color.argb(56, 255, 255, 255)
        val card = RectF(wf * 0.12f, hf * 0.81f, wf * 0.88f, hf * 0.90f)
        c.drawRoundRect(card, wf * 0.07f, wf * 0.07f, p)

        p.color = Color.argb(120, 255, 255, 255)
        val pill = RectF(wf * 0.34f, hf * 0.955f, wf * 0.66f, hf * 0.968f)
        c.drawRoundRect(pill, wf * 0.02f, wf * 0.02f, p)

        return bmp
    }
}
