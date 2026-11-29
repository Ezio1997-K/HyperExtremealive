package com.frederic22.hyperextreme.vivo

import android.app.AppOpsManager
import android.app.WallpaperInfo
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.util.Log
import com.frederic22.hyperextreme.data.RootShell
import com.frederic22.hyperextreme.wallpaper.SpatialServiceMode

/**
 * 闪卡壁纸与液态壁纸共享的应用执行器（Stage 2A + 2B）：
 *
 * 1. 先原子落盘目标配置 `vivo_service_target.json`（失败直接显式报错，绝不静默吞异常）；
 * 2. 若 `VivoWallpaperService` 已在运行，直接发广播热切换预设与场景；
 * 3. 优先走 Root (`su 1000` + `app_process` + `IWallpaperManager#setWallpaperComponentChecked`)
 *    一步直设桌面与锁屏，绕过 HyperOS 4 上 `MIUIOP(10045)=ignore` 导致 `LiveWallpaperChange` 7ms 静默退出；
 * 4. 无 Root 或直设失败时，降级到系统动态壁纸预览页或动态壁纸列表页；
 * 5. 全链路异常均记录 `Log.e` 并返回明确原因供 UI Toast 展示，杜绝点击无反应。
 */
internal object VivoWallpaperApply {

    private const val TAG = "VivoWallpaperApply"
    private const val MIUI_OP_CHANGE_WALLPAPER = 10045

    sealed class Outcome {
        data object HotReloaded : Outcome()
        data object AppliedDirect : Outcome()
        data class OpenedPicker(val fallbackReason: String?) : Outcome()
        data class OpenedChooser(val fallbackReason: String?) : Outcome()
        data class Failed(val reason: String) : Outcome()
    }

    fun apply(ctx: Context, preset: VivoFlashPreset, aodBrightness: Float): Outcome {
        val app = ctx.applicationContext
        val writeErr = VivoPresetStore.writeServiceTarget(app, preset, aodBrightness).exceptionOrNull()
        if (writeErr != null) {
            val msg = "写入闪卡配置失败：${writeErr.message ?: writeErr.javaClass.simpleName}"
            Log.e(TAG, msg, writeErr)
            return Outcome.Failed(msg)
        }
        return activateService(ctx, app, "flash:${preset.id}")
    }

    fun applyLiquid(ctx: Context, preset: VivoLiquidPreset, aodBrightness: Float): Outcome {
        val app = ctx.applicationContext
        val writeErr = VivoPresetStore.writeLiquidServiceTarget(app, preset, aodBrightness).exceptionOrNull()
        if (writeErr != null) {
            val msg = "写入液态配置失败：${writeErr.message ?: writeErr.javaClass.simpleName}"
            Log.e(TAG, msg, writeErr)
            return Outcome.Failed(msg)
        }
        return activateService(ctx, app, "liquid:${preset.id}")
    }

    /**
     * 按侧精确停用 Vivo 壁纸服务（桌面/锁屏独立核对，仅清除归属 [VivoWallpaperService] 的一侧或双侧，
     * 清除成功并确认已退出后再删目标配置，不误清另一侧的非 Vivo 壁纸）。
     *
     * @return `true` 表示 Vivo 壁纸服务已彻底停止，`false` 表示仍在运行（保留目标配置）。
     */
    fun disableSideSpecific(ctx: Context): Boolean {
        val app = ctx.applicationContext
        val wm = WallpaperManager.getInstance(app)
        val pkg = app.packageName
        val cls = VivoWallpaperService::class.java.name
        fun isOurs(info: WallpaperInfo?): Boolean {
            val c = info?.component ?: return false
            return c.packageName == pkg && c.className == cls
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                val sysOurs = isOurs(wm.getWallpaperInfo(WallpaperManager.FLAG_SYSTEM))
                val lockOurs = isOurs(wm.getWallpaperInfo(WallpaperManager.FLAG_LOCK))
                var flags = 0
                if (sysOurs) flags = flags or WallpaperManager.FLAG_SYSTEM
                if (lockOurs) flags = flags or WallpaperManager.FLAG_LOCK
                if (flags != 0) {
                    wm.clear(flags)
                }
            } else {
                if (isOurs(wm.getWallpaperInfo())) {
                    wm.clear(WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK)
                }
            }
        }.onFailure {
            Log.e(TAG, "按侧停用 Vivo 壁纸失败：${it.message}", it)
        }
        val stillRunning = SpatialServiceMode.isRunning(app, VivoWallpaperService::class.java)
        if (!stillRunning) {
            VivoPresetStore.clearServiceTarget(app)
        }
        return !stillRunning
    }

    private fun activateService(ctx: Context, app: Context, label: String): Outcome {
        if (SpatialServiceMode.isRunning(app, VivoWallpaperService::class.java)) {
            Log.i(TAG, "VivoWallpaperService already running; hot-reloaded $label")
            return Outcome.HotReloaded
        }

        val rootResult = applyViaRoot(app)
        if (rootResult.isSuccess) {
            return Outcome.AppliedDirect
        }

        val rootErr = rootResult.exceptionOrNull()?.message
        Log.e(TAG, "Root 直设壁纸失败($label)，尝试降级到系统选择器：$rootErr")
        return openSystemFallback(ctx, app, rootErr)
    }

    private fun applyViaRoot(app: Context): Result<Unit> {
        val apkPath = app.applicationInfo?.sourceDir.orEmpty()
        if (apkPath.isEmpty()) {
            return Result.failure(IllegalStateException("无法获取应用 APK 路径"))
        }
        val userId = Process.myUid() / 100000
        val mainClass = VivoWallpaperSetter::class.java.name
        val serviceClass = VivoWallpaperService::class.java.name
        val innerCmd = "CLASSPATH=${shellQuote(apkPath)} app_process /system/bin " +
            "${shellQuote(mainClass)} ${shellQuote(app.packageName)} ${shellQuote(serviceClass)} $userId"
        val script = "if su 1000 -c true >/dev/null 2>&1; then " +
            "su 1000 -c ${shellQuote(innerCmd)}; " +
            "else su -M 1000 -c ${shellQuote(innerCmd)}; fi"

        Log.i(TAG, "Root 直设启动：pkg=${app.packageName}, service=$serviceClass, user=$userId")
        val res = RootShell.run(script, timeoutSeconds = 20L)
        val trimmed = res.output.trim()
        if (res.ok && trimmed.contains("VIVO_WALLPAPER_VERIFIED")) {
            Log.i(TAG, "Root 直设成功：$trimmed")
            return Result.success(Unit)
        }
        val detail = trimmed.lineSequence().lastOrNull { it.isNotBlank() } ?: "exit=${res.exitCode}"
        Log.e(TAG, "Root 直设返回失败：exit=${res.exitCode}, output=$trimmed")
        return Result.failure(IllegalStateException("Root 直设失败(exit=${res.exitCode}): $detail"))
    }

    private fun openSystemFallback(ctx: Context, app: Context, rootErr: String?): Outcome {
        val changeAllowed = isMiuiLiveWallpaperChangeAllowed(app)
        if (changeAllowed) {
            val changeIntent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
                .setClassName(
                    "com.android.wallpaper.livepicker",
                    "com.android.wallpaper.livepicker.LiveWallpaperChange",
                )
                .putExtra(
                    WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                    ComponentName(app, VivoWallpaperService::class.java),
                )
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val err = runCatching { ctx.startActivity(changeIntent) }.exceptionOrNull()
            if (err == null) {
                Log.i(TAG, "已降级拉起系统 LiveWallpaperChange 预览页")
                return Outcome.OpenedPicker(rootErr)
            }
            Log.e(TAG, "拉起 LiveWallpaperChange 失败：${err.message}", err)
        } else {
            Log.w(TAG, "检测到 MIUIOP($MIUI_OP_CHANGE_WALLPAPER) 未放行，跳过会秒退的 LiveWallpaperChange，改走动态壁纸列表页")
        }

        val chooserIntent = Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val chooserErr = runCatching { ctx.startActivity(chooserIntent) }.exceptionOrNull()
        if (chooserErr == null) {
            Log.i(TAG, "已降级拉起系统 ACTION_LIVE_WALLPAPER_CHOOSER 列表页")
            val reason = if (!changeAllowed && rootErr == null) {
                "系统限制第三方直达预览(MIUIOP 10045)"
            } else {
                rootErr
            }
            return Outcome.OpenedChooser(reason)
        }

        val finalMsg = buildString {
            if (!rootErr.isNullOrBlank()) {
                append(rootErr)
                append("；")
            }
            append("系统动态壁纸选择器拉起失败：")
            append(chooserErr.message ?: chooserErr.javaClass.simpleName)
        }
        Log.e(TAG, finalMsg, chooserErr)
        return Outcome.Failed(finalMsg)
    }

    private fun isMiuiLiveWallpaperChangeAllowed(app: Context): Boolean = runCatching {
        val aom = app.getSystemService(AppOpsManager::class.java) ?: return@runCatching true
        val method = AppOpsManager::class.java.getMethod(
            "checkOpNoThrow",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            String::class.java,
        )
        val mode = method.invoke(aom, MIUI_OP_CHANGE_WALLPAPER, Process.myUid(), app.packageName) as Int
        Log.i(TAG, "MIUIOP($MIUI_OP_CHANGE_WALLPAPER) mode=$mode")
        mode == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(true)

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"
}
