package com.frederic22.hyperextreme.vivo

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import java.util.zip.ZipInputStream

/**
 * 液态壁纸（Stage 2B，全量 4 款原版流体/折射样式 + 4 档折射强度）与共享效果范围元数据规范。
 */
object VivoLiquidSpec {

    const val DEFAULT_PRESET_ID = "official_liquid_default"

    const val AREA_PAINT = 1
    const val AREA_SUBJECT = 2
    const val AREA_BACKGROUND = 3
    const val AREA_FULL = 4

    data class StyleInfo(
        val id: Int,
        val name: String,
        val zipEntry: String,
    )

    data class AreaInfo(
        val id: Int,
        val label: String,
    )

    val styles: List<StyleInfo> = listOf(
        StyleInfo(1, "弹性形变", "assets/vivo/ui/liquid/effect_type/1.webp"),
        StyleInfo(2, "涟漪折射", "assets/vivo/ui/liquid/effect_type/2.webp"),
        StyleInfo(3, "流体波纹", "assets/vivo/ui/liquid/effect_type/3.webp"),
        StyleInfo(4, "液态晶体", "assets/vivo/ui/liquid/effect_type/4.webp"),
    )

    val areas: List<AreaInfo> = listOf(
        AreaInfo(AREA_PAINT, "涂抹区域"),
        AreaInfo(AREA_SUBJECT, "仅主体"),
        AreaInfo(AREA_BACKGROUND, "仅背景"),
        AreaInfo(AREA_FULL, "整张壁纸"),
    )

    val refractionLabels: List<String> = listOf(
        "一档 · 轻微",
        "二档 · 适中",
        "三档 · 明显",
        "四档 · 强烈",
    )

    fun styleName(style: Int): String =
        styles.firstOrNull { it.id == style }?.name ?: styles.first().name

    fun normalizeStyle(style: Int): Int = style.coerceIn(1, styles.size)

    fun normalizeArea(area: Int, fallback: Int = AREA_SUBJECT): Int =
        if (area in AREA_PAINT..AREA_FULL) area else fallback

    fun areaName(area: Int): String =
        areas.firstOrNull { it.id == area }?.label ?: "整张壁纸"

    fun normalizeRefraction(gear: Int): Int = gear.coerceIn(1, refractionLabels.size)

    fun refractionLabel(gear: Int): String =
        refractionLabels[(normalizeRefraction(gear) - 1)]

    /** 将内置默认液态封面 `vivo/preview/liquid.jpg` 解包到缓存文件，供卡片轮播与主页背景同步使用。 */
    fun defaultCoverFile(ctx: Context): File? {
        val dir = File(ctx.applicationContext.cacheDir, "vivo_preview")
        val target = File(dir, "liquid_default.jpg")
        if (target.isFile && target.length() > 0L) return target
        return runCatching {
            dir.mkdirs()
            val tmp = File(dir, "liquid_default.jpg.tmp")
            ctx.applicationContext.assets.open("vivo/preview/liquid.jpg").use { input ->
                tmp.outputStream().use { out -> input.copyTo(out) }
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            target.takeIf { it.isFile && it.length() > 0L }
        }.getOrNull()
    }

    /**
     * 从已有 `assets/vivo/runtime/textures.zip` 解出 4 款液态样式官方缩略图（零额外包体积增量），
     * 并缓存在 `cacheDir/vivo_preview/liquid_style_1..4.webp`。
     */
    fun loadStyleThumbnails(ctx: Context): Map<Int, ImageBitmap> {
        val dir = File(ctx.applicationContext.cacheDir, "vivo_preview").apply { mkdirs() }
        val needed = styles.associateBy { it.zipEntry }
        val allCached = styles.all { File(dir, "liquid_style_${it.id}.webp").let { f -> f.isFile && f.length() > 0L } }
        if (!allCached) {
            runCatching {
                ctx.applicationContext.assets.open("vivo/runtime/textures.zip").use { raw ->
                    ZipInputStream(raw).use { zin ->
                        var entry = zin.nextEntry
                        var found = 0
                        while (entry != null && found < needed.size) {
                            val info = needed[entry.name]
                            if (info != null) {
                                val outFile = File(dir, "liquid_style_${info.id}.webp")
                                val tmp = File(dir, "liquid_style_${info.id}.webp.tmp")
                                tmp.outputStream().use { out -> zin.copyTo(out) }
                                if (!tmp.renameTo(outFile)) {
                                    tmp.copyTo(outFile, overwrite = true)
                                    tmp.delete()
                                }
                                found++
                            }
                            zin.closeEntry()
                            entry = zin.nextEntry
                        }
                    }
                }
            }
        }
        val map = LinkedHashMap<Int, ImageBitmap>(styles.size)
        for (info in styles) {
            val f = File(dir, "liquid_style_${info.id}.webp")
            if (f.isFile) {
                val bmp = runCatching { BitmapFactory.decodeFile(f.absolutePath)?.asImageBitmap() }.getOrNull()
                if (bmp != null) map[info.id] = bmp
            }
        }
        return map
    }
}

/** 一条用户可保存 / 编辑 / 应用的液态壁纸预设。 */
data class VivoLiquidPreset(
    val id: String,
    val style: Int = 1,
    val area: Int = VivoLiquidSpec.AREA_SUBJECT,
    val refraction: Int = 1,
    /** 预设目录内的自选照片文件名；为 null 时使用官方内置液态壁纸。 */
    val photoFile: String? = null,
    /** 预设目录内的主体蒙版文件名（`AicrVision` 生成或手动修整）；内置壁纸为 null 时使用官方内置主体蒙版。 */
    val subjectFile: String? = null,
    /** 预设目录内的涂抹选区蒙版文件名。 */
    val paintFile: String? = null,
    /** 预设目录内的锁屏景深前景主体图（RGBA 透明背景，由 `AicrVision` 生成；为 null 表示未计算）。 */
    val depthSubjectFile: String? = null,
    /** 是否启用锁屏景深前景层（关闭仅停用显示，不删除已生成的 `depthSubjectFile`）。 */
    val depthEnabled: Boolean = false,
    val cropX: Float = 0.5f,
    val cropY: Float = 0.5f,
    val cropZoom: Float = 1f,
    val sensitivity: Int = 0,
    val liquidAutoMotion: Boolean = false,
    val wallpaperZoom: Boolean = true,
    val aodAnimation: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
) {
    val badge: String get() = VivoLiquidSpec.styleName(style)
}
