package com.frederic22.hyperextreme.hook.vivo

import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import com.frederic22.hyperextreme.BuildConfig
import com.frederic22.hyperextreme.hook.Coexist
import com.frederic22.hyperextreme.hook.HookRuntime
import com.frederic22.hyperextreme.vivo.VivoPresetStore
import com.frederic22.hyperextreme.vivo.VivoWallpaperService
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 独立于现有 3 条壁纸链的 Vivo 壁纸 SystemUI 轻量桥接：
 * 1. 订阅 [Coexist] 音乐锁屏状态翻转，并响应 `:vivo_wallpaper` 启动时的初始状态查询，
 *    通过受签名权限保护的前台广播双向同步音乐封面让路态；
 * 2. 独立门控 `DozeServiceHost#setAodDimmingScrim(float)`：仅当锁屏承载 Engine 上报激活且开启了
 *    自定义息屏亮度、且当前未处于音乐锁屏让路（含 `isCoverActiveRaw()` 首帧门控）时置 `0f`；
 * 3. 对 `(processGen, snapshotSeq)` 做防倒退校验，并在注册 Receiver 后主动请求一次初始同步快照；
 * 4. 仅当当前生效壁纸精确为本模块 [VivoWallpaperService] 时，放行
 *    `MiuiKeyguardWallPaperManager#isMiuiWallpaperComponentUsing()` 返回 `true`，
 *    防止重启 SystemUI 时 `MiuiFullAodManager` 判定 `reason=4` 将 `full_screen_aod_on` 强制关闭。
 */
internal object VivoCoexistBridge {

    private const val LOG_TAG = "MaskSwapHook"
    private const val MODULE_PACKAGE = BuildConfig.APPLICATION_ID
    private const val VIVO_WALLPAPER_SERVICE_CLASS = "com.frederic22.hyperextreme.vivo.VivoWallpaperService"
    private const val CLS_DOZE_HOST = "com.android.systemui.statusbar.phone.DozeServiceHost"
    private const val METHOD_SET_SCRIM = "setAodDimmingScrim"
    private const val CLS_KEYGUARD_WP_MGR = "com.android.keyguard.wallpaper.MiuiKeyguardWallPaperManager"
    private const val METHOD_IS_MIUI_WP_USING = "isMiuiWallpaperComponentUsing"

    internal fun isModuleVivoWallpaperComponent(packageName: String?, className: String?): Boolean =
        packageName == MODULE_PACKAGE && className == VIVO_WALLPAPER_SERVICE_CLASS

    private fun isUsingModuleVivoWallpaper(): Boolean {
        val ctx = HookRuntime.appContext() ?: return false
        val wm = runCatching { ctx.getSystemService(WallpaperManager::class.java) }.getOrNull() ?: return false
        if (Build.VERSION.SDK_INT >= 34) {
            val lockComp = runCatching { wm.getWallpaperInfo(WallpaperManager.FLAG_LOCK)?.component }.getOrNull()
            if (isModuleVivoWallpaperComponent(lockComp?.packageName, lockComp?.className)) {
                return true
            }
        }
        val sysComp = runCatching { wm.wallpaperInfo?.component }.getOrNull()
        return isModuleVivoWallpaperComponent(sysComp?.packageName, sysComp?.className)
    }

    private val installed = AtomicBoolean(false)
    private val receiverRegistered = AtomicBoolean(false)
    private val stateLock = Any()

    @Volatile private var vivoAodActive = false
    @Volatile private var vivoAodBrightness = 0f
    private var lastProcessGen = Long.MIN_VALUE
    private var lastSnapshotSeq = Long.MIN_VALUE

    private fun isTrustedModuleSender(rx: BroadcastReceiver): Boolean {
        if (Build.VERSION.SDK_INT < 34) return true
        val pkg = runCatching { rx.sentFromPackage }.getOrNull()
        return pkg == MODULE_PACKAGE
    }

    private fun pushCoexistState() {
        val ctx = HookRuntime.appContext() ?: return
        val on = Coexist.musicCoverOn || Coexist.isCoverActiveRaw()
        runCatching {
            VivoPresetStore.sendBridgeBroadcast(
                ctx,
                Intent(VivoPresetStore.ACTION_VIVO_COEXIST)
                    .setPackage(MODULE_PACKAGE)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra(VivoPresetStore.EXTRA_MUSIC_COVER, on),
            )
        }
    }

    private fun requestInitialSync(ctx: Context) {
        runCatching {
            VivoPresetStore.sendBridgeBroadcast(
                ctx,
                Intent(VivoPresetStore.ACTION_VIVO_SYNC_REQUEST)
                    .setPackage(MODULE_PACKAGE)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
            )
        }
    }

    private fun ensureReceiverRegistered() {
        if (receiverRegistered.get()) return
        val ctx = HookRuntime.appContext() ?: return
        if (!receiverRegistered.compareAndSet(false, true)) return
        runCatching {
            val rx = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (!isTrustedModuleSender(this)) return
                    when (intent?.action) {
                        VivoPresetStore.ACTION_VIVO_AOD_CONFIG -> {
                            val gen = intent.getLongExtra(VivoPresetStore.EXTRA_PROCESS_GEN, 0L)
                            val seq = intent.getLongExtra(VivoPresetStore.EXTRA_SNAPSHOT_SEQ, 0L)
                            synchronized(stateLock) {
                                if (gen < lastProcessGen || (gen == lastProcessGen && seq < lastSnapshotSeq)) {
                                    return
                                }
                                lastProcessGen = gen
                                lastSnapshotSeq = seq
                                vivoAodActive = intent.getBooleanExtra(VivoPresetStore.EXTRA_VIVO_AOD_ACTIVE, false)
                                vivoAodBrightness = intent.getFloatExtra(VivoPresetStore.EXTRA_VIVO_AOD_BRIGHTNESS, 0f)
                            }
                        }
                        VivoPresetStore.ACTION_VIVO_COEXIST_QUERY -> {
                            pushCoexistState()
                        }
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(VivoPresetStore.ACTION_VIVO_AOD_CONFIG)
                addAction(VivoPresetStore.ACTION_VIVO_COEXIST_QUERY)
            }
            ctx.registerReceiver(
                rx,
                filter,
                VivoPresetStore.PERM_VIVO_BRIDGE,
                null,
                Context.RECEIVER_EXPORTED,
            )
            // 双方就绪后主动双向同步当前快照，避免 SystemUI 重启或音乐封面已开时新建 Engine 丢状态
            pushCoexistState()
            requestInitialSync(ctx)
        }.onFailure {
            receiverRegistered.set(false)
            HookRuntime.log("VIVO_COEXIST 注册配置广播失败：${it.message}")
        }
    }

    fun onApplicationReady() {
        ensureReceiverRegistered()
    }

    fun install(module: XposedModule, loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return

        Coexist.addListener {
            ensureReceiverRegistered()
            pushCoexistState()
        }

        ensureReceiverRegistered()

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

        // 防止 SystemUI 重启后 MiuiFullAodManager 因第三方动态壁纸判定 reason=4 关闭全屏 AOD：
        // 仅当系统当前生效壁纸精确为本模块 VivoWallpaperService 时放行 isMiuiWallpaperComponentUsing() 返回 true。
        runCatching {
            val wpMgrCls = Class.forName(CLS_KEYGUARD_WP_MGR, false, loader)
            val m = wpMgrCls.declaredMethods.firstOrNull {
                it.name == METHOD_IS_MIUI_WP_USING && it.parameterCount == 0
            }
            if (m != null) {
                m.isAccessible = true
                module.hook(m).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val original = chain.proceed()
                        if (original == true) return true
                        if (isUsingModuleVivoWallpaper()) return true
                        return original
                    }
                })
                Log.w(LOG_TAG, "VIVO_COEXIST: 已挂接 isMiuiWallpaperComponentUsing（防止重启 SystemUI 关闭全屏 AOD）")
                HookRuntime.log("VIVO_COEXIST: 已挂接 isMiuiWallpaperComponentUsing（防止重启 SystemUI 关闭全屏 AOD）")
            }
        }.onFailure {
            HookRuntime.log("VIVO_COEXIST 全屏 AOD 壁纸组件兼容钩子跳过：${it.message}")
        }
    }
}
