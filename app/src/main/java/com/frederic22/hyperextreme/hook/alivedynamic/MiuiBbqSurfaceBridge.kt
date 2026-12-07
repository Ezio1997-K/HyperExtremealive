package com.frederic22.hyperextreme.hook.alivedynamic

import android.content.Context
import android.view.SurfaceControl

/**
 * Optional bridge to Xiaomi's MiuiWallpaperManager BBQ wallpaper parent.
 * MIUI classes are loaded reflectively so non-MIUI ROMs retain the existing leash path.
 */
internal object MiuiBbqSurfaceBridge {
    const val DESKTOP_WHICH = 1
    const val LOCK_WHICH = 2

    private const val MIUI_WALLPAPER_PACKAGE = "com.miui.miwallpaper"
    private val lock = Any()

    @Volatile private var managerClass: Class<*>? = null
    @Volatile private var manager: Any? = null

    fun getSurfaceControl(context: Context, which: Int): SurfaceControl? {
        if (which != DESKTOP_WHICH && which != LOCK_WHICH) return null
        return try {
            val (klass, instance) = getManager(context) ?: return null
            val method = klass.getMethod(
                "getMiuiWallpaperBbqSurfaceControl",
                Int::class.javaPrimitiveType,
            )
            val surface = method.invoke(instance, which) as? SurfaceControl ?: return null
            if (!surface.isValid) {
                runCatching { surface.release() }
                return null
            }
            surface
        } catch (_: Throwable) {
            null
        }
    }

    fun signature(context: Context, which: Int): String? {
        val surface = getSurfaceControl(context, which) ?: return null
        return try {
            surface.toString().substringBefore("/@")
        } finally {
            runCatching { surface.release() }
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
