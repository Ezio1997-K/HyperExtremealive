package com.frederic22.hyperextreme.vivo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.util.Log
import com.frederic22.hyperextreme.aicr.AicrVision
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 复用上游系统澎湃 AI（[AicrVision] / `com.xiaomi.aicr`）为闪卡与液态壁纸提供主体识别与蒙版生成，
 * 不引入本地 `u2netp.onnx`。
 */
internal object VivoSubjectSegmenter {

    private const val TAG = "VivoSubjectSegmenter"

    data class SegmentOutput(
        val fileName: String,
        val maskBitmap: Bitmap,
        val summary: String,
    )

    /**
     * 对指定预设的当前图片执行 `AicrVision` 主体抠图并落盘为 `subject_*.png`。
     * 调用方使用完毕后需按需回收 [SegmentOutput.maskBitmap]（或在不需要位图时调用 [segmentAndSave]）。
     */
    fun segmentToBitmap(ctx: Context, sourcePhoto: File): Result<Pair<Bitmap, String>> = runCatching {
        check(sourcePhoto.isFile && sourcePhoto.length() > 0L) { "源壁纸文件不存在" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(sourcePhoto.absolutePath, bounds)
        val targetW = bounds.outWidth.coerceAtLeast(1)
        val targetH = bounds.outHeight.coerceAtLeast(1)

        val res = AicrVision.segmentFile(ctx.applicationContext, sourcePhoto)
        if (!res.ok) {
            val detail = res.detail.ifBlank { "状态码 ${res.status}" }
            Log.e(TAG, "AicrVision 主体识别失败：$detail")
            error("系统 AI 识别失败：$detail")
        }
        val raw = res.mask ?: res.bitmap
            ?: error("系统 AI 未返回主体蒙版")
        val normalized = try {
            VivoMaskGeometry.normalizeTexture(raw, targetW, targetH)
        } finally {
            if (res.bitmap != null && !res.bitmap.isRecycled) res.bitmap.recycle()
            if (res.mask != null && res.mask !== res.bitmap && !res.mask.isRecycled) res.mask.recycle()
        }
        val ch = res.channel.ifBlank { "AICR" }
        val summary = "系统 AI 识别完成（$ch · ${res.elapsedMs}ms）"
        Log.i(TAG, "$summary ${targetW}x$targetH")
        normalized to summary
    }

    /** 一步执行 AI 抠图并落盘到预设目录（或草稿目录），返回 `(savedFileName, summary)`。 */
    fun segmentAndSave(
        ctx: Context,
        family: Int,
        presetId: String,
        sourcePhoto: File,
        toDraft: Boolean = false,
    ): Result<Pair<String, String>> {
        val seg = segmentToBitmap(ctx, sourcePhoto)
        val pair = seg.getOrElse { return Result.failure(it) }
        val maskBmp = pair.first
        return try {
            val saved = VivoPresetStore.saveMaskBitmap(
                ctx = ctx,
                family = family,
                presetId = presetId,
                isPaint = false,
                bitmap = maskBmp,
                toDraft = toDraft,
            ) ?: error("保存主体蒙版失败")
            Result.success(saved to pair.second)
        } catch (t: Throwable) {
            Log.e(TAG, "保存主体蒙版异常", t)
            Result.failure(t)
        } finally {
            if (!maskBmp.isRecycled) maskBmp.recycle()
        }
    }

    /**
     * 复用系统澎湃 AI（[AicrVision]）生成液态壁纸锁屏景深 RGBA 前景主体抠像并原子落盘为 `depth_subject_*.png`。
     *
     * - 优先保留 `AicrVision` 原生返回的带透明通道 RGBA 主体（`res.bitmap`），保证边缘抗锯齿质量；
     * - 若仅返回灰度遮罩（`res.mask`），则按原图与遮罩亮度合成为 RGBA 透明背景前景图；
     * - 输出尺寸与原图同比例对齐（最长边不超过 2560px），保证与 `VivoPhotoViewport` 取景 1:1 对齐。
     */
    fun segmentDepthCutoutAndSave(
        ctx: Context,
        presetId: String,
        sourcePhoto: File,
        toDraft: Boolean = false,
    ): Result<Pair<String, String>> = runCatching {
        check(sourcePhoto.isFile && sourcePhoto.length() > 0L) { "源壁纸文件不存在" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(sourcePhoto.absolutePath, bounds)
        val srcW = bounds.outWidth.coerceAtLeast(1)
        val srcH = bounds.outHeight.coerceAtLeast(1)
        val maxSide = max(srcW, srcH)
        val scale = if (maxSide > 2560) 2560f / maxSide.toFloat() else 1f
        val dstW = (srcW * scale).roundToInt().coerceAtLeast(1)
        val dstH = (srcH * scale).roundToInt().coerceAtLeast(1)

        val res = AicrVision.segmentFile(ctx.applicationContext, sourcePhoto)
        if (!res.ok) {
            val detail = res.detail.ifBlank { "状态码 ${res.status}" }
            Log.e(TAG, "AicrVision 锁屏景深计算失败：$detail")
            error("锁屏景深计算失败：$detail")
        }

        val cutout: Bitmap = try {
            val rgba = res.bitmap
            val mask = res.mask
            when {
                rgba != null && !rgba.isRecycled && hasTransparency(rgba) -> {
                    if (rgba.width == dstW && rgba.height == dstH && rgba.config == Bitmap.Config.ARGB_8888) {
                        rgba.copy(Bitmap.Config.ARGB_8888, false)
                    } else {
                        val out = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
                        val c = Canvas(out)
                        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                        c.drawBitmap(rgba, null, Rect(0, 0, dstW, dstH), p)
                        out
                    }
                }
                mask != null && !mask.isRecycled -> {
                    composeRgbaCutoutFromMask(sourcePhoto, mask, dstW, dstH)
                }
                rgba != null && !rgba.isRecycled -> {
                    composeRgbaCutoutFromMask(sourcePhoto, rgba, dstW, dstH)
                }
                else -> error("系统 AI 未返回主体前景图")
            }
        } finally {
            if (res.bitmap != null && !res.bitmap.isRecycled) res.bitmap.recycle()
            if (res.mask != null && res.mask !== res.bitmap && !res.mask.isRecycled) res.mask.recycle()
        }

        try {
            val saved = VivoPresetStore.saveDepthSubjectBitmap(ctx, presetId, cutout, toDraft = toDraft)
                ?: error("保存锁屏景深主体图失败")
            val ch = res.channel.ifBlank { "AICR" }
            val summary = "锁屏景深计算完成（$ch · ${res.elapsedMs}ms）"
            Log.i(TAG, "$summary ${dstW}x$dstH -> $saved")
            saved to summary
        } finally {
            if (!cutout.isRecycled) cutout.recycle()
        }
    }

    private fun hasTransparency(bmp: Bitmap): Boolean {
        if (!bmp.hasAlpha()) return false
        val w = bmp.width.coerceAtLeast(1)
        val h = bmp.height.coerceAtLeast(1)
        val stepX = (w / 16).coerceAtLeast(1)
        val stepY = (h / 16).coerceAtLeast(1)
        var transparent = 0
        var opaque = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val a = Color.alpha(bmp.getPixel(x, y))
                if (a < 20) transparent++ else if (a > 235) opaque++
                x += stepX
            }
            y += stepY
        }
        return transparent > 0 && opaque > 0
    }

    private fun composeRgbaCutoutFromMask(
        sourcePhoto: File,
        maskRaw: Bitmap,
        dstW: Int,
        dstH: Int,
    ): Bitmap {
        val sample = (max(sourcePhoto.length().toInt(), 1)).let {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(sourcePhoto.absolutePath, opts)
            var s = 1
            while (opts.outWidth / (s * 2) >= dstW && opts.outHeight / (s * 2) >= dstH) s *= 2
            s
        }
        val photo = BitmapFactory.decodeFile(
            sourcePhoto.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            },
        ) ?: error("无法解码源图片")
        val scaledMask = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
        val out = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
        try {
            val mc = Canvas(scaledMask)
            mc.drawBitmap(maskRaw, null, Rect(0, 0, dstW, dstH), Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            val alphaPixels = IntArray(dstW * dstH)
            scaledMask.getPixels(alphaPixels, 0, dstW, 0, 0, dstW, dstH)
            for (i in alphaPixels.indices) {
                val px = alphaPixels[i]
                val a = Color.alpha(px)
                val lum = (Color.red(px) * 77 + Color.green(px) * 150 + Color.blue(px) * 29) shr 8
                val eff = if (a < 250) a else lum
                alphaPixels[i] = (eff shl 24) or 0x00FFFFFF
            }
            scaledMask.setPixels(alphaPixels, 0, dstW, 0, 0, dstW, dstH)

            val oc = Canvas(out)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            oc.drawBitmap(photo, null, Rect(0, 0, dstW, dstH), paint)
            paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            oc.drawBitmap(scaledMask, 0f, 0f, paint)
            return out
        } catch (t: Throwable) {
            if (!out.isRecycled) out.recycle()
            throw t
        } finally {
            if (!photo.isRecycled) photo.recycle()
            if (!scaledMask.isRecycled) scaledMask.recycle()
        }
    }
}
