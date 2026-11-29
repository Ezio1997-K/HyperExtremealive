package com.frederic22.hyperextreme.hook.vivo

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import com.frederic22.hyperextreme.hook.Coexist
import com.frederic22.hyperextreme.hook.HookRuntime
import com.frederic22.hyperextreme.vivo.VivoPresetStore
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 独立于现有 3 条壁纸链的 Vivo 壁纸 SystemUI 轻量桥接：
 * 1. 订阅 [Coexist] 音乐锁屏状态翻转，向模块 `:vivo_wallpaper` 进程发送显式广播，
 *    让闪卡/液态壁纸在音乐锁屏期间自动暂停陀螺仪与渲染动画；
 * 2. 独立门控 `DozeServiceHost#setAodDimmingScrim(float)`：仅当 Vivo 壁纸激活且开启了
 *    自定义息屏亮度、且当前未处于音乐锁屏让路时置 `0f`，零改动现有 `InfinityAodScrim`。
 */
internal object VivoCoexistBridge {

    private const val MODULE_PACKAGE = "com.frederic22.hyperextreme"
    private const val CLS_DOZE_HOST = "com.android.systemui.statusbar.phone.DozeServiceHost"
    private const val METHOD_SET_SCRIM = "setAodDimmingScrim"

    private val installed = AtomicBoolean(false)
    private val receiverRegistered = AtomicBoolean(false)
    @Volatile private var vivoAodActive = false
    @Volatile private var vivoAodBrightness = 0f

    private fun ensureReceiverRegistered() {
        if (receiverRegistered.get()) return
        val ctx = HookRuntime.appContext() ?: return
        if (!receiverRegistered.compareAndSet(false, true)) return
        runCatching {
            val rx = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action != VivoPresetStore.ACTION_VIVO_AOD_CONFIG) return
                    vivoAodActive = intent.getBooleanExtra(VivoPresetStore.EXTRA_VIVO_AOD_ACTIVE, false)
                    vivoAodBrightness = intent.getFloatExtra(VivoPresetStore.EXTRA_VIVO_AOD_BRIGHTNESS, 0f)
                }
            }
            ctx.registerReceiver(
                rx,
                IntentFilter(VivoPresetStore.ACTION_VIVO_AOD_CONFIG),
                Context.RECEIVER_EXPORTED,
            )
        }.onFailure {
            receiverRegistered.set(false)
            HookRuntime.log("VIVO_COEXIST 注册配置广播失败：${it.message}")
        }
    }

    fun install(module: XposedModule, loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return

        // 1. Coexist 音乐锁屏状态 → 显式广播同步至 `:vivo_wallpaper`
        Coexist.addListener {
            ensureReceiverRegistered()
            val ctx = HookRuntime.appContext() ?: return@addListener
            val on = Coexist.musicCoverOn || Coexist.isCoverActiveRaw()
            runCatching {
                ctx.sendBroadcast(
                    Intent(VivoPresetStore.ACTION_VIVO_COEXIST)
                        .setPackage(MODULE_PACKAGE)
                        .putExtra(VivoPresetStore.EXTRA_MUSIC_COVER, on),
                )
            }
        }

        // 2. 接收模块侧同步的 Vivo 自定义息屏亮度配置（冷启动时 appContext 可能尚未就绪，后续钩子也会惰性补注）
        ensureReceiverRegistered()

        // 3. 仅当 Vivo 开启自定义息屏亮度且非音乐让路时放开系统半透明 AOD 压暗遮罩
        runCatching {
            val cls = Class.forName(CLS_DOZE_HOST, false, loader)
            val methods = cls.declaredMethods.filter { m ->
                m.name == METHOD_SET_SCRIM &&
                    m.parameterTypes.size == 1 &&
                    (m.parameterTypes[0] == Float::class.javaPrimitiveType ||
                        m.parameterTypes[0] == java.lang.Float::class.java)
            }
            for (method in methods) {
                method.isAccessible = true
                module.hook(method).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        ensureReceiverRegistered()
                        val customOn = vivoAodActive &&
                            vivoAodBrightness > 0.01f &&
                            !Coexist.musicCoverOn &&
                            !Coexist.isCoverActiveRaw()
                        if (!customOn) return chain.proceed()
                        val args = chain.getArgs()
                        val idx = args.indexOfFirst { it is Float }
                        if (idx < 0) return chain.proceed()
                        val scrim = args[idx] as Float
                        if (!scrim.isFinite() || scrim <= 0f || scrim >= 1f) return chain.proceed()
                        val replaced = args.toMutableList()
                        replaced[idx] = 0f
                        return chain.proceed(replaced.toTypedArray())
                    }
                })
            }
        }.onFailure {
            HookRuntime.log("VIVO_COEXIST AOD 遮罩钩子跳过：${it.message}")
        }
    }
}
