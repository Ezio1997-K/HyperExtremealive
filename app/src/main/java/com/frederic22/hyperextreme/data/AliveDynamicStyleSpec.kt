package com.frederic22.hyperextreme.data

import android.content.Context
import java.io.File

/**
 * Alive 动态壁纸只读注册表（全量 5 大系列 36 款）：
 *
 * * `COSMIC`（22 款）：Cosmic 1–19（17 款）+ Phoenix 101–105（5 款）
 * * `BUBBLE`（5 款）：Bubble 201–205
 * * `GRADIENT`（3 款）：Gradient 301–303（大漠 / 极光 / 远海）
 * * `VIDEO`（3 款）：FlymeVideo 401–403（浪流 / 深潜 / 涟漪）
 * * `STEREO`（3 款）：Stereo 501–503（山境 / 丘壑 / 层峦）
 */
internal object AliveDynamicStyleSpec {

    const val VARIANT_COSMIC_V4 = 4
    const val VARIANT_BUBBLE_V201 = 201
    const val VARIANT_GRADIENT_301 = 301
    const val VARIANT_VIDEO_V401 = 401
    const val VARIANT_STEREO_501 = 501

    enum class Family(
        val id: String,
        val title: String,
        val badge: String,
        val defaultVariant: Int,
    ) {
        COSMIC("cosmic", "星云流光", "星云流光", VARIANT_COSMIC_V4),
        BUBBLE("bubble", "气泡流光", "气泡流光", VARIANT_BUBBLE_V201),
        GRADIENT("gradient", "流彩渐变", "流彩渐变", VARIANT_GRADIENT_301),
        VIDEO("video", "动态视频", "动态视频", VARIANT_VIDEO_V401),
        STEREO("stereo", "3D 立体", "3D 立体", VARIANT_STEREO_501),
    }

    data class Entry(
        val variant: Int,
        val family: Family,
        val slug: String,
        val title: String,
        val colorLabel: String,
        val swatchColor: Long,
        val previewAsset: String,
        val supportsKeepLock: Boolean,
        val supportsContinuous: Boolean,
    )

    val families: List<Family> = Family.entries

    val entries: List<Entry> = listOf(
        // ── 1. Cosmic & Phoenix（22 款）──
        cosmic(4, "定胜青", 0xFF2FA89B),
        cosmic(1, "星云绿", 0xFF39A96B),
        cosmic(3, "朝阳金", 0xFFD9A23E),
        cosmic(6, "悦动黄", 0xFFE6C23A),
        cosmic(7, "热爱粉", 0xFFE6789A),
        cosmic(8, "曙光银", 0xFFB8C4D4),
        cosmic(9, "太空银", 0xFF9EAAB8),
        cosmic(10, "先锋灰", 0xFF7B8591),
        cosmic(11, "星纪摩卡", 0xFF8C6B53),
        cosmic(12, "星辰黑", 0xFF3A414C),
        cosmic(13, "破晓灰", 0xFF8E96A0),
        cosmic(14, "晨曦紫", 0xFF8F74C9),
        cosmic(15, "星曜白", 0xFFDADEE5),
        cosmic(16, "园蓝", 0xFF4788D6),
        cosmic(17, "梅洛", 0xFF9E3B59),
        cosmic(18, "金杏", 0xFFE3A05B),
        cosmic(19, "青提", 0xFF7CC46B),
        phoenix(101, "热爱", 0xFFE85D75),
        phoenix(102, "无界", 0xFF3A82F6),
        phoenix(103, "未来", 0xFF6B5CE7),
        phoenix(104, "星际", 0xFF2A9D8F),
        phoenix(105, "星辰", 0xFF4B6285),

        // ── 2. Bubble 气泡流光（5 款）──
        bubble(201, "波子汽水", 0xFF4C9BE8),
        bubble(202, "气泡黑咖", 0xFF5A4A42),
        bubble(203, "抹茶拿铁", 0xFF6FAF73),
        bubble(204, "桃香乌龙", 0xFFE58B84),
        bubble(205, "蓝莓苏打", 0xFF6475D6),

        // ── 3. Gradient 流彩渐变（3 款）──
        Entry(
            variant = 301,
            family = Family.GRADIENT,
            slug = "gradient-damos",
            title = "流彩 · 大漠",
            colorLabel = "大漠",
            swatchColor = 0xFFD99559,
            previewAsset = "alive_dynamic/gradient/gradient_damos.png",
            supportsKeepLock = false,
            supportsContinuous = true,
        ),
        Entry(
            variant = 302,
            family = Family.GRADIENT,
            slug = "gradient-jiguang",
            title = "流彩 · 极光",
            colorLabel = "极光",
            swatchColor = 0xFF4CC9B0,
            previewAsset = "alive_dynamic/gradient/gradient_jiguang.png",
            supportsKeepLock = false,
            supportsContinuous = true,
        ),
        Entry(
            variant = 303,
            family = Family.GRADIENT,
            slug = "gradient-yuanhai",
            title = "流彩 · 远海",
            colorLabel = "远海",
            swatchColor = 0xFF3E78C9,
            previewAsset = "alive_dynamic/gradient/gradient_yuanhai.png",
            supportsKeepLock = false,
            supportsContinuous = true,
        ),

        // ── 4. FlymeVideo 动态视频（3 款）──
        Entry(
            variant = 401,
            family = Family.VIDEO,
            slug = "video-401",
            title = "动态视频 · 浪流",
            colorLabel = "浪流",
            swatchColor = 0xFF285F9E,
            previewAsset = "alive_dynamic/flyme-video/langliu.png",
            supportsKeepLock = false,
            supportsContinuous = true,
        ),
        Entry(
            variant = 402,
            family = Family.VIDEO,
            slug = "video-402",
            title = "动态视频 · 深潜",
            colorLabel = "深潜",
            swatchColor = 0xFF1F4E78,
            previewAsset = "alive_dynamic/flyme-video/shenqian.png",
            supportsKeepLock = false,
            supportsContinuous = true,
        ),
        Entry(
            variant = 403,
            family = Family.VIDEO,
            slug = "video-403",
            title = "动态视频 · 涟漪",
            colorLabel = "涟漪",
            swatchColor = 0xFF4FA3B8,
            previewAsset = "alive_dynamic/flyme-video/lianyi.png",
            supportsKeepLock = false,
            supportsContinuous = true,
        ),

        // ── 5. Stereo 3D 立体（3 款）──
        Entry(
            variant = 501,
            family = Family.STEREO,
            slug = "stereo-501",
            title = "3D 立体 · 山境",
            colorLabel = "山境",
            swatchColor = 0xFF4B7F6E,
            previewAsset = "alive_dynamic/stereo/preview_v4.png",
            supportsKeepLock = true,
            supportsContinuous = false,
        ),
        Entry(
            variant = 502,
            family = Family.STEREO,
            slug = "stereo-502",
            title = "3D 立体 · 丘壑",
            colorLabel = "丘壑",
            swatchColor = 0xFF9C7250,
            previewAsset = "alive_dynamic/stereo/preview_v5.png",
            supportsKeepLock = true,
            supportsContinuous = false,
        ),
        Entry(
            variant = 503,
            family = Family.STEREO,
            slug = "stereo-503",
            title = "3D 立体 · 层峦",
            colorLabel = "层峦",
            swatchColor = 0xFF56739E,
            previewAsset = "alive_dynamic/stereo/preview_v6.png",
            supportsKeepLock = true,
            supportsContinuous = false,
        ),
    )

    private fun cosmic(variant: Int, name: String, swatch: Long): Entry = Entry(
        variant = variant,
        family = Family.COSMIC,
        slug = "cosmic-v$variant",
        title = "星云 · $name",
        colorLabel = name,
        swatchColor = swatch,
        previewAsset = "alive_dynamic/cosmic/v$variant.png",
        supportsKeepLock = true,
        supportsContinuous = true,
    )

    private fun phoenix(variant: Int, name: String, swatch: Long): Entry = Entry(
        variant = variant,
        family = Family.COSMIC,
        slug = "phoenix-v$variant",
        title = "凤凰 · $name",
        colorLabel = "凤凰·$name",
        swatchColor = swatch,
        previewAsset = "alive_dynamic/cosmic/v$variant.png",
        supportsKeepLock = true,
        supportsContinuous = true,
    )

    private fun bubble(variant: Int, name: String, swatch: Long): Entry = Entry(
        variant = variant,
        family = Family.BUBBLE,
        slug = "bubble-v$variant",
        title = "气泡 · $name",
        colorLabel = name,
        swatchColor = swatch,
        previewAsset = "alive_dynamic/bubble/v$variant.png",
        supportsKeepLock = true,
        supportsContinuous = true,
    )

    fun entryOf(variant: Int): Entry? = entries.firstOrNull { it.variant == variant }

    fun familyOf(variant: Int): Family? = entryOf(variant)?.family

    fun entriesOf(family: Family): List<Entry> = entries.filter { it.family == family }

    fun cardBadge(entry: Entry): String = "${entry.family.badge} · ${entry.colorLabel}"

    fun supports(variant: Int): Boolean = entryOf(variant) != null

    /** 将内置封面 PNG 懒解压到 cacheDir，供 CoverCarousel 与 HomeCover 统一按 File 读取。 */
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
