package com.frederic22.hyperextreme.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import java.util.concurrent.Executors

/**
 * Infinity 壁纸「关闭」与 MIUI 桌面滚动开关协同的唯一收口（与 [AliveControl] 同构）。
 *
 * 所有备份、启用与还原操作均在单线程串行执行；明确区分「原设置键不存在」状态（-1），
 * 关闭时删除该键，且仅在还原命令执行成功后才清除本地备份值。
 */
object InfinityControl {

    const val RESTART_DELAY_MS = 400L

    private const val KEY_LAUNCHER_SCROLL = "pref_key_wallpaper_screen_scrolled_span"

    /** 未记录备份。 */
    private const val BACKUP_NONE = Int.MIN_VALUE

    /** 原设置键在启用前不存在（关闭时应执行 `settings delete secure`）。 */
    private const val BACKUP_ABSENT = -1

    private val scrollExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "he-infinity-scroll-pref").apply { isDaemon = true }
    }

    /**
     * 关闭 Infinity 壁纸（幂等）。
     */
    fun disable(
        ctx: Context,
        toastText: String? = "Infinity壁纸已关闭",
        restartProcess: Boolean = true,
    ) {
        val app = ctx.applicationContext ?: ctx
        val prefs = MaskPrefs(app)
        if (prefs.infinityActiveVariant <= 0) return
        prefs.setInfinityActiveVariant(0)
        prefs.setInfinityWallpaperFp("")
        InfinityFlag.push(
            active = false,
            variant = 0,
            dark = prefs.infinityDark,
            gesture = prefs.infinityGesture,
            gyro = prefs.infinityGyro,
            aodBrightness = 0f,
        )
        syncLauncherScroll(app, enable = false)
        if (restartProcess) WallpaperProc.scheduleKill(RESTART_DELAY_MS)
        if (toastText != null) {
            if (Looper.myLooper() == null) {
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(app, toastText, Toast.LENGTH_LONG).show()
                }
            } else {
                Toast.makeText(app, toastText, Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * 仅在应用 Infinity 且开启桌面跟随期间临时开启 MIUI 桌面壁纸滚动开关，关闭时还原原值。
     * 串行执行，避免快速切换导致备份与还原乱序；仅在还原命令成功后才清除备份。
     */
    fun syncLauncherScroll(ctx: Context, enable: Boolean) {
        val app = ctx.applicationContext ?: ctx
        val prefs = MaskPrefs(app)
        scrollExecutor.execute {
            runCatching {
                if (enable) {
                    val getRes = RootShell.run("settings get secure $KEY_LAUNCHER_SCROLL")
                    if (!getRes.ok) return@runCatching
                    val raw = getRes.output.trim()
                    val absent = raw.isEmpty() || raw.equals("null", ignoreCase = true)
                    val cur = if (absent) null else raw.toIntOrNull()
                    if (prefs.infinityScrollBackup == BACKUP_NONE) {
                        when {
                            absent -> prefs.setInfinityScrollBackup(BACKUP_ABSENT)
                            cur != null -> prefs.setInfinityScrollBackup(cur)
                        }
                    }
                    if (cur != 1) {
                        RootShell.run("settings put secure $KEY_LAUNCHER_SCROLL 1")
                    }
                } else {
                    val prev = prefs.infinityScrollBackup
                    if (prev == BACKUP_NONE) return@runCatching
                    val ok = when {
                        prev == BACKUP_ABSENT ->
                            RootShell.run("settings delete secure $KEY_LAUNCHER_SCROLL").ok
                        prev != 1 ->
                            RootShell.run("settings put secure $KEY_LAUNCHER_SCROLL $prev").ok
                        else -> true
                    }
                    if (ok) {
                        prefs.setInfinityScrollBackup(BACKUP_NONE)
                    }
                }
            }
        }
    }
}
