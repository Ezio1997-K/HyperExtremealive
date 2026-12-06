package com.frederic22.hyperextreme.data

import android.content.Context
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Infinity 壁纸跨进程状态属性（与 [AliveFlag] / [SpatialFlag] / [RasterFlag] 完全隔离）。
 *
 * `debug.` 前缀属性不持久化，App 启动时由 `App.onCreate` 补推；SystemUI 与 miwallpaper
 * 侧直接通过 `SystemProperties` 共享内存读取。
 *
 * 所有写入均通过单线程串行队列提交，避免快速「应用 → 关闭」时多线程并发 `setprop` 乱序。
 */
object InfinityFlag {

    /** 1 = 生效，0 = 关闭。 */
    const val PROP_ACTIVE = "debug.hyperextreme.infinity_active"

    /** 当前生效样式编号（801–820；关闭时为 0）。 */
    const val PROP_VARIANT = "debug.hyperextreme.infinity_variant"

    /** 1 = 深色压暗（0.75×），0 = 原亮度。 */
    const val PROP_DARK = "debug.hyperextreme.infinity_dark"

    /** 1 = 启用桌面滑动跟随 / 翻页视差，0 = 关闭。 */
    const val PROP_GESTURE = "debug.hyperextreme.infinity_gesture"

    /** 1 = 启用陀螺仪倾斜视差，0 = 关闭。 */
    const val PROP_GYRO = "debug.hyperextreme.infinity_gyro"

    /** Infinity 专属息屏曝光倍率（"0" = 关闭/跟随原生；"0.25" ~ "5.00" = 自定义曝光倍率）。 */
    const val PROP_AOD_BRIGHTNESS = "debug.hyperextreme.infinity_aod_brightness"

    /** Infinity S8 星云星星数量（6000 = 默认 / 10000 = 较高 / 14004 = 极高）。 */
    const val PROP_STAR_COUNT = "debug.hyperextreme.infinity_star_count"

    /** Infinity S8 星云视觉增强开关（1 = 增强，0 = 原版对照，默认 1）。 */
    const val PROP_S8_ENHANCED = "debug.hyperextreme.infinity_s8_enhanced"

    /** 渲染器是否真的已挂载并出帧（1 = 运行中，诊断用）。 */
    const val PROP_RENDERING = "debug.hyperextreme.infinity_rendering"

    /** miwallpaper → SystemUI 桌面翻页偏移桥：`<seq>,<x>,<y>,<xStep>,<yStep>`。 */
    const val PROP_OFFSET = "debug.hyperextreme.infinity_offset"

    /** miwallpaper → SystemUI 触摸快照桥：`<seq>,<gestureId>,<action>,<downX>,<downY>,<x>,<y>,<pressed>`。 */
    const val PROP_TOUCH = "debug.hyperextreme.infinity_touch"

    private val serialExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "he-infinity-flag").apply { isDaemon = true }
    }
    private val stateGeneration = AtomicLong(0L)

    private fun formatBrightness(active: Boolean, aodBrightness: Float): String =
        if (active && aodBrightness > 0.01f) {
            String.format(
                Locale.US,
                "%.2f",
                aodBrightness.coerceIn(
                    MaskPrefs.INFINITY_AOD_BRIGHTNESS_MIN,
                    MaskPrefs.INFINITY_AOD_BRIGHTNESS_MAX,
                ),
            )
        } else {
            "0"
        }

    fun push(
        active: Boolean,
        variant: Int = 0,
        dark: Boolean = false,
        gesture: Boolean = true,
        gyro: Boolean = true,
        aodBrightness: Float = 0f,
        starCount: Int = MaskPrefs.INFINITY_STAR_DEFAULT,
        s8Enhanced: Boolean = true,
    ) {
        stateGeneration.incrementAndGet()
        val brightStr = formatBrightness(active, aodBrightness)
        val normStars = MaskPrefs.normalizeInfinityStarCount(starCount)
        val script = "setprop $PROP_ACTIVE ${if (active) 1 else 0}; " +
            "setprop $PROP_VARIANT ${if (active) variant else 0}; " +
            "setprop $PROP_DARK ${if (dark) 1 else 0}; " +
            "setprop $PROP_GESTURE ${if (gesture) 1 else 0}; " +
            "setprop $PROP_GYRO ${if (gyro) 1 else 0}; " +
            "setprop $PROP_AOD_BRIGHTNESS $brightStr; " +
            "setprop $PROP_STAR_COUNT $normStars; " +
            "setprop $PROP_S8_ENHANCED ${if (s8Enhanced) 1 else 0}"
        serialExecutor.execute {
            val r = runCatching { RootShell.run(script) }.getOrNull()
            if (r == null || !r.ok) {
                android.util.Log.w(
                    "HyperExtreme",
                    "InfinityFlag: setprop 失败（${r?.output?.take(160) ?: "异常"}）",
                )
            }
        }
    }

    /**
     * 滑块 / 开关调参专用：仅提交选项属性，绝不重设 `PROP_ACTIVE`；
     * 在串行写入端核对代际与当前持久化激活款式，已停用或已换款时丢弃过期请求。
     */
    fun pushOptionsIfActive(
        ctx: Context,
        expectedVariant: Int,
        dark: Boolean,
        gesture: Boolean,
        gyro: Boolean,
        aodBrightness: Float,
        starCount: Int = MaskPrefs.INFINITY_STAR_DEFAULT,
        s8Enhanced: Boolean = true,
    ) {
        if (expectedVariant <= 0) return
        val app = ctx.applicationContext ?: ctx
        val gen = stateGeneration.get()
        val brightStr = formatBrightness(active = true, aodBrightness = aodBrightness)
        val normStars = MaskPrefs.normalizeInfinityStarCount(starCount)
        val script = "setprop $PROP_DARK ${if (dark) 1 else 0}; " +
            "setprop $PROP_GESTURE ${if (gesture) 1 else 0}; " +
            "setprop $PROP_GYRO ${if (gyro) 1 else 0}; " +
            "setprop $PROP_AOD_BRIGHTNESS $brightStr; " +
            "setprop $PROP_STAR_COUNT $normStars; " +
            "setprop $PROP_S8_ENHANCED ${if (s8Enhanced) 1 else 0}"
        serialExecutor.execute {
            if (gen != stateGeneration.get()) return@execute
            val persisted = runCatching { MaskPrefs(app).infinityActiveVariant }.getOrDefault(0)
            if (persisted != expectedVariant || persisted <= 0) return@execute
            val r = runCatching { RootShell.run(script) }.getOrNull()
            if (r == null || !r.ok) {
                android.util.Log.w(
                    "HyperExtreme",
                    "InfinityFlag: 同步选项失败（${r?.output?.take(160) ?: "异常"}）",
                )
            }
        }
    }

    internal fun pushRendering(on: Boolean) {
        serialExecutor.execute {
            runCatching { RootShell.run("setprop $PROP_RENDERING ${if (on) 1 else 0}") }
        }
    }
}
