package com.frederic22.hyperextreme.screenoff

import java.util.Locale
import kotlin.random.Random

/**
 * 熄屏特效分类。
 *
 * 动画创意与分类参考开源项目 **FadeCraft (熄屏幻术)**（作者 7513 / lubenjian88，已获授权），
 * 本模块以原生硬件加速 2D Canvas 纯程序化实现（+0 KB 资源增量）。
 */
enum class ScreenOffCategory(val label: String) {
    CLASSIC("经典特效"),
    EXPERIMENTAL("实验特效"),
}

/**
 * 17 种熄屏动画类型：
 * - 8 种经典特效（与 FadeCraft 1.0.7 对应）
 * - 9 种实验特效
 */
enum class ScreenOffEffect(
    val key: String,
    val label: String,
    val summary: String,
    val category: ScreenOffCategory,
    val supportsTriggerZone: Boolean = false,
) {
    // --- 8 Classic Effects ---
    CRACK("crack", "碎屏", "玻璃裂纹碎裂坠落", ScreenOffCategory.CLASSIC, supportsTriggerZone = true),
    PIXEL("pixel", "像素消散", "像素格逐批收缩消散", ScreenOffCategory.CLASSIC, supportsTriggerZone = true),
    SLICE("slice", "百叶窗", "条带错开倾斜滑出", ScreenOffCategory.CLASSIC),
    CRT("crt", "CRT 关机", "显像管压扁收束为亮线", ScreenOffCategory.CLASSIC),
    ASH("ash", "灰烬升腾", "颗粒化作余烬向上飘散", ScreenOffCategory.CLASSIC),
    SAND("sand", "风沙吹散", "画面随风吹散为流沙", ScreenOffCategory.CLASSIC),
    MELT("melt", "条带垂落", "竖向条带如油漆般垂落", ScreenOffCategory.CLASSIC),
    THANOS("thanos", "崩解成尘", "向四周瓦解成细尘飘散", ScreenOffCategory.CLASSIC, supportsTriggerZone = true),

    // --- 9 Experimental Effects ---
    FLICKER("flicker", "故障闪烁", "高频闪断与扫描线熄灭", ScreenOffCategory.EXPERIMENTAL),
    FLIP("flip", "空间翻转", "沿轴 3D 翻转缩入黑暗", ScreenOffCategory.EXPERIMENTAL),
    GLITCH("glitch", "故障风", "RGB 色差撕裂与错位", ScreenOffCategory.EXPERIMENTAL),
    INK("ink", "墨水晕染", "浓墨从触发点晕开吞没", ScreenOffCategory.EXPERIMENTAL, supportsTriggerZone = true),
    PEEL("peel", "揭页", "从边角揭起翻页离场", ScreenOffCategory.EXPERIMENTAL),
    SWIRL("swirl", "旋涡", "旋转扭曲收束至中心", ScreenOffCategory.EXPERIMENTAL, supportsTriggerZone = true),
    TILES("tiles", "瓦片翻转", "网格瓦片按波次翻转消失", ScreenOffCategory.EXPERIMENTAL, supportsTriggerZone = true),
    VORTEX("vortex", "黑洞吸入", "引力坍缩吸入黑洞奇点", ScreenOffCategory.EXPERIMENTAL, supportsTriggerZone = true),
    WAVE("wave", "波纹扩散", "涟漪向外扩散并消隐", ScreenOffCategory.EXPERIMENTAL, supportsTriggerZone = true),
    ;

    companion object {
        fun fromKey(key: String?): ScreenOffEffect =
            entries.firstOrNull { it.key == key } ?: CRT

        fun classic(): List<ScreenOffEffect> =
            entries.filter { it.category == ScreenOffCategory.CLASSIC }

        fun experimental(): List<ScreenOffEffect> =
            entries.filter { it.category == ScreenOffCategory.EXPERIMENTAL }
    }
}

enum class ScreenOffZone(val index: Int, val label: String) {
    RANDOM(0, "随机"),
    CENTER(1, "中心"),
    TOP(2, "上方"),
    BOTTOM(3, "下方"),
    TOP_LEFT(4, "左上"),
    TOP_RIGHT(5, "右上"),
    BOTTOM_LEFT(6, "左下"),
    BOTTOM_RIGHT(7, "右下"),
    FOLLOW_TAP(8, "跟随点击"),
    ;

    fun resolveOrigin(width: Float, height: Float, rng: Random): Pair<Float, Float> {
        val effective = if (this == RANDOM || this == FOLLOW_TAP) {
            FIXED_ZONES[rng.nextInt(FIXED_ZONES.size)]
        } else {
            this
        }
        return when (effective) {
            CENTER -> width * 0.5f to height * 0.5f
            TOP -> width * 0.5f to height * 0.16f
            BOTTOM -> width * 0.5f to height * 0.84f
            TOP_LEFT -> width * 0.18f to height * 0.18f
            TOP_RIGHT -> width * 0.82f to height * 0.18f
            BOTTOM_LEFT -> width * 0.18f to height * 0.82f
            BOTTOM_RIGHT -> width * 0.82f to height * 0.82f
            RANDOM, FOLLOW_TAP -> width * 0.5f to height * 0.5f
        }
    }

    companion object {
        private val FIXED_ZONES: List<ScreenOffZone> = listOf(
            CENTER,
            TOP,
            BOTTOM,
            TOP_LEFT,
            TOP_RIGHT,
            BOTTOM_LEFT,
            BOTTOM_RIGHT,
        )

        /** 详情页弹窗展示顺序：跟随点击 -> 随机 -> 中心 -> 其余方位（持久化 index 保持 0..8 兼容）。 */
        val DISPLAY_ORDER: List<ScreenOffZone> = listOf(
            FOLLOW_TAP,
            RANDOM,
            CENTER,
            TOP,
            BOTTOM,
            TOP_LEFT,
            TOP_RIGHT,
            BOTTOM_LEFT,
            BOTTOM_RIGHT,
        )

        fun fromIndex(index: Int): ScreenOffZone =
            entries.firstOrNull { it.index == index } ?: RANDOM
    }
}

/**
 * 熄屏特效配置（纯数据类，支持跨进程紧凑编码/解码）。
 *
 * [skipWhenAliveActive] 为 true 时，SystemUI 侧会只读检测 Alive 照片 / Alive 动态 / Infinity
 * 三条壁纸链的激活属性，任一生效时直接放行原生熄屏，避免与 AOD 转场叠加冲突。
 */
data class ScreenOffConfig(
    val enabled: Boolean = false,
    val effectKey: String = ScreenOffEffect.CRT.key,
    val randomEffect: Boolean = false,
    val randomPool: Set<String> = DEFAULT_RANDOM_POOL,
    val durationMs: Int = DEFAULT_DURATION_MS,
    val particleScale: Float = 1.0f,
    val intensity: Float = 1.0f,
    val zone: Int = ScreenOffZone.RANDOM.index,
    val haptic: Boolean = false,
    val respectLpm: Boolean = true,
    val skipWhenAliveActive: Boolean = true,
    /**
     * 历史兼容字段（旧配置 `;aodclk=` 反序列化保留，默认 `true`，不再参与运行时 AOD 屏蔽分支；
     * 熄屏特效全面兼容系统原生 AOD 状态机）。
     */
    val showAodClock: Boolean = true,
) {
    /** 兼容动态壁纸模式（与 [skipWhenAliveActive] 严格互反，默认关闭）。 */
    val compatDynamicWallpaper: Boolean
        get() = !skipWhenAliveActive

    fun withCompatDynamicWallpaper(compat: Boolean): ScreenOffConfig =
        copy(skipWhenAliveActive = !compat)

    fun resolveEffect(rng: Random = Random.Default): ScreenOffEffect {
        if (!randomEffect) return ScreenOffEffect.fromKey(effectKey)
        val validPool = randomPool.mapNotNull { key ->
            ScreenOffEffect.entries.firstOrNull { it.key == key }
        }
        val pool = validPool.ifEmpty { ScreenOffEffect.classic() }
        return pool[rng.nextInt(pool.size)]
    }

    fun sanitized(): ScreenOffConfig = copy(
        effectKey = ScreenOffEffect.fromKey(effectKey).key,
        randomPool = randomPool.filterTo(linkedSetOf()) { k ->
            ScreenOffEffect.entries.any { it.key == k }
        }.ifEmpty { DEFAULT_RANDOM_POOL },
        durationMs = durationMs.coerceIn(MIN_DURATION_MS, MAX_DURATION_MS),
        particleScale = particleScale.coerceIn(MIN_SCALE, MAX_SCALE),
        intensity = intensity.coerceIn(MIN_INTENSITY, MAX_INTENSITY),
        zone = ScreenOffZone.fromIndex(zone).index,
    )

    fun encode(): String {
        val c = sanitized()
        val poolStr = c.randomPool.joinToString(",")
        return buildString {
            append("en=").append(if (c.enabled) 1 else 0)
            append(";fx=").append(c.effectKey)
            append(";rnd=").append(if (c.randomEffect) 1 else 0)
            append(";pool=").append(poolStr)
            append(";dur=").append(c.durationMs)
            append(";ps=").append(String.format(Locale.US, "%.2f", c.particleScale))
            append(";in=").append(String.format(Locale.US, "%.2f", c.intensity))
            append(";zn=").append(c.zone)
            append(";hap=").append(if (c.haptic) 1 else 0)
            append(";lpm=").append(if (c.respectLpm) 1 else 0)
            append(";skip=").append(if (c.skipWhenAliveActive) 1 else 0)
            append(";aodclk=").append(if (c.showAodClock) 1 else 0)
        }
    }

    companion object {
        const val MIN_DURATION_MS = 200
        const val MAX_DURATION_MS = 1500
        const val DEFAULT_DURATION_MS = 550
        const val MIN_SCALE = 0.5f
        const val MAX_SCALE = 2.0f
        const val MIN_INTENSITY = 0.4f
        const val MAX_INTENSITY = 1.8f

        val DEFAULT_RANDOM_POOL: Set<String> =
            ScreenOffEffect.classic().mapTo(linkedSetOf()) { it.key }

        fun decode(raw: String?): ScreenOffConfig {
            if (raw.isNullOrBlank()) return ScreenOffConfig()
            val map = HashMap<String, String>(16)
            raw.split(';').forEach { part ->
                val eq = part.indexOf('=')
                if (eq > 0) {
                    map[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
                }
            }
            val poolRaw = map["pool"]
            val pool = if (poolRaw.isNullOrBlank()) {
                DEFAULT_RANDOM_POOL
            } else {
                poolRaw.split(',')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toCollection(linkedSetOf())
            }
            return ScreenOffConfig(
                enabled = map["en"] == "1",
                effectKey = map["fx"] ?: ScreenOffEffect.CRT.key,
                randomEffect = map["rnd"] == "1",
                randomPool = pool,
                durationMs = map["dur"]?.toIntOrNull() ?: DEFAULT_DURATION_MS,
                particleScale = map["ps"]?.toFloatOrNull() ?: 1.0f,
                intensity = map["in"]?.toFloatOrNull() ?: 1.0f,
                zone = map["zn"]?.toIntOrNull() ?: ScreenOffZone.RANDOM.index,
                haptic = map["hap"] == "1",
                respectLpm = map["lpm"]?.let { it != "0" } ?: true,
                skipWhenAliveActive = map["skip"]?.let { it != "0" } ?: true,
                showAodClock = map["aodclk"]?.let { it != "0" } ?: true,
            ).sanitized()
        }
    }
}
