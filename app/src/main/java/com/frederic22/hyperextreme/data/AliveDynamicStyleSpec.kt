package com.frederic22.hyperextreme.data

import android.content.Context
import java.io.File

/**
 * Alive 动态壁纸只读注册表（阶段 1B-1 MVP：3 大代表渲染范式各 1 款）。
 *
 * * `4`：Cosmic 星云球体（定胜青，GLES30 3D 球面噪声 + 原生三态贝塞尔曲线）
 * * `201`：Bubble 气泡流光（波子汽水，GLES30 三光源经纬球 + 100 列流光圆盘背景）
 * * `401`：Flyme 9 动态视频（浪流，1080×2340 60fps 全 I 帧 H.264 MediaCodec 硬解 + OES 纹理）
 */
internal object AliveDynamicStyleSpec {

    const val VARIANT_COSMIC_V4 = 4
    const val VARIANT_BUBBLE_V201 = 201
    const val VARIANT_VIDEO_V401 = 401

    enum class Family(
        val id: String,
        val title: String,
        val badge: String,
        val defaultVariant: Int,
    ) {
        COSMIC("cosmic", "星云流光", "星云流光", VARIANT_COSMIC_V4),
        BUBBLE("bubble", "气泡流光", "气泡流光", VARIANT_BUBBLE_V201),
        VIDEO("video", "动态视频", "动态视频", VARIANT_VIDEO_V401),
    }

    data class Entry(
        val variant: Int,
        val family: Family,
        val slug: String,
        val title: String,
        val colorLabel: String,
        val swatchColor: Long,
        val summary: String,
        val previewAsset: String,
        val supportsKeepLock: Boolean,
        val supportsContinuous: Boolean,
    )

    val families: List<Family> = Family.entries

    val entries: List<Entry> = listOf(
        Entry(
            variant = VARIANT_COSMIC_V4,
            family = Family.COSMIC,
            slug = "cosmic-v4",
            title = "星云 · 定胜青",
            colorLabel = "定胜青",
            swatchColor = 0xFF2FA89B,
            summary = "Cosmic 星云球体 · GLES30 3D 球面流光 · 三态渐进转场",
            previewAsset = "alive_dynamic/cosmic/v4.png",
            supportsKeepLock = true,
            supportsContinuous = true,
        ),
        Entry(
            variant = VARIANT_BUBBLE_V201,
            family = Family.BUBBLE,
            slug = "bubble-v201",
            title = "气泡 · 波子汽水",
            colorLabel = "波子汽水",
            swatchColor = 0xFF4C9BE8,
            summary = "Bubble 气泡流光 · 三光源悬浮球体 · 二次贝塞尔飞行轨道",
            previewAsset = "alive_dynamic/bubble/v201.png",
            supportsKeepLock = true,
            supportsContinuous = true,
        ),
        Entry(
            variant = VARIANT_VIDEO_V401,
            family = Family.VIDEO,
            slug = "video-401",
            title = "动态视频 · 浪流",
            colorLabel = "浪流",
            swatchColor = 0xFF285F9E,
            summary = "Flyme 9 动态视频 · 60fps 硬件解码 · 8 秒渐停省电 / 持续流动",
            previewAsset = "alive_dynamic/flyme-video/langliu.png",
            supportsKeepLock = false,
            supportsContinuous = true,
        ),
    )

    fun entryOf(variant: Int): Entry? = entries.firstOrNull { it.variant == variant }

    fun familyOf(variant: Int): Family? = entryOf(variant)?.family

    fun entriesOf(family: Family): List<Entry> = entries.filter { it.family == family }

    fun cardBadge(entry: Entry): String = "${entry.family.badge} · ${entry.colorLabel}"

    fun supports(variant: Int): Boolean = entryOf(variant) != null

    /** 将内置封面 PNG 懒解压到 cacheDir，供 CoverCarousel、三级浮页与 HomeCover 统一按 File 读取。 */
    fun coverFile(ctx: Context, variant: Int): File? {
        val entry = entryOf(variant) ?: return null
        val dir = File(ctx.applicationContext.cacheDir, "alive_dynamic_covers")
        val out = File(dir, "${entry.slug}.png")
        if (out.isFile && out.length() > 0L) return out
        return runCatching {
            dir.mkdirs()
            ctx.applicationContext.assets.open(entry.previewAsset).use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
            out.takeIf { it.isFile && it.length() > 0L }
        }.getOrNull()
    }
}
