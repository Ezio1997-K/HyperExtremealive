package com.frederic22.hyperextreme.hook.infinity

import com.frederic22.hyperextreme.hook.HookRuntime
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Infinity 专属 AOD 亮度遮罩钩子（仅作用于 `com.android.systemui`，不碰 `system_server` / 全局显示电源）。
 *
 * 拦截 `DozeServiceHost#setAodDimmingScrim(float)`：
 * * 仅当 [InfinityRenderer.isRunning] 且 [InfinityRenderer.hasCustomAodBrightness] 同时成立时介入；
 * * 仅在 `0f < scrim < 1f`（系统原生半透明 AOD 压暗遮罩）时将其置为 `0f`，把画面亮度控制权交给
 *   [InfinityAodExposure]；
 * * 完整放行 `scrim >= 1f`（距离传感器/口袋防误触全黑）与 `scrim <= 0f`，以及任何非 Infinity 场景。
 */
internal object InfinityAodScrim {

    private const val CLS_DOZE_HOST = "com.android.systemui.statusbar.phone.DozeServiceHost"
    private const val METHOD_SET_SCRIM = "setAodDimmingScrim"

    private val loggedOnce = AtomicBoolean(false)

    fun install(module: XposedModule, loader: ClassLoader): Boolean {
        val cls = runCatching { Class.forName(CLS_DOZE_HOST, false, loader) }.getOrNull()
        if (cls == null) {
            HookRuntime.log("INFINITY-AOD遮罩 未找到 $CLS_DOZE_HOST")
            return false
        }
        val methods = cls.declaredMethods.filter { m ->
            m.name == METHOD_SET_SCRIM &&
                m.parameterTypes.size == 1 &&
                (m.parameterTypes[0] == Float::class.javaPrimitiveType ||
                    m.parameterTypes[0] == java.lang.Float::class.java)
        }
        if (methods.isEmpty()) {
            HookRuntime.log("INFINITY-AOD遮罩 未找到 $CLS_DOZE_HOST#$METHOD_SET_SCRIM(float)")
            return false
        }
        var hooked = 0
        for (method in methods) {
            runCatching {
                method.isAccessible = true
                module.hook(method).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val musicCoverRaw = com.frederic22.hyperextreme.hook.Coexist.musicCoverOn ||
                            com.frederic22.hyperextreme.hook.Coexist.isCoverActiveRaw()
                        val customOn = (InfinityRenderer.isRunning() &&
                            InfinityRenderer.isMountAttached() &&
                            InfinityRenderer.hasCustomAodBrightness() &&
                            !musicCoverRaw &&
                            !InfinityRenderer.isMusicYielded()) ||
                            (com.frederic22.hyperextreme.hook.alivedynamic.AliveDynamicRenderer.isRunning() &&
                                com.frederic22.hyperextreme.hook.alivedynamic.AliveDynamicRenderer.isMountAttached() &&
                                com.frederic22.hyperextreme.hook.alivedynamic.AliveDynamicRenderer.hasCustomAodBrightness() &&
                                !musicCoverRaw &&
                                !com.frederic22.hyperextreme.hook.alivedynamic.AliveDynamicRenderer.isMusicYielded())
                        if (!customOn) {
                            return chain.proceed()
                        }
                        val args = chain.getArgs()
                        val idx = args.indexOfFirst { it is Float }
                        if (idx < 0) return chain.proceed()
                        val scrim = args[idx] as Float
                        // 放行 proximity/全黑遮罩（>= 1f）与已清零状态（<= 0f）
                        if (!scrim.isFinite() || scrim <= 0f || scrim >= 1f) {
                            return chain.proceed()
                        }
                        if (loggedOnce.compareAndSet(false, true)) {
                            HookRuntime.log(
                                "INFINITY-AOD遮罩 命中 setAodDimmingScrim(${"%.2f".format(scrim)}) → 0.00",
                            )
                        }
                        val replaced = args.toMutableList()
                        replaced[idx] = 0f
                        return chain.proceed(replaced.toTypedArray())
                    }
                })
                hooked++
            }.onFailure {
                HookRuntime.log("INFINITY-AOD遮罩 hook 失败：${it.message}")
            }
        }
        return hooked > 0
    }
}
