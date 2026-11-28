package com.frederic22.hyperextreme.data

import java.util.Locale
import java.util.concurrent.Executors

/**
 * Alive 动态壁纸跨进程状态属性（与 [AliveFlag] / [InfinityFlag] / [SpatialFlag] / [RasterFlag] 完全隔离）。
 *
 * 所有写入均通过单线程串行队列提交，避免快速「应用 → 关闭」并发 `setprop` 乱序。
 */
object AliveDynamicFlag {

    /** 1 = 生效，0 = 关闭。 */
    const val PROP_ACTIVE = "debug.hyperextreme.adyn_active"

    /** 当前生效动态样式编号（4 / 201 / 401；关闭时为 0）。 */
    const val PROP_VARIANT = "debug.hyperextreme.adyn_variant"

    /** 1 = 深色外观，0 = 浅色外观。 */
    const val PROP_DARK = "debug.hyperextreme.adyn_dark"

    /** 1 = 桌面保持锁屏态（Cosmic / Bubble），0 = 正常三态展开。 */
    const val PROP_KEEP_LOCK = "debug.hyperextreme.adyn_keep_lock"

    /** 1 = 持续流动，0 = 转场/交互结束后自动停帧省电。 */
    const val PROP_CONTINUOUS = "debug.hyperextreme.adyn_continuous"

    /** Alive 动态壁纸专属息屏曝光倍率（"0" = 跟随系统；"0.25" ~ "5.00" = 自定义曝光倍率）。 */
    const val PROP_AOD_BRIGHTNESS = "debug.hyperextreme.adyn_aod_brightness"

    /** 渲染器是否已挂载并出帧（1 = 运行中，诊断用）。 */
    const val PROP_RENDERING = "debug.hyperextreme.adyn_rendering"

    private val serialExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "he-adyn-flag").apply { isDaemon = true }
    }

    fun push(
        active: Boolean,
        variant: Int = 0,
        dark: Boolean = false,
        keepLock: Boolean = false,
        continuous: Boolean = true,
        aodBrightness: Float = 0f,
    ) {
        val brightStr = if (active && aodBrightness > 0.01f) {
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
        val script = "setprop $PROP_ACTIVE ${if (active) 1 else 0}; " +
            "setprop $PROP_VARIANT ${if (active) variant else 0}; " +
            "setprop $PROP_DARK ${if (dark) 1 else 0}; " +
            "setprop $PROP_KEEP_LOCK ${if (keepLock) 1 else 0}; " +
            "setprop $PROP_CONTINUOUS ${if (continuous) 1 else 0}; " +
            "setprop $PROP_AOD_BRIGHTNESS $brightStr"
        serialExecutor.execute {
            val r = runCatching { RootShell.run(script) }.getOrNull()
            if (r == null || !r.ok) {
                android.util.Log.w(
                    "HyperExtreme",
                    "AliveDynamicFlag: setprop 失败（${r?.output?.take(160) ?: "异常"}）",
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
