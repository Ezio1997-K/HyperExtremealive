package com.frederic22.hyperextreme.wallpaper

import android.app.WallpaperInfo
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.service.wallpaper.WallpaperService
import android.util.Log

/**
 * 「系统壁纸服务」模式的开关与状态查询（2026-10-30，v1.5.82）。
 *
 * ## 只走系统提供的路径
 *
 * 用户 2026-10-30 明确定的两条约束，本类严格照办：
 * * **设置**：`ACTION_CHANGE_LIVE_WALLPAPER` —— 拉起系统的动态壁纸预览页，由用户选
 *   "桌面 / 锁屏 / 同时"。我们无权也不能替用户选（`setWallpaperComponent` 是 @SystemApi）。
 * * **关闭**：`WallpaperManager.clear(FLAG_SYSTEM or FLAG_LOCK)` —— 公开 API、`SET_WALLPAPER`
 *   普通权限。结果是**恢复到系统默认壁纸**（不是用户原来那张 —— 第三方读不到原图，
 *   `getWallpaperFile` 需要 signature 级的 `READ_WALLPAPER_INTERNAL`）。
 *
 * 不碰隐藏 API、不碰 root。
 */
object SpatialServiceMode {

    private const val TAG = "SPATIAL_WP"

    /**
     * 壁纸服务运行态三态查询结果：
     * - [RUNNING]：确认桌面或锁屏至少一侧归属目标服务；
     * - [STOPPED]：明确确认目标服务在全部可校验侧均已停止；
     * - [UNKNOWN]：查询异常，或 API 33 无法独立校验锁屏归属（绝不折算为 STOPPED）。
     */
    internal enum class RunningState {
        RUNNING,
        STOPPED,
        UNKNOWN,
    }

    internal fun queryRunningState(
        sdkInt: Int,
        querySystem: () -> Boolean,
        queryLock: () -> Boolean,
    ): RunningState = runCatching {
        if (sdkInt >= 34) {
            if (querySystem() || queryLock()) RunningState.RUNNING else RunningState.STOPPED
        } else {
            // API 33 只能查桌面侧，无法独立确认锁屏侧是否已停止
            if (querySystem()) RunningState.RUNNING else RunningState.UNKNOWN
        }
    }.onFailure {
        runCatching { Log.w(TAG, "查询壁纸运行态失败：${it.javaClass.simpleName}: ${it.message}") }
    }.getOrDefault(RunningState.UNKNOWN)

    internal fun queryRunningState(
        ctx: Context,
        service: Class<out WallpaperService> = SpatialWallpaperService::class.java,
    ): RunningState {
        val app = ctx.applicationContext ?: ctx
        val wm = WallpaperManager.getInstance(app)
        val pkg = app.packageName
        val cls = service.name
        fun ours(info: WallpaperInfo?): Boolean {
            val c = info?.component ?: return false
            return c.packageName == pkg && c.className == cls
        }
        return queryRunningState(
            sdkInt = Build.VERSION.SDK_INT,
            querySystem = {
                if (Build.VERSION.SDK_INT >= 34) {
                    ours(wm.getWallpaperInfo(WallpaperManager.FLAG_SYSTEM))
                } else {
                    ours(wm.getWallpaperInfo())
                }
            },
            queryLock = {
                if (Build.VERSION.SDK_INT >= 34) {
                    ours(wm.getWallpaperInfo(WallpaperManager.FLAG_LOCK))
                } else {
                    false
                }
            },
        )
    }

    /**
     * 当前系统壁纸是不是我们的 service。
     *
     * **桌面和锁屏任一命中就算"运行中"**：用户在系统页可以选"仅桌面 / 仅锁屏 / 同时"，
     * 选"仅锁屏"时 `FLAG_SYSTEM` 还指着原来的壁纸，只查那一路会漏判 ⇒ UI 会以为没生效、
     * 又去点一次。带 `which` 的重载是 API 34，33 上退回无参（等价 FLAG_SYSTEM）。
     *
     * ⚠️ **判据必须比到 component 类名，不能只比包名**（2026-11-04）：现在有两个
     * `WallpaperService`（[SpatialWallpaperService] 与 [RasterWallpaperService]），
     * 包名相同 ⇒ 只比包名会让两套功能互相误判「我的服务正在跑」。
     *
     * @param service 要检查的服务类，默认空间壁纸那条
     */
    fun isRunning(
        ctx: Context,
        service: Class<out WallpaperService> = SpatialWallpaperService::class.java,
    ): Boolean = queryRunningState(ctx, service) == RunningState.RUNNING

    /**
     * 打开系统动态壁纸页 —— 目标**直达预览页**。
     *
     * ## HyperOS 上有两条路，各有各的门槛（2026-10-30 全部实测过）
     *
     * | 方案 | 目标 Activity | 能否被第三方启动 | 需要的参数 |
     * |---|---|---|---|
     * | **A（WE 用的）** | `LiveWallpaperChange` | ✅ **能**（它有 `intent-filter` ⇒ 对外可见） | `EXTRA_LIVE_WALLPAPER_COMPONENT`（ComponentName） |
     * | **B（系统列表页用的）** | `LiveWallpaperPreview` | ❌ **不能**（无 intent-filter ⇒ 第三方启动抛 `ActivityNotFoundException`） | `android.live_wallpaper.info`（WallpaperInfo） |
     *
     * ⇒ A 才是第三方唯一可用的直达路。B 只对 livepicker 自己有效（它的列表页点进去时用）。
     *
     * ## A 还有一道 AppOps 关
     *
     * `LiveWallpaperChange.withoutChangePermission()` 会查
     * `AppOpsManager.checkOpNoThrow(MIUIOP(10045), 调用方uid, 壁纸包名)`，
     * 不通过就 `finish()`（日志 `No permission to change wall paper`）。
     *
     * ✅ **新装 app 的 `MIUIOP(10045)` 默认就是 allow**（`appops get` 显示
     * `Default mode: allow`）⇒ **不需要任何授权**，免 root 也能直达（2026-10-30 实测）。
     *
     * ⚠️⚠️ **千万别用 `appops set <pkg> 10045 ...` 去"整理"它**：MIUI 的自定义 op 一旦有了
     * 记录（哪怕 set 成 `default`）就会变成**拒绝**状态 ⇒ 连 A 路都被拦，表现是
     * `ActivityNotFoundException` / 一闪而过。要清干净只能用 `appops reset <pkg>`
     * （会把该 uid 的全部 op 记录清回系统默认）。这个坑我踩过一次。
     *
     * ## WE 没有后门
     *
     * 反编译 `io.wallpaperengine.weclient`：`Util$Companion.callApplyWallpaper` 用的就是
     * **A 路**（`ACTION_CHANGE_LIVE_WALLPAPER` + `EXTRA_LIVE_WALLPAPER_COMPONENT`），
     * 代码里没有任何针对小米的特殊处理；它的 dex 里也**没有** `setWallpaperComponent`
     * （那个 API 要 signature 权限，第三方拿不到）⇒ 它只能靠系统页设置。
     * 差别只在 AppOps：WE 的 `MIUIOP(10045)` 是**显式 allow**，我们靠**系统默认 allow**。
     */
    fun openPicker(
        ctx: Context,
        service: Class<out WallpaperService> = SpatialWallpaperService::class.java,
    ) {
        val app = ctx.applicationContext ?: ctx
        // 一、A：WE 那条路（component + LiveWallpaperChange）—— 唯一第三方可直达的
        val a = runCatching {
            ctx.startActivity(
                Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
                    .setClassName(
                        "com.android.wallpaper.livepicker",
                        "com.android.wallpaper.livepicker.LiveWallpaperChange",
                    )
                    .putExtra(
                        WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                        ComponentName(app, service),
                    )
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            "A"
        }.onFailure {
            Log.w(TAG, "A 路失败：${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull()
        // 二、B：WallpaperInfo + LiveWallpaperPreview —— HyperOS 上第三方启动不了，
        //     保留是为了别的 ROM 上它可能是通的（系统列表页自己就是这么用的）。
        var b: String? = null
        if (a == null) {
            b = runCatching {
                val pm = app.packageManager
                val ri = pm.queryIntentServices(
                    Intent(WallpaperService.SERVICE_INTERFACE),
                    PackageManager.GET_META_DATA,
                ).firstOrNull {
                    // ⚠️ 必须连类名一起比：本包有两个 WallpaperService，只比包名会拿到另一个。
                    it.serviceInfo.packageName == app.packageName &&
                        it.serviceInfo.name == service.name
                } ?: error("查不到自己的壁纸 service（${service.name}）")
                ctx.startActivity(
                    Intent()
                        .setClassName(
                            "com.android.wallpaper.livepicker",
                            "com.android.wallpaper.livepicker.LiveWallpaperPreview",
                        )
                        .putExtra("android.live_wallpaper.info", WallpaperInfo(app, ri))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                "B"
            }.onFailure {
                Log.w(TAG, "B 路失败：${it.javaClass.simpleName}: ${it.message}")
            }.getOrNull()
        }
        // 三、兜底：动态壁纸列表页（实测永远可用，只是要多点一下）
        var c: String? = null
        if (a == null && b == null) {
            c = runCatching {
                ctx.startActivity(
                    Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                "C"
            }.onFailure {
                Log.w(TAG, "C 路失败：${it.javaClass.simpleName}: ${it.message}")
            }.getOrNull()
        }
        Log.i(TAG, "openPicker: A=$a B=$b C=$c")
    }

    internal fun computeClearFlagsForComponent(
        sysMatches: Boolean,
        lockMatches: Boolean,
    ): Int {
        var flags = 0
        if (sysMatches) flags = flags or WallpaperManager.FLAG_SYSTEM
        if (lockMatches) flags = flags or WallpaperManager.FLAG_LOCK
        return flags
    }

    /**
     * 准备并跳转：先把「要渲染哪张图」原子落盘，成功后才拉起系统页。
     *
     * 壁纸进程是独立进程，读不到 UI 侧的内存状态，只能靠 target 文件。
     * **先写文件再跳转** —— 用户从系统页返回时壁纸进程可能已经开始渲染了。
     *
     * @param service 目标壁纸服务（空间 / 光栅）
     * @param writeTarget 目标文件的原子写入方式（返回 `true` 才跳转）
     */
    fun enable(
        ctx: Context,
        key: String,
        service: Class<out WallpaperService> = SpatialWallpaperService::class.java,
        writeTarget: (Context, String) -> Boolean = { c, k -> SpatialServiceTarget.write(c, k) },
    ): Boolean {
        if (!writeTarget(ctx, key)) return false
        openPicker(ctx, service)
        return true
    }

    internal fun executeDisable(
        sdkInt: Int,
        querySystem: () -> Boolean,
        queryLock: () -> Boolean,
        clearFlags: (Int) -> Unit,
        clearTarget: () -> Unit,
    ): Boolean {
        val clearOk = runCatching {
            if (sdkInt >= 34) {
                val sysOurs = querySystem()
                val lockOurs = queryLock()
                val flags = computeClearFlagsForComponent(sysOurs, lockOurs)
                if (flags != 0) {
                    clearFlags(flags)
                }
            } else {
                // API 33 无法独立校验锁屏归属：只清除已确认归属的桌面侧（FLAG_SYSTEM），
                // 绝不盲目执行 clear(FLAG_SYSTEM or FLAG_LOCK) 误清锁屏壁纸。
                if (querySystem()) {
                    clearFlags(WallpaperManager.FLAG_SYSTEM)
                }
            }
            true
        }.onFailure {
            runCatching { Log.w(TAG, "clear 壁纸失败：${it.javaClass.simpleName}: ${it.message}") }
        }.getOrDefault(false)

        if (!clearOk) {
            return false
        }

        // 停用复查严格区分 STOPPED / RUNNING / UNKNOWN：
        // 仅在明确确认 STOPPED（API 34+ 双侧均非本服务且查询无异常）时才删 target 并返回成功；
        // API 33 因无法确认锁屏侧归属恒返回 UNKNOWN，保留 target 并中止需双侧确认的自动切换。
        val afterState = queryRunningState(sdkInt, querySystem, queryLock)
        if (afterState != RunningState.STOPPED) {
            return false
        }
        clearTarget()
        return true
    }

    /**
     * 按组件归属精准清除旧壁纸服务（仅清除该 [service] 实际占用的桌面/锁屏 flag，绝不误清另一侧）。
     *
     * 仅当清除成功且停用复查明确确认 [RunningState.STOPPED] 时，才清理对应的 target 文件并返回 `true`；
     * 若清除失败、服务仍在运行、查询异常或 API 33 无法确认锁屏侧归属，均保留原 target 并返回 `false`。
     */
    fun disable(
        ctx: Context,
        service: Class<out WallpaperService> = SpatialWallpaperService::class.java,
        clearTarget: (Context) -> Unit = { SpatialServiceTarget.clear(it) },
    ): Boolean {
        val app = ctx.applicationContext ?: ctx
        val wm = WallpaperManager.getInstance(app)
        val pkg = app.packageName
        val cls = service.name
        fun isOurs(info: WallpaperInfo?): Boolean {
            val c = info?.component ?: return false
            return c.packageName == pkg && c.className == cls
        }
        return executeDisable(
            sdkInt = Build.VERSION.SDK_INT,
            querySystem = {
                if (Build.VERSION.SDK_INT >= 34) {
                    isOurs(wm.getWallpaperInfo(WallpaperManager.FLAG_SYSTEM))
                } else {
                    isOurs(wm.getWallpaperInfo())
                }
            },
            queryLock = {
                if (Build.VERSION.SDK_INT >= 34) {
                    isOurs(wm.getWallpaperInfo(WallpaperManager.FLAG_LOCK))
                } else {
                    false
                }
            },
            clearFlags = { flags -> wm.clear(flags) },
            clearTarget = { clearTarget(app) },
        )
    }
}
