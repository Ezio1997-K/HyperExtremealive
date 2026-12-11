package com.frederic22.hyperextreme.hook.alivedynamic

import android.content.Context
import android.view.SurfaceControl
import com.frederic22.hyperextreme.hook.HookRuntime

/**
 * Optional bridge to Xiaomi's MiuiWallpaperManager BBQ wallpaper parent.
 * MIUI classes are loaded reflectively so non-MIUI ROMs retain the existing leash path.
 */
internal object MiuiBbqSurfaceBridge {
    const val DESKTOP_WHICH = 1
    const val LOCK_WHICH = 2

    private const val MIUI_WALLPAPER_PACKAGE = "com.miui.miwallpaper"
    private val lock = Any()
    private val lastReported = HashMap<Int, String>()

    @Volatile private var managerClass: Class<*>? = null
    @Volatile private var manager: Any? = null

    fun getSurfaceControl(context: Context, which: Int): SurfaceControl? {
        if (which != DESKTOP_WHICH && which != LOCK_WHICH) return null
        return try {
            val managerPair = getManager(context)
            if (managerPair == null) {
                report(which, "manager init returned null")
                return null
            }
            val (klass, instance) = managerPair
            val method = klass.getMethod(
                "getMiuiWallpaperBbqSurfaceControl",
                Int::class.javaPrimitiveType,
            )
            val value = method.invoke(instance, which)
            val surface = value as? SurfaceControl
            if (surface == null) {
                report(which, "API returned ${value?.javaClass?.name ?: "null"}")
                return null
            }
            if (!surface.isValid) {
                report(which, "API returned invalid SurfaceControl: $surface")
                runCatching { surface.release() }
                return null
            }
            report(which, "acquired valid SurfaceControl: $surface")
            surface
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            report(which, "lookup failed: ${cause.javaClass.name}: ${cause.message}")
            null
        }
    }

    private fun report(which: Int, status: String) {
        val changed = synchronized(lock) {
            if (lastReported[which] == status) false else {
                lastReported[which] = status
                true
            }
        }
        if (changed) HookRuntime.log("ALIVE_DYN BBQ_DIAG which=$which $status")
    }

    fun signature(context: Context, which: Int): String? {
        val surface = getSurfaceControl(context, which) ?: return null
        return try {
            surface.toString().substringBefore("/@")
        } finally {
            runCatching { surface.release() }
        }
    }

    /**
     * 把原壁纸 BBQ 层设为透明 / 恢复。
     *
     * 用途：Alive 只是盖在「真壁纸」上的浮层，一旦浮层停画或被绕开（打开 App 过渡、
     * 最近任务模糊采样），就会露出底层原图 → 割裂。把原壁纸层 alpha 设 0，
     * 让合成与模糊只看到 Alive。
     *
     * 跨进程对该层设置 alpha 可能被 miwallpaper 刷新重置或直接拒绝，全部 try/catch；
     * 失败仅记日志，调用方按「未隐藏」原样回退，不影响既有链路。
     */
    fun setWallpaperAlpha(context: Context, which: Int, alpha: Float): Boolean {
        if (which != DESKTOP_WHICH && which != LOCK_WHICH) return false
        return try {
            val pair = getManager(context) ?: run {
                report(which, "setWallpaperAlpha: manager null")
                return false
            }
            val (klass, instance) = pair
            val method = klass.getMethod(
                "getMiuiWallpaperBbqSurfaceControl",
                Int::class.javaPrimitiveType,
            )
            val sc = method.invoke(instance, which) as? SurfaceControl
            if (sc == null || !sc.isValid) {
                report(which, "setWallpaperAlpha: invalid sc=$sc")
                runCatching { sc?.release() }
                return false
            }
            try {
                val tx = SurfaceControl.Transaction()
                tx.setAlpha(sc, alpha)
                tx.apply()
            } finally {
                runCatching { sc.release() }
            }
            report(which, "setWallpaperAlpha alpha=$alpha ok")
            true
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            report(which, "setWallpaperAlpha fail: ${cause.javaClass.name}: ${cause.message}")
            false
        }
    }

    private fun getManager(context: Context): Pair<Class<*>, Any>? {
        val cachedClass = managerClass
        val cachedManager = manager
        if (cachedClass != null && cachedManager != null) return cachedClass to cachedManager

        synchronized(lock) {
            val currentClass = managerClass
            val currentManager = manager
            if (currentClass != null && currentManager != null) return currentClass to currentManager

            val packageContext = context.createPackageContext(
                MIUI_WALLPAPER_PACKAGE,
                Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY,
            )
            val klass = packageContext.classLoader.loadClass(
                "com.miui.miwallpaper.MiuiWallpaperManager",
            )
            val instance = klass.getMethod("initSync", Context::class.java).invoke(null, context)
                ?: return null
            managerClass = klass
            manager = instance
            return klass to instance
        }
    }
}
