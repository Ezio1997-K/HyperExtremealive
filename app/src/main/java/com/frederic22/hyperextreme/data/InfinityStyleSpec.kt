package com.frederic22.hyperextreme.data

import android.content.Context
import java.io.File

/**
 * Infinity 壁纸全量 20 款只读注册表（三大渲染系列：S8 经典星云 / N8 七巧板光影 / 几何多面体）。
 *
 * * `801–806`：S8 经典星云（6 款配色；双贴图 + 多层 3D 光带 + 14,004 粒子）
 * * `807–810`：N8 七巧板光影（4 款配色；单图集 + 遮罩七巧板 + 3,000 流动星点）
 * * `811–820`：Infinity 1.0 几何多面体（5 款配色 × 星空 / 渐变两档；3D 二进制多面体网格）
 */
internal object InfinityStyleSpec {

    const val VARIANT_S8_BLACK = 801
    const val VARIANT_N8_BLACK = 807
    const val VARIANT_POLYGON_BLUE_2 = 814

    enum class Family(
        val id: String,
        val title: String,
        val badge: String,
        val defaultVariant: Int,
    ) {
        S8("s8", "经典星云", "经典星云", VARIANT_S8_BLACK),
        N8("n8", "N8 光影", "N8光影", VARIANT_N8_BLACK),
        POLYGON("polygon", "几何多面体", "几何多面体", VARIANT_POLYGON_BLUE_2),
    }

    data class Entry(
        val variant: Int,
        val family: Family,
        val slug: String,
        val title: String,
        val colorKey: String,
        val colorLabel: String,
        val swatchColor: Long,
        val badge: String,
        val summary: String,
        val previewAsset: String,
        /**
         * 仅几何多面体有效：
         * * `true` = 星空档（桌面态展示多面体，锁屏态为渐变背景，对应奇数 `811/813/815/817/819`）；
         * * `false` = 渐变档（锁屏态展示多面体，桌面态为纯净渐变，对应偶数 `812/814/816/818/820`）；
         * * `null` = 非几何系列。
         */
        val polygonStarMode: Boolean? = null,
    )

    val families: List<Family> = Family.entries

    private const val SUMMARY_S8 = "S8 经典星云 · 多层 3D 光带 · 14,004 星空粒子"
    private const val SUMMARY_N8 = "N8 七巧板光影 · 遮罩叠光 · 3,000 流动星点"
    private const val SUMMARY_POLY_STAR = "几何多面体 · 星空档（锁屏渐变 / 桌面多面体）"
    private const val SUMMARY_POLY_GRAD = "几何多面体 · 渐变档（锁屏多面体 / 桌面渐变）"

    val entries: List<Entry> = listOf(
        // ── S8 经典星云（801–806）──
        Entry(
            variant = 801,
            family = Family.S8,
            slug = "black",
            title = "经典星云 · 黑色",
            colorKey = "black",
            colorLabel = "黑色",
            swatchColor = 0xFF232730,
            badge = "经典星云",
            summary = SUMMARY_S8,
            previewAsset = "infinity/black/preview.jpg",
        ),
        Entry(
            variant = 802,
            family = Family.S8,
            slug = "gold",
            title = "经典星云 · 金色",
            colorKey = "gold",
            colorLabel = "金色",
            swatchColor = 0xFFC9A05B,
            badge = "经典星云",
            summary = SUMMARY_S8,
            previewAsset = "infinity/gold/preview.jpg",
        ),
        Entry(
            variant = 803,
            family = Family.S8,
            slug = "blue",
            title = "经典星云 · 蓝色",
            colorKey = "blue",
            colorLabel = "蓝色",
            swatchColor = 0xFF3E78C9,
            badge = "经典星云",
            summary = SUMMARY_S8,
            previewAsset = "infinity/blue/preview.jpg",
        ),
        Entry(
            variant = 804,
            family = Family.S8,
            slug = "orchid",
            title = "经典星云 · 烟晶灰",
            colorKey = "orchid",
            colorLabel = "烟晶灰",
            swatchColor = 0xFF8C829B,
            badge = "经典星云",
            summary = SUMMARY_S8,
            previewAsset = "infinity/orchid/preview.jpg",
        ),
        Entry(
            variant = 805,
            family = Family.S8,
            slug = "pink",
            title = "经典星云 · 粉色",
            colorKey = "pink",
            colorLabel = "粉色",
            swatchColor = 0xFFD988A6,
            badge = "经典星云",
            summary = SUMMARY_S8,
            previewAsset = "infinity/pink/preview.jpg",
        ),
        Entry(
            variant = 806,
            family = Family.S8,
            slug = "silver",
            title = "经典星云 · 银色",
            colorKey = "silver",
            colorLabel = "银色",
            swatchColor = 0xFFB8C2CE,
            badge = "经典星云",
            summary = SUMMARY_S8,
            previewAsset = "infinity/silver/preview.jpg",
        ),

        // ── N8 七巧板光影（807–810）──
        Entry(
            variant = 807,
            family = Family.N8,
            slug = "n8-black",
            title = "N8 光影 · 黑色",
            colorKey = "black",
            colorLabel = "黑色",
            swatchColor = 0xFF232730,
            badge = "N8光影",
            summary = SUMMARY_N8,
            previewAsset = "infinity/n8-black/preview.jpg",
        ),
        Entry(
            variant = 808,
            family = Family.N8,
            slug = "n8-blue",
            title = "N8 光影 · 蓝色",
            colorKey = "blue",
            colorLabel = "蓝色",
            swatchColor = 0xFF3467B8,
            badge = "N8光影",
            summary = SUMMARY_N8,
            previewAsset = "infinity/n8-blue/preview.jpg",
        ),
        Entry(
            variant = 809,
            family = Family.N8,
            slug = "n8-gold",
            title = "N8 光影 · 金色",
            colorKey = "gold",
            colorLabel = "金色",
            swatchColor = 0xFFC59B56,
            badge = "N8光影",
            summary = SUMMARY_N8,
            previewAsset = "infinity/n8-gold/preview.jpg",
        ),
        Entry(
            variant = 810,
            family = Family.N8,
            slug = "n8-orchid",
            title = "N8 光影 · 烟晶灰",
            colorKey = "orchid",
            colorLabel = "烟晶灰",
            swatchColor = 0xFF887E99,
            badge = "N8光影",
            summary = SUMMARY_N8,
            previewAsset = "infinity/n8-orchid/preview.jpg",
        ),

        // ── 几何多面体（811–820：5 色 × 星空 / 渐变两档）──
        Entry(
            variant = 811,
            family = Family.POLYGON,
            slug = "polygon-black-1",
            title = "几何 · 黑色星空",
            colorKey = "black",
            colorLabel = "黑色",
            swatchColor = 0xFF232730,
            badge = "几何多面体",
            summary = SUMMARY_POLY_STAR,
            previewAsset = "infinity/polygon-black-1/preview.jpg",
            polygonStarMode = true,
        ),
        Entry(
            variant = 812,
            family = Family.POLYGON,
            slug = "polygon-black-2",
            title = "几何 · 黑色渐变",
            colorKey = "black",
            colorLabel = "黑色",
            swatchColor = 0xFF232730,
            badge = "几何多面体",
            summary = SUMMARY_POLY_GRAD,
            previewAsset = "infinity/polygon-black-2/preview.jpg",
            polygonStarMode = false,
        ),
        Entry(
            variant = 813,
            family = Family.POLYGON,
            slug = "polygon-blue-1",
            title = "几何 · 蓝色星空",
            colorKey = "blue",
            colorLabel = "蓝色",
            swatchColor = 0xFF3877CC,
            badge = "几何多面体",
            summary = SUMMARY_POLY_STAR,
            previewAsset = "infinity/polygon-blue-1/preview.jpg",
            polygonStarMode = true,
        ),
        Entry(
            variant = 814,
            family = Family.POLYGON,
            slug = "polygon-blue-2",
            title = "几何 · 蓝色渐变",
            colorKey = "blue",
            colorLabel = "蓝色",
            swatchColor = 0xFF3877CC,
            badge = "几何多面体",
            summary = SUMMARY_POLY_GRAD,
            previewAsset = "infinity/polygon-blue-2/preview.jpg",
            polygonStarMode = false,
        ),
        Entry(
            variant = 815,
            family = Family.POLYGON,
            slug = "polygon-gold-1",
            title = "几何 · 金色星空",
            colorKey = "gold",
            colorLabel = "金色",
            swatchColor = 0xFFCA9E54,
            badge = "几何多面体",
            summary = SUMMARY_POLY_STAR,
            previewAsset = "infinity/polygon-gold-1/preview.jpg",
            polygonStarMode = true,
        ),
        Entry(
            variant = 816,
            family = Family.POLYGON,
            slug = "polygon-gold-2",
            title = "几何 · 金色渐变",
            colorKey = "gold",
            colorLabel = "金色",
            swatchColor = 0xFFCA9E54,
            badge = "几何多面体",
            summary = SUMMARY_POLY_GRAD,
            previewAsset = "infinity/polygon-gold-2/preview.jpg",
            polygonStarMode = false,
        ),
        Entry(
            variant = 817,
            family = Family.POLYGON,
            slug = "polygon-orchid-1",
            title = "几何 · 烟晶灰星空",
            colorKey = "orchid",
            colorLabel = "烟晶灰",
            swatchColor = 0xFF8A8099,
            badge = "几何多面体",
            summary = SUMMARY_POLY_STAR,
            previewAsset = "infinity/polygon-orchid-1/preview.jpg",
            polygonStarMode = true,
        ),
        Entry(
            variant = 818,
            family = Family.POLYGON,
            slug = "polygon-orchid-2",
            title = "几何 · 烟晶灰渐变",
            colorKey = "orchid",
            colorLabel = "烟晶灰",
            swatchColor = 0xFF8A8099,
            badge = "几何多面体",
            summary = SUMMARY_POLY_GRAD,
            previewAsset = "infinity/polygon-orchid-2/preview.jpg",
            polygonStarMode = false,
        ),
        Entry(
            variant = 819,
            family = Family.POLYGON,
            slug = "polygon-purple-1",
            title = "几何 · 紫色星空",
            colorKey = "purple",
            colorLabel = "紫色",
            swatchColor = 0xFF7B57B8,
            badge = "几何多面体",
            summary = SUMMARY_POLY_STAR,
            previewAsset = "infinity/polygon-purple-1/preview.jpg",
            polygonStarMode = true,
        ),
        Entry(
            variant = 820,
            family = Family.POLYGON,
            slug = "polygon-purple-2",
            title = "几何 · 紫色渐变",
            colorKey = "purple",
            colorLabel = "紫色",
            swatchColor = 0xFF7B57B8,
            badge = "几何多面体",
            summary = SUMMARY_POLY_GRAD,
            previewAsset = "infinity/polygon-purple-2/preview.jpg",
            polygonStarMode = false,
        ),
    )

    fun entryOf(variant: Int): Entry? = entries.firstOrNull { it.variant == variant }

    fun familyOf(variant: Int): Family? = entryOf(variant)?.family

    fun entriesOf(family: Family): List<Entry> = entries.filter { it.family == family }

    /** 返回当前系列下用于配色芯片列表的条目（几何系列按当前星空/渐变档过滤出 5 色）。 */
    fun colorOptionsOf(family: Family, starMode: Boolean? = null): List<Entry> =
        if (family == Family.POLYGON) {
            val wantStar = starMode ?: false
            entries.filter { it.family == Family.POLYGON && it.polygonStarMode == wantStar }
        } else {
            entriesOf(family)
        }

    fun polygonEntry(colorKey: String, starMode: Boolean): Entry? =
        entries.firstOrNull {
            it.family == Family.POLYGON && it.colorKey == colorKey && it.polygonStarMode == starMode
        }

    fun cardBadge(entry: Entry): String = when (entry.family) {
        Family.POLYGON -> {
            val modeLabel = if (entry.polygonStarMode == true) "星空" else "渐变"
            "几何 · ${entry.colorLabel}$modeLabel"
        }
        else -> "${entry.family.badge} · ${entry.colorLabel}"
    }

    fun supports(variant: Int): Boolean = entryOf(variant) != null

    /** 将内置 preview.jpg 懒解压到 cacheDir，供 CoverCarousel、三级详情浮页与 HomeCover 统一按 File 读取。 */
    fun coverFile(ctx: Context, variant: Int): File? {
        val entry = entryOf(variant) ?: return null
        val dir = File(ctx.applicationContext.cacheDir, "infinity_covers")
        val out = File(dir, "${entry.slug}.jpg")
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
