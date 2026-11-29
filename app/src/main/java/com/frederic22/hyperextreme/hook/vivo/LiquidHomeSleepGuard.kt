package com.frederic22.hyperextreme.hook.vivo

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import com.frederic22.hyperextreme.BuildConfig
import com.frederic22.hyperextreme.hook.HookRuntime
import com.frederic22.hyperextreme.hook.KeyguardContentGate
import com.frederic22.hyperextreme.vivo.VivoPresetStore
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 液态壁纸桌面防双击息屏误触桥接（独立模块，零影响现有 3 条壁纸链）：
 *
 * - 动态定位 `ToggleManagerController` 内部承载 `action_TRIGGER_TOGGLE` 的 `BroadcastReceiver` 实现类（不硬编码 `$1`）；
 * - 未启用液态壁纸时首行 `chain.proceed()`，100% 零开销透传；
 * - 使用 `:vivo_wallpaper` 上报的原始手势 `downTime` 与单调 `tapSeq` 做精确双击手势关联，
 *   且仅在能关联到同一次桌面选区双击（且发送方为桌面包、当前非锁屏态）时短接 `TOGGLE_LOCK(10)`，
 *   不覆盖更新中的序号，也不使用无条件固定大窗口吞掉无关息屏请求。
 */
internal object LiquidHomeSleepGuard {

    private const val MODULE_PACKAGE = BuildConfig.APPLICATION_ID
    private const val ACTION_TRIGGER_TOGGLE = "com.miui.app.ExtraStatusBarManager.action_TRIGGER_TOGGLE"
    private const val EXTRA_TOGGLE_ID = "com.miui.app.ExtraStatusBarManager.extra_TOGGLE_ID"
    private const val TOGGLE_LOCK = 10
    private const val MAX_DOUBLE_TAP_INTERVAL_MS = 650L

    private const val CLS_TOGGLE_CONTROLLER = "com.android.systemui.statusbar.ToggleManagerController"

    private val LAUNCHER_PACKAGES = setOf(
        "com.miui.home",
        "com.mi.android.globallauncher",
        "com.miui.fliphome",
    )

    private val installed = AtomicBoolean(false)
    private val receiverRegistered = AtomicBoolean(false)
    private val stateLock = Any()

    @Volatile private var liquidActive = false
    private var lastProcessGen = Long.MIN_VALUE
    private var lastMapSeq = Long.MIN_VALUE

    private var lastTapProcessGen = Long.MIN_VALUE
    private var lastTapSeq = 0L
    private var lastHitSeq = 0L
    private var lastClearSeq = 0L
    private var lastConsumedHitSeq = 0L
    private var lastHitDownTimeMs = 0L
    private var lastHitReceivedUptimeMs = 0L

    private fun isTrustedModuleSender(rx: BroadcastReceiver): Boolean {
        if (Build.VERSION.SDK_INT < 34) return true
        val pkg = runCatching { rx.sentFromPackage }.getOrNull()
        return pkg == MODULE_PACKAGE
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
                        VivoPresetStore.ACTION_VIVO_LIQUID_TOUCH_MAP -> {
                            val gen = intent.getLongExtra(VivoPresetStore.EXTRA_PROCESS_GEN, 0L)
                            val seq = intent.getLongExtra(VivoPresetStore.EXTRA_SNAPSHOT_SEQ, 0L)
                            val active = intent.getBooleanExtra(VivoPresetStore.EXTRA_LIQUID_ACTIVE, false)
                            synchronized(stateLock) {
                                if (gen < lastProcessGen || (gen == lastProcessGen && seq < lastMapSeq)) {
                                    return
                                }
                                lastProcessGen = gen
                                lastMapSeq = seq
                                liquidActive = active
                                if (!active) {
                                    lastHitSeq = 0L
                                    lastClearSeq = 0L
                                    lastConsumedHitSeq = 0L
                                    lastHitDownTimeMs = 0L
                                    lastHitReceivedUptimeMs = 0L
                                }
                            }
                        }
                        VivoPresetStore.ACTION_VIVO_LIQUID_DESKTOP_TAP -> {
                            val gen = intent.getLongExtra(VivoPresetStore.EXTRA_PROCESS_GEN, 0L)
                            val tapSeq = intent.getLongExtra(VivoPresetStore.EXTRA_DESKTOP_TAP_SEQ, 0L)
                            val suppress = intent.getBooleanExtra(VivoPresetStore.EXTRA_DESKTOP_SUPPRESS, false)
                            val downTime = intent.getLongExtra(VivoPresetStore.EXTRA_TAP_DOWN_TIME, 0L)
                            val rxNow = SystemClock.uptimeMillis()
                            synchronized(stateLock) {
                                if (gen < lastTapProcessGen) return
                                if (gen > lastTapProcessGen) {
                                    lastTapProcessGen = gen
                                    lastTapSeq = 0L
                                    lastHitSeq = 0L
                                    lastClearSeq = 0L
                                    lastConsumedHitSeq = 0L
                                    lastHitDownTimeMs = 0L
                                    lastHitReceivedUptimeMs = 0L
                                }
                                if (tapSeq > 0L && tapSeq < lastTapSeq) return
                                lastTapSeq = tapSeq
                                if (suppress) {
                                    // 仅液态桌面 Engine 会发送本受签名保护广播，同步自愈 liquidActive 防止首包乱序
                                    liquidActive = true
                                    lastHitSeq = tapSeq
                                    lastHitDownTimeMs = if (downTime > 0L) downTime else rxNow
                                    lastHitReceivedUptimeMs = rxNow
                                } else {
                                    lastClearSeq = maxOf(lastClearSeq, tapSeq)
                                }
                            }
                        }
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(VivoPresetStore.ACTION_VIVO_LIQUID_TOUCH_MAP)
                addAction(VivoPresetStore.ACTION_VIVO_LIQUID_DESKTOP_TAP)
            }
            ctx.registerReceiver(
                rx,
                filter,
                VivoPresetStore.PERM_VIVO_BRIDGE,
                null,
                Context.RECEIVER_EXPORTED,
            )
            runCatching {
                VivoPresetStore.sendBridgeBroadcast(
                    ctx,
                    Intent(VivoPresetStore.ACTION_VIVO_SYNC_REQUEST)
                        .setPackage(MODULE_PACKAGE)
                        .addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
                )
            }
        }.onFailure {
            receiverRegistered.set(false)
            HookRuntime.log("VIVO_LIQUID_HOME 注册桌面防息屏广播失败：${it.message}")
        }
    }

    fun onApplicationReady() {
        ensureReceiverRegistered()
    }

    fun install(module: XposedModule, loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        ensureReceiverRegistered()

        runCatching {
            val receiverClasses = resolveToggleReceiverClasses(loader)
            if (receiverClasses.isEmpty()) {
                HookRuntime.log("VIVO_LIQUID_HOME 未找到 ToggleManagerController 广播接收器，跳过")
                return
            }
            var hooked = 0
            for (cls in receiverClasses) {
                val onReceive = runCatching {
                    cls.getDeclaredMethod("onReceive", Context::class.java, Intent::class.java)
                }.getOrNull() ?: continue
                onReceive.isAccessible = true
                module.hook(onReceive).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        ensureReceiverRegistered()
                        if (!liquidActive) return chain.proceed()
                        val intent = chain.getArg(1) as? Intent ?: return chain.proceed()
                        if (intent.action != ACTION_TRIGGER_TOGGLE) return chain.proceed()
                        val toggleId = intent.getIntExtra(EXTRA_TOGGLE_ID, -1)
                        if (toggleId != TOGGLE_LOCK) return chain.proceed()

                        // 仅拦截来自桌面发起的双击息屏广播，不误伤系统/快捷磁贴触发的锁屏
                        if (Build.VERSION.SDK_INT >= 34) {
                            val rxObj = chain.thisObject as? BroadcastReceiver
                            val sender = runCatching { rxObj?.sentFromPackage }.getOrNull()
                            if (sender != null && sender !in LAUNCHER_PACKAGES) {
                                return chain.proceed()
                            }
                        }

                        val ctx = (chain.getArg(0) as? Context) ?: HookRuntime.appContext()
                        if (isOnKeyguard(ctx)) return chain.proceed()

                        val nowUptime = SystemClock.uptimeMillis()
                        val shouldBlock = synchronized(stateLock) {
                            if (!liquidActive) return@synchronized false
                            if (lastHitSeq <= lastClearSeq) return@synchronized false
                            if (lastHitSeq <= lastConsumedHitSeq) return@synchronized false
                            val downDelta = nowUptime - lastHitDownTimeMs
                            val rxDelta = nowUptime - lastHitReceivedUptimeMs
                            val inWindow = (downDelta in 0L..MAX_DOUBLE_TAP_INTERVAL_MS) ||
                                (rxDelta in 0L..MAX_DOUBLE_TAP_INTERVAL_MS)
                            if (inWindow) {
                                // 仅消费当前已关联的那次点击序号，绝不把更新中的后续连点状态清零
                                lastConsumedHitSeq = lastHitSeq
                                true
                            } else {
                                false
                            }
                        }
                        if (shouldBlock) {
                            return null
                        }
                        return chain.proceed()
                    }
                })
                hooked++
                HookRuntime.log("VIVO_LIQUID_HOME 桌面液态选区防双击息屏已安装（${cls.name}）")
            }
            if (hooked == 0) {
                HookRuntime.log("VIVO_LIQUID_HOME 未找到可挂接的 onReceive，跳过")
            }
        }.onFailure {
            HookRuntime.log("VIVO_LIQUID_HOME 安装跳过（系统手势不受影响）：${it.message}")
        }
    }

    /** 动态定位 `ToggleManagerController` 的 `BroadcastReceiver` 实现类（不硬编码 `$1`）。 */
    private fun resolveToggleReceiverClasses(loader: ClassLoader): List<Class<*>> {
        val result = LinkedHashSet<Class<*>>()
        val host = runCatching { Class.forName(CLS_TOGGLE_CONTROLLER, false, loader) }.getOrNull()
        if (host != null) {
            for (f in host.declaredFields) {
                val t = f.type
                if (BroadcastReceiver::class.java.isAssignableFrom(t) && t != BroadcastReceiver::class.java) {
                    result.add(t)
                }
            }
            for (inner in host.declaredClasses) {
                if (BroadcastReceiver::class.java.isAssignableFrom(inner) && inner != BroadcastReceiver::class.java) {
                    result.add(inner)
                }
            }
            // 扫描宿主匿名子类（如 `$1`, `$2` 等），避免字段声明类型为抽象父类 BroadcastReceiver 时漏检
            if (result.isEmpty()) {
                for (idx in 1..6) {
                    val candidate = runCatching {
                        Class.forName("$CLS_TOGGLE_CONTROLLER\$$idx", false, loader)
                    }.getOrNull() ?: continue
                    if (BroadcastReceiver::class.java.isAssignableFrom(candidate)) {
                        result.add(candidate)
                    }
                }
            }
        }
        return result.toList()
    }

    private fun isOnKeyguard(ctx: Context?): Boolean {
        val state = KeyguardContentGate.state
        if (state == KeyguardContentGate.STATE_KEYGUARD || state == KeyguardContentGate.STATE_SHADE_LOCKED) {
            return true
        }
        if (state == KeyguardContentGate.STATE_SHADE) return false
        return runCatching {
            ctx?.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        }.getOrDefault(false)
    }
}
