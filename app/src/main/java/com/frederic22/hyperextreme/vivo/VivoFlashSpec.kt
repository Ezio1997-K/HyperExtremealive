package com.frederic22.hyperextreme.vivo

import android.content.Context
import java.io.File
import java.util.zip.ZipInputStream

/**
 * Vivo 闪卡壁纸（Stage 2A + 2B 共享蒙版）元数据与资源规范。
 *
 * 复用隔离运行时 `vivo/runtime/` 资产与 5 款官方闪卡光效、15 种光斑图案。
 */
object VivoFlashSpec {

    const val FAMILY_LIQUID = 1
    const val FAMILY_FLASH = 3

    /** 生效应用范围（0 = 锁屏 + 桌面，1 = 仅锁屏）。 */
    const val APPLY_SCOPE_BOTH = 0
    const val APPLY_SCOPE_LOCK_ONLY = 1

    /** 玻璃纹理样式（与 Alive 对齐：0 = 无，1 = 直纹玻璃，2 = 曲纹玻璃，3 = 磨砂玻璃）。 */
    const val TEX_STYLE_NONE = 0
    const val TEX_STYLE_FLUTED = 1
    const val TEX_STYLE_CURVED = 2
    const val TEX_STYLE_FROSTED = 3

    /** 玻璃纹理独立作用域（与 Alive 对齐：0 = 仅桌面，1 = 仅锁屏，2 = 全局）。 */
    const val TEX_SCOPE_DESKTOP = 0
    const val TEX_SCOPE_LOCK = 1
    const val TEX_SCOPE_GLOBAL = 2

    val applyScopeLabels: List<String> = listOf("锁屏 + 桌面", "仅锁屏")
    val texStyleLabels: List<String> = listOf("无", "直纹玻璃", "曲纹玻璃", "磨砂玻璃")
    val texScopeLabels: List<String> = listOf("仅桌面", "仅锁屏", "全局")

    fun normalizeApplyScope(scope: Int): Int =
        if (scope == APPLY_SCOPE_LOCK_ONLY) APPLY_SCOPE_LOCK_ONLY else APPLY_SCOPE_BOTH

    fun normalizeTexStyle(style: Int): Int =
        style.coerceIn(TEX_STYLE_NONE, TEX_STYLE_FROSTED)

    fun normalizeTexScope(scope: Int): Int =
        scope.coerceIn(TEX_SCOPE_DESKTOP, TEX_SCOPE_GLOBAL)

    const val DEFAULT_PRESET_ID = "official_flash_default"
    const val DEFAULT_PATTERN = "d5_pattern_circle"

    const val SENSITIVITY_MIN = -50
    const val SENSITIVITY_MAX = 50

    data class StyleInfo(
        val id: Int,
        val name: String,
        val previewAsset: String,
    )

    data class PatternInfo(
        val id: String,
        val label: String,
    )

    val styles: List<StyleInfo> = listOf(
        StyleInfo(1, "虹彩流光", "vivo/preview/flash-styles/1.webp"),
        StyleInfo(2, "夜空星点", "vivo/preview/flash-styles/2.webp"),
        StyleInfo(3, "斑斓光斑", "vivo/preview/flash-styles/3.webp"),
        StyleInfo(4, "镭射光带", "vivo/preview/flash-styles/4.webp"),
        StyleInfo(5, "放射光束", "vivo/preview/flash-styles/5.webp"),
    )

    val patterns: List<PatternInfo> = listOf(
        PatternInfo("d5_pattern_circle", "圆形"),
        PatternInfo("d5_pattern_fire", "火焰"),
        PatternInfo("d5_pattern_flower", "花朵"),
        PatternInfo("d5_pattern_heart", "爱心"),
        PatternInfo("d5_pattern_hexagon", "六边形"),
        PatternInfo("d5_pattern_leaf", "叶片"),
        PatternInfo("d5_pattern_light", "光芒"),
        PatternInfo("d5_pattern_luck", "幸运"),
        PatternInfo("d5_pattern_music", "音乐"),
        PatternInfo("d5_pattern_paper-cut", "剪纸"),
        PatternInfo("d5_pattern_snow", "雪花"),
        PatternInfo("d5_pattern_star", "星星"),
        PatternInfo("d5_pattern_thunder", "闪电"),
        PatternInfo("d5_pattern_water", "水滴"),
        PatternInfo("d5_pattern_wings", "翅膀"),
    )

    fun styleName(style: Int): String =
        styles.firstOrNull { it.id == style }?.name ?: styles.first().name

    fun normalizeStyle(style: Int): Int = style.coerceIn(1, styles.size)

    fun normalizePattern(pattern: String?): String =
        if (pattern != null && patterns.any { it.id == pattern }) pattern else DEFAULT_PATTERN

    fun formatSensitivity(value: Int): String {
        val v = value.coerceIn(SENSITIVITY_MIN, SENSITIVITY_MAX)
        return if (v == 0) "0 · 原版" else if (v > 0) "+$v" else "$v"
    }

    /** 从 `vivo/runtime/textures.zip` 解出内置默认闪卡封面（与引擎共用一份原图，零重复体积）。 */
    fun defaultCoverFile(ctx: Context): File? = extractTextureZipEntry(
        ctx = ctx,
        zipEntry = "assets/vivo/default/flash.jpg",
        cacheName = "flash_default.jpg",
    )

    /** 将指定样式示意预览图 `vivo/preview/flash-styles/<id>.webp` 解包到缓存文件。 */
    fun stylePreviewFile(ctx: Context, style: Int): File? {
        val s = normalizeStyle(style)
        return extractPreviewAsset(
            ctx = ctx,
            assetPath = "vivo/preview/flash-styles/$s.webp",
            cacheName = "flash_style_$s.webp",
        )
    }

    internal fun extractTextureZipEntry(ctx: Context, zipEntry: String, cacheName: String): File? {
        val dir = File(ctx.applicationContext.cacheDir, "vivo_preview")
        val target = File(dir, cacheName)
        if (target.isFile && target.length() > 0L) return target
        return runCatching {
            dir.mkdirs()
            val tmp = File(dir, "$cacheName.tmp")
            var extracted = false
            ctx.applicationContext.assets.open("vivo/runtime/textures.zip").use { raw ->
                ZipInputStream(raw).use { zin ->
                    var entry = zin.nextEntry
                    while (entry != null) {
                        if (entry.name == zipEntry) {
                            tmp.outputStream().use { out -> zin.copyTo(out) }
                            extracted = true
                            break
                        }
                        zin.closeEntry()
                        entry = zin.nextEntry
                    }
                }
            }
            if (!extracted) {
                tmp.delete()
                return@runCatching null
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            target.takeIf { it.isFile && it.length() > 0L }
        }.getOrNull()
    }

    private fun extractPreviewAsset(ctx: Context, assetPath: String, cacheName: String): File? {
        val dir = File(ctx.applicationContext.cacheDir, "vivo_preview")
        val target = File(dir, cacheName)
        if (target.isFile && target.length() > 0L) return target
        return runCatching {
            dir.mkdirs()
            val tmp = File(dir, "$cacheName.tmp")
            ctx.applicationContext.assets.open(assetPath).use { input ->
                tmp.outputStream().use { out -> input.copyTo(out) }
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            target.takeIf { it.isFile && it.length() > 0L }
        }.getOrNull()
    }
}

/** 一条用户可保存 / 编辑 / 应用的闪卡壁纸预设。 */
data class VivoFlashPreset(
    val id: String,
    val style: Int = 1,
    val area: Int = VivoLiquidSpec.AREA_FULL,
    val pattern: String = VivoFlashSpec.DEFAULT_PATTERN,
    /** 预设目录内的自选照片文件名；为 null 时使用官方内置闪卡壁纸。 */
    val photoFile: String? = null,
    /** 预设目录内的主体蒙版文件名（`AicrVision` 生成或手动修整）。 */
    val subjectFile: String? = null,
    /** 预设目录内的涂抹选区蒙版文件名。 */
    val paintFile: String? = null,
    val cropX: Float = 0.5f,
    val cropY: Float = 0.5f,
    val cropZoom: Float = 1f,
    val sensitivity: Int = 0,
    val wallpaperZoom: Boolean = true,
    val aodAnimation: Boolean = true,
    val applyScope: Int = VivoFlashSpec.APPLY_SCOPE_BOTH,
    val texStyle: Int = VivoFlashSpec.TEX_STYLE_NONE,
    val texScope: Int = VivoFlashSpec.TEX_SCOPE_DESKTOP,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
) {
    val badge: String get() = VivoFlashSpec.styleName(style)
}

/** 跨进程写入 `filesDir/vivo_service_target.json` 的渲染目标快照（主进程写、`:vivo_wallpaper` 读）。 */
data class VivoServiceTarget(
    val family: Int = VivoFlashSpec.FAMILY_FLASH,
    val presetId: String = VivoFlashSpec.DEFAULT_PRESET_ID,
    val style: Int = 1,
    val area: Int = VivoLiquidSpec.AREA_FULL,
    val refraction: Int = 1,
    val pattern: String = VivoFlashSpec.DEFAULT_PATTERN,
    /** 绝对路径；为空串时由引擎加载内置官方壁纸。 */
    val photoPath: String = "",
    /** 主体蒙版绝对路径；为空串且使用内置壁纸时加载官方内置主体蒙版。 */
    val subjectPath: String = "",
    /** 涂抹蒙版绝对路径；为空串且闪卡使用内置壁纸时加载官方内置涂抹蒙版。 */
    val paintPath: String = "",
    /** 液态壁纸锁屏景深前景主体 RGBA 绝对路径；为空串时未生成锁屏景深。 */
    val depthSubjectPath: String = "",
    /** 液态壁纸是否启用锁屏景深显示（须与非空 `depthSubjectPath` 同时成立）。 */
    val depthEnabled: Boolean = false,
    val cropX: Float = 0.5f,
    val cropY: Float = 0.5f,
    val cropZoom: Float = 1f,
    val sensitivity: Int = 0,
    val liquidAutoMotion: Boolean = false,
    val wallpaperZoom: Boolean = true,
    val aodAnimation: Boolean = true,
    /** `0f` = 跟随系统原生息屏亮度；`> 0f` = 自定义息屏曝光倍率（0.25..5.0）。 */
    val aodBrightness: Float = 0f,
    val applyScope: Int = VivoFlashSpec.APPLY_SCOPE_BOTH,
    val texStyle: Int = VivoFlashSpec.TEX_STYLE_NONE,
    val texScope: Int = VivoFlashSpec.TEX_SCOPE_DESKTOP,
    val stamp: Long = 0L,
    /** 目标配置代际号（用于亮度更新等局部改写校验，避免覆写已切换的新目标）。 */
    val targetGen: Long = 0L,
) {
    fun sameScene(other: VivoServiceTarget?): Boolean {
        if (other == null) return false
        return family == other.family &&
            style == other.style &&
            area == other.area &&
            refraction == other.refraction &&
            pattern == other.pattern &&
            photoPath == other.photoPath &&
            subjectPath == other.subjectPath &&
            paintPath == other.paintPath &&
            liquidAutoMotion == other.liquidAutoMotion &&
            applyScope == other.applyScope
    }

    fun sameCrop(other: VivoServiceTarget?): Boolean {
        if (other == null) return false
        return kotlin.math.abs(cropX - other.cropX) < 0.0005f &&
            kotlin.math.abs(cropY - other.cropY) < 0.0005f &&
            kotlin.math.abs(cropZoom - other.cropZoom) < 0.0005f
    }

    fun sceneKey(): String =
        "$family:$presetId:$style:$area:$refraction:$photoPath:$subjectPath:$paintPath:$depthSubjectPath:$depthEnabled:$cropX:$cropY:$cropZoom:$wallpaperZoom:$stamp:$targetGen"
}
