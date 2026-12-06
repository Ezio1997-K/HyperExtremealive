package com.frederic22.hyperextreme.data

import android.content.Context
import android.provider.Settings
import android.util.Log
import com.frederic22.hyperextreme.screenoff.ScreenOffPrefs

/**
 * 依赖 AOD 的壁纸（Alive 照片 / Alive 动态 / Infinity）应用前置 AOD 检测与自动恢复工具。
 *
 * 1. 先停用熄屏特效（[ScreenOffPrefs.disableIfEnabled]），解除 `ScreenOffBridge` 的纯内存 AOD 抑制；
 * 2. 读取 `Settings.Secure` 的 `doze_always_on`（[AodState.KEY_ENABLED]）：
 *    - 若已为 `1`，不重复写入；
 *    - 若未开启，通过 [RootShell] 自动恢复 `doze_always_on = 1`（若 HyperOS `aod_mode_user_set == 0` 一并恢复为 `1`），
 *      并打印恢复前后键值日志供真机核查。
 */
internal object AodGuard {

    private const val TAG = "MaskSwapHook"

    /** HyperOS / MIUI 息屏显示用户开关标记键（仅在检测到明确为 0 时随总开关一并恢复）。 */
    internal const val KEY_AOD_USER_SET = "aod_mode_user_set"

    /** HyperOS / MIUI 息屏显示模式键（只读快照，绝不擅自修改用户档位）。 */
    internal const val KEY_AOD_SHOW_STYLE = "aod_show_style"

    data class EnsureResult(
        val enabled: Boolean,
        val autoRestored: Boolean,
        val screenOffDisabled: Boolean,
        val beforeDozeAlwaysOn: Int,
        val afterDozeAlwaysOn: Int,
        val beforeUserSet: Int,
        val afterUserSet: Int,
        val fullScreenAodOn: Int = -1,
        val aodShowStyle: Int = -1,
        val readError: Boolean = false,
    )

    /**
     * 建议在 IO 线程调用（未开启时涉及 `RootShell.run` 写系统设置）。
     *
     * 默认 [disableScreenOffNow] = `false`：仅校验/恢复系统 AOD，待调用方确认冲突停用全部成功、
     * 真正落盘应用新壁纸时再关闭旧熄屏特效，避免应用失败时误停用户原有的熄屏特效。
     */
    fun ensureAodEnabled(
        ctx: Context,
        disableScreenOffNow: Boolean = false,
    ): EnsureResult {
        val app = ctx.applicationContext ?: ctx
        val result = evaluateAndRestore(
            disableScreenOff = if (disableScreenOffNow) {
                { ScreenOffPrefs.disableIfEnabledUnlessCompat(app) }
            } else {
                null
            },
            readDoze = { readSecureIntDistinguishError(app, AodState.KEY_ENABLED, missingDefault = 0) },
            readUserSet = { readSecureIntDistinguishError(app, KEY_AOD_USER_SET, missingDefault = -1) },
            readFullScreen = { readSecureIntDistinguishError(app, AodState.KEY_FULL_SCREEN, missingDefault = -1) ?: -1 },
            readShowStyle = { readSecureIntDistinguishError(app, KEY_AOD_SHOW_STYLE, missingDefault = -1) ?: -1 },
            runRoot = { cmd -> runCatching { RootShell.run(cmd).ok }.getOrDefault(false) },
        )
        Log.w(
            TAG,
            "AodGuard: ensureAodEnabled enabled=${result.enabled} autoRestored=${result.autoRestored} " +
                "readError=${result.readError} screenOffDisabled=${result.screenOffDisabled} " +
                "${AodState.KEY_ENABLED}=${result.beforeDozeAlwaysOn}->${result.afterDozeAlwaysOn} " +
                "$KEY_AOD_USER_SET=${result.beforeUserSet}->${result.afterUserSet} " +
                "${AodState.KEY_FULL_SCREEN}=${result.fullScreenAodOn} " +
                "$KEY_AOD_SHOW_STYLE=${result.aodShowStyle}",
        )
        return result
    }

    internal fun evaluateAndRestore(
        disableScreenOff: (() -> Boolean)? = null,
        readDoze: () -> Int?,
        readUserSet: () -> Int?,
        runRoot: (String) -> Boolean,
        readFullScreen: () -> Int = { -1 },
        readShowStyle: () -> Int = { -1 },
    ): EnsureResult {
        val beforeDoze = readDoze()
        val beforeUserSet = readUserSet()
        val fullScreenOn = readFullScreen()
        val showStyle = readShowStyle()
        // 区分「读取到已关闭(0)」与「读取异常(null)」：读取异常绝不以 0 兜底盲写系统设置，也不停用旧熄屏特效。
        if (beforeDoze == null) {
            return EnsureResult(
                enabled = false,
                autoRestored = false,
                screenOffDisabled = false,
                beforeDozeAlwaysOn = -1,
                afterDozeAlwaysOn = -1,
                beforeUserSet = beforeUserSet ?: -1,
                afterUserSet = beforeUserSet ?: -1,
                fullScreenAodOn = fullScreenOn,
                aodShowStyle = showStyle,
                readError = true,
            )
        }
        if (beforeDoze == 1) {
            val screenOffDisabled = disableScreenOff?.invoke() ?: false
            return EnsureResult(
                enabled = true,
                autoRestored = false,
                screenOffDisabled = screenOffDisabled,
                beforeDozeAlwaysOn = beforeDoze,
                afterDozeAlwaysOn = beforeDoze,
                beforeUserSet = beforeUserSet ?: -1,
                afterUserSet = beforeUserSet ?: -1,
                fullScreenAodOn = fullScreenOn,
                aodShowStyle = showStyle,
            )
        }
        val script = buildString {
            append("settings put --user current secure ").append(AodState.KEY_ENABLED).append(" 1")
            if (beforeUserSet == 0) {
                append("; settings put --user current secure ").append(KEY_AOD_USER_SET).append(" 1")
            }
        }
        runRoot(script)
        val afterDoze = readDoze()
        val afterUserSet = readUserSet()
        val ok = afterDoze == 1
        // 仅在确认 AOD 可用后才停用旧熄屏特效
        val screenOffDisabled = if (ok) (disableScreenOff?.invoke() ?: false) else false
        return EnsureResult(
            enabled = ok,
            autoRestored = ok,
            screenOffDisabled = screenOffDisabled,
            beforeDozeAlwaysOn = beforeDoze,
            afterDozeAlwaysOn = afterDoze ?: -1,
            beforeUserSet = beforeUserSet ?: -1,
            afterUserSet = afterUserSet ?: -1,
            fullScreenAodOn = fullScreenOn,
            aodShowStyle = showStyle,
            readError = afterDoze == null,
        )
    }

    /**
     * 读取 `Settings.Secure` 整型键值：
     * - 键不存在（[Settings.SettingNotFoundException]）返回 [missingDefault]；
     * - 读取过程中抛出权限/IPC/运行时异常返回 `null`，供上层区分「读取异常」与「读取到 0」。
     */
    private fun readSecureIntDistinguishError(
        ctx: Context,
        key: String,
        missingDefault: Int,
    ): Int? = try {
        Settings.Secure.getInt(ctx.contentResolver, key)
    } catch (_: Settings.SettingNotFoundException) {
        missingDefault
    } catch (t: Throwable) {
        Log.w(TAG, "AodGuard: 读取 secure.$key 异常：${t.javaClass.simpleName}: ${t.message}")
        null
    }
}
