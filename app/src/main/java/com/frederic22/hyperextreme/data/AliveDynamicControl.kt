package com.frederic22.hyperextreme.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast

/**
 * Alive 动态壁纸「关闭」唯一收口（与 [AliveControl] / [InfinityControl] 同构）。
 */
object AliveDynamicControl {

    const val RESTART_DELAY_MS = 400L

    /** 关闭 Alive 动态壁纸（幂等）。 */
    fun disable(
        ctx: Context,
        toastText: String? = "Alive动态壁纸已关闭",
        restartProcess: Boolean = true,
    ) {
        val app = ctx.applicationContext ?: ctx
        val prefs = MaskPrefs(app)
        if (prefs.adynActiveVariant <= 0) return
        prefs.setAdynActiveVariant(0)
        prefs.setAdynWallpaperFp("")
        AliveDynamicFlag.push(
            active = false,
            variant = 0,
            dark = prefs.adynDark,
            keepLock = prefs.adynKeepLock,
            continuous = prefs.adynContinuous,
            aodBrightness = 0f,
        )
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
}
