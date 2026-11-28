package com.frederic22.hyperextreme.data

import android.content.Context
import java.io.File

/**
 * Infinity 壁纸样式只读注册表（阶段 1C 最小验证：3 种渲染范式各 1 款代表壁纸）。
 *
 * * `801`：S8 经典星云（双贴图 + 16 层 3D 光带 + 14,004 粒子）
 * * `807`：N8 七巧板光影（单图集 + 11 层遮罩七巧板 + 3,000 流动星点）
 * * `814`：Infinity 1.0 几何多面体（3D 二进制多面体网格 + 三态模式切换）
 */
internal object InfinityStyleSpec {

    const val VARIANT_S8_BLACK = 801
    const val VARIANT_N8_BLACK = 807
    const val VARIANT_POLYGON_BLUE_2 = 814

    data class Entry(
        val variant: Int,
        val slug: String,
        val title: String,
        val badge: String,
        val summary: String,
        val previewAsset: String,
    )

    val entries: List<Entry> = listOf(
        Entry(
            variant = VARIANT_S8_BLACK,
            slug = "black",
            title = "Infinity · 黑色",
            badge = "经典星云",
            summary = "S8 经典星云 · 16 层 3D 光带 · 14,004 星空粒子",
            previewAsset = "infinity/black/preview.jpg",
        ),
        Entry(
            variant = VARIANT_N8_BLACK,
            slug = "n8-black",
            title = "N8 · 黑色",
            badge = "N8光影",
            summary = "N8 七巧板光影 · 11 层遮罩叠光 · 3,000 流动星点",
            previewAsset = "infinity/n8-black/preview.jpg",
        ),
        Entry(
            variant = VARIANT_POLYGON_BLUE_2,
            slug = "polygon-blue-2",
            title = "几何 · 蓝色渐变",
            badge = "几何多面体",
            summary = "Infinity 1.0 几何多面体 · 息屏/锁屏/桌面三态变形",
            previewAsset = "infinity/polygon-blue-2/preview.jpg",
        ),
    )

    fun entryOf(variant: Int): Entry? = entries.firstOrNull { it.variant == variant }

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
