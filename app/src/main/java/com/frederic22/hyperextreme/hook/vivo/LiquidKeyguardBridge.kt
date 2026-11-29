package com.frederic22.hyperextreme.hook.vivo

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import com.frederic22.hyperextreme.BuildConfig
import com.frederic22.hyperextreme.hook.Coexist
import com.frederic22.hyperextreme.hook.HookRuntime
import com.frederic22.hyperextreme.vivo.VivoLiquidTapGesture
import com.frederic22.hyperextreme.vivo.VivoLiquidTouchMap
import com.frederic22.hyperextreme.vivo.VivoPresetStore
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 液态壁纸独立锁屏选区点按与局部防双击息屏桥接：
 *
 * - 仅在 `VIVO_LIQUID` 激活、收到锁屏 Engine 推送的有效选区位图且未处于音乐锁屏让路时生效；
 * - 未启用或点击落在选区外时 100% 零开销透传，不干扰系统双击息屏与滑动解锁；
 * - 命中选区且未命中任何交互控件/可点击容器时：
 *   1. 在 `DoubleTapHelper#onTouchEvent` 直接重置 `makeInactive()` 并拦截，彻底打断双击计时与激活态；
 *   2. 动态钩住 `DoubleTapHelper.mDoubleTapListener#onDoubleTap()` 兜底门控最终 `goToSleep` 回调，
 *      若双击落点命中液态选区（或刚命中过液态选区）则直接返回 `false` 阻断息屏；
 *   3. 向 `:vivo_wallpaper` 发送带签名权限与前台标志的显式广播转发归一化轻点坐标。
 */
internal object LiquidKeyguardBridge {

    private const val MODULE_PACKAGE = BuildConfig.APPLICATION_ID
    private const val CLS_PANEL = "com.android.keyguard.injector.KeyguardPanelViewInjector"
    private const val CLS_DOUBLE_TAP = "com.android.keyguard.DoubleTapHelper"
    private const val LIQUID_DOUBLE_TAP_GUARD_MS = 450L

    private data class Snapshot(
        val map: VivoLiquidTouchMap?,
        val revision: Long,
        val processGen: Long,
        val seq: Long,
    )

    private val installed = AtomicBoolean(false)
    private val receiverRegistered = AtomicBoolean(false)
    private val stateLock = Any()
    private val suppressHelper = ThreadLocal<Any?>()
    private val gestures = WeakHashMap<Any, VivoLiquidTapGesture>()
    private val hookedListenerClasses = ConcurrentHashMap<Class<*>, Boolean>()

    @Volatile private var moduleRef: XposedModule? = null
    @Volatile private var makeInactiveMethod: Method? = null
    @Volatile private var snapshot = Snapshot(null, -1L, Long.MIN_VALUE, Long.MIN_VALUE)
    @Volatile private var lastLiquidHitUptimeMs = 0L
    @Volatile private var lastPanelScreenW = 0
    @Volatile private var lastPanelScreenH = 0
    @Volatile private var lastDoubleTapHelper: Any? = null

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
                    if (intent?.action != VivoPresetStore.ACTION_VIVO_LIQUID_TOUCH_MAP) return
                    val gen = intent.getLongExtra(VivoPresetStore.EXTRA_PROCESS_GEN, 0L)
                    val seq = intent.getLongExtra(VivoPresetStore.EXTRA_SNAPSHOT_SEQ, 0L)
                    synchronized(stateLock) {
                        val cur = snapshot
                        if (gen < cur.processGen || (gen == cur.processGen && seq < cur.seq)) {
                            return
                        }
                        val active = intent.getBooleanExtra(VivoPresetStore.EXTRA_LIQUID_ACTIVE, false)
                        val rev = intent.getLongExtra(VivoPresetStore.EXTRA_LIQUID_REVISION, -1L)
                        val map = if (active) {
                            VivoLiquidTouchMap.fromBundle(intent.getBundleExtra(VivoPresetStore.EXTRA_LIQUID_TOUCH_MAP))
                        } else {
                            null
                        }
                        snapshot = Snapshot(map, rev, gen, seq)
                        if (map == null) lastLiquidHitUptimeMs = 0L
                    }
                }
            }
            ctx.registerReceiver(
                rx,
                IntentFilter(VivoPresetStore.ACTION_VIVO_LIQUID_TOUCH_MAP),
                VivoPresetStore.PERM_VIVO_BRIDGE,
                null,
                Context.RECEIVER_EXPORTED,
            )
            // 主动向 `:vivo_wallpaper` 拉取一次最新快照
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
            HookRuntime.log("VIVO_LIQUID_BRIDGE 注册选区位图广播失败：${it.message}")
        }
    }

    fun onApplicationReady() {
        ensureReceiverRegistered()
    }

    fun install(module: XposedModule, loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        moduleRef = module
        ensureReceiverRegistered()

        runCatching {
            val panel = Class.forName(CLS_PANEL, false, loader)
            val touch = panel.getDeclaredMethod(
                "onTouchEvent",
                MotionEvent::class.java,
                Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            )
            val doubleTapCls = Class.forName(CLS_DOUBLE_TAP, false, loader)
            val doubleTouch = doubleTapCls.getDeclaredMethod("onTouchEvent", MotionEvent::class.java)
            makeInactiveMethod = runCatching {
                doubleTapCls.getDeclaredMethod("makeInactive").apply { isAccessible = true }
            }.getOrNull()

            module.hook(doubleTouch).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val helper = chain.thisObject
                    if (helper != null) {
                        lastDoubleTapHelper = helper
                        ensureDoubleTapListenerHooked(helper)
                    }
                    val suppressed = suppressHelper.get()
                    if (suppressed != null && helper === suppressed) {
                        // 复位 DoubleTapHelper 激活态，并按旧仓库验证方案以 ACTION_CANCEL 透传返回合法 boolean
                        runCatching { makeInactiveMethod?.invoke(helper) }
                        val orig = chain.getArg(0) as? MotionEvent
                        if (orig != null) {
                            val cancel = MotionEvent.obtain(orig)
                            cancel.action = MotionEvent.ACTION_CANCEL
                            return try {
                                chain.proceed(arrayOf(cancel))
                            } finally {
                                cancel.recycle()
                            }
                        }
                        return false
                    }
                    return chain.proceed()
                }
            })

            module.hook(touch).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    ensureReceiverRegistered()
                    val current = snapshot
                    val map = current.map
                    if (map == null || Coexist.musicCoverOn || Coexist.isCoverActiveRaw()) {
                        return chain.proceed()
                    }
                    val event = chain.getArg(0) as? MotionEvent ?: return chain.proceed()
                    val host = chain.thisObject ?: return chain.proceed()
                    val helper = field(host, "doubleTapHelper")
                    if (helper != null) {
                        lastDoubleTapHelper = helper
                        ensureDoubleTapListenerHooked(helper)
                    }

                    val root = field(host, "notificationShadeWindowView")
                    val view = root as? View
                    var sw = (field(host, "screenWidth") as? Int) ?: 0
                    var sh = (field(host, "screenHeight") as? Int) ?: 0
                    if (sw <= 0 || sh <= 0) {
                        sw = map.screenWidth
                        sh = map.screenHeight
                    }
                    if (sw > 0 && sh > 0) {
                        lastPanelScreenW = sw
                        lastPanelScreenH = sh
                    }

                    var eligible = view != null &&
                        view.isShown &&
                        sw > 0 &&
                        sh > 0 &&
                        (chain.getArg(1) as? Int) == 1 &&
                        chain.getArg(4) != true &&
                        chain.getArg(5) != true &&
                        chain.getArg(6) != true
                    if (eligible && view != null) {
                        eligible = !isBlockedByInteractiveView(view, event.rawX, event.rawY, sw, sh, 0)
                    }
                    val nx = if (sw > 0) (event.rawX / sw.toFloat()).coerceIn(0f, 1f) else -1f
                    val ny = if (sh > 0) (event.rawY / sh.toFloat()).coerceIn(0f, 1f) else -1f
                    val hit = eligible && map.hit(nx, ny)
                    if (hit && (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_UP)) {
                        lastLiquidHitUptimeMs = SystemClock.uptimeMillis()
                    }
                    val gesture = synchronized(gestures) {
                        gestures.getOrPut(host) { VivoLiquidTapGesture() }
                    }
                    val slop = if (view != null) {
                        ViewConfiguration.get(view.context).scaledTouchSlop.toFloat()
                    } else {
                        0f
                    }
                    val tap = gesture.update(
                        event.actionMasked,
                        event.pointerCount,
                        event.rawX,
                        event.rawY,
                        event.eventTime,
                        eligible,
                        hit,
                        "${map.scene}:${current.revision}",
                        slop,
                        ViewConfiguration.getLongPressTimeout().toLong(),
                    )
                    val previous = suppressHelper.get()
                    if (eligible && (gesture.suppressDoubleTap() || hit)) {
                        suppressHelper.set(helper)
                        if (helper != null) {
                            runCatching { makeInactiveMethod?.invoke(helper) }
                        }
                    }
                    return try {
                        val result = chain.proceed()
                        if (tap && snapshot === current) {
                            dispatchTap(nx, ny, current.revision)
                        }
                        result
                    } finally {
                        if (previous == null) suppressHelper.remove() else suppressHelper.set(previous)
                    }
                }
            })
            HookRuntime.log("VIVO_LIQUID_BRIDGE 锁屏选区点按与局部防双击息屏桥接已安装")
        }.onFailure {
            HookRuntime.log("VIVO_LIQUID_BRIDGE 跳过（系统手势不受影响）：${it.message}")
        }
    }

    /** 动态钩住当前 `DoubleTapHelper.mDoubleTapListener` 实现类的 `onDoubleTap()`，兜底阻断选区内双击息屏。 */
    private fun ensureDoubleTapListenerHooked(helper: Any) {
        val listener = field(helper, "mDoubleTapListener") ?: return
        val cls = listener.javaClass
        if (hookedListenerClasses.putIfAbsent(cls, true) != null) return
        val mod = moduleRef ?: return
        runCatching {
            val onDoubleTap = cls.getDeclaredMethod("onDoubleTap")
            onDoubleTap.isAccessible = true
            mod.hook(onDoubleTap).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val map = snapshot.map
                    if (map == null || Coexist.musicCoverOn || Coexist.isCoverActiveRaw()) {
                        return chain.proceed()
                    }
                    val now = SystemClock.uptimeMillis()
                    if (now - lastLiquidHitUptimeMs in 0L..LIQUID_DOUBLE_TAP_GUARD_MS) {
                        return false
                    }
                    val h = lastDoubleTapHelper
                    if (h != null && isHelperPointInsideLiquid(h, map)) {
                        return false
                    }
                    return chain.proceed()
                }
            })
            HookRuntime.log("VIVO_LIQUID_BRIDGE 已挂接锁屏双击回调兜底（${cls.name}）")
        }.onFailure {
            hookedListenerClasses.remove(cls)
        }
    }

    private fun isHelperPointInsideLiquid(helper: Any, map: VivoLiquidTouchMap): Boolean {
        val sw = lastPanelScreenW.takeIf { it > 0 } ?: map.screenWidth
        val sh = lastPanelScreenH.takeIf { it > 0 } ?: map.screenHeight
        if (sw <= 0 || sh <= 0) return false
        val dx = (field(helper, "mDownX") as? Float) ?: return false
        val dy = (field(helper, "mDownY") as? Float) ?: return false
        if (map.hit((dx / sw).coerceIn(0f, 1f), (dy / sh).coerceIn(0f, 1f))) return true
        val ax = (field(helper, "mActivationX") as? Float) ?: return false
        val ay = (field(helper, "mActivationY") as? Float) ?: return false
        return map.hit((ax / sw).coerceIn(0f, 1f), (ay / sh).coerceIn(0f, 1f))
    }

    private fun dispatchTap(x: Float, y: Float, revision: Long) {
        val ctx = HookRuntime.appContext() ?: return
        runCatching {
            VivoPresetStore.sendBridgeBroadcast(
                ctx,
                Intent(VivoPresetStore.ACTION_VIVO_LIQUID_TAP)
                    .setPackage(MODULE_PACKAGE)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra(VivoPresetStore.EXTRA_TAP_X, x)
                    .putExtra(VivoPresetStore.EXTRA_TAP_Y, y)
                    .putExtra(VivoPresetStore.EXTRA_TAP_REVISION, revision),
            )
        }
    }

    private fun field(host: Any?, name: String): Any? {
        if (host == null) return null
        var c: Class<*>? = host.javaClass
        while (c != null) {
            try {
                val f: Field = c.getDeclaredField(name)
                f.isAccessible = true
                return f.get(host)
            } catch (_: ReflectiveOperationException) {
                c = c.superclass
            }
        }
        return null
    }

    private fun isVerifiedBackgroundShell(view: View, bounds: Rect, screenW: Int, screenH: Int): Boolean {
        if (screenW <= 0 || screenH <= 0) return false
        val coversScreen = bounds.width() >= (screenW * 0.85f).toInt() &&
            bounds.height() >= (screenH * 0.85f).toInt()
        if (!coversScreen) return false
        val name = view.javaClass.name
        return name.contains("NotificationShadeWindowView") ||
            name.contains("NotificationPanelView") ||
            name.contains("KeyguardPanelView") ||
            name.contains("KeyguardRootView") ||
            name.contains("ShadeRootView") ||
            name.contains("StatusBarWindowView") ||
            name.contains("ScrimView") ||
            name.contains("Wallpaper") ||
            name == "android.widget.FrameLayout" ||
            name == "android.view.View"
    }

    private fun isBlockedByInteractiveView(
        view: View,
        x: Float,
        y: Float,
        screenW: Int,
        screenH: Int,
        depth: Int,
    ): Boolean {
        if (depth > 24 || !view.isShown || view.alpha < 0.05f) return false
        val bounds = Rect()
        if (!view.getGlobalVisibleRect(bounds) || !bounds.contains(x.toInt(), y.toInt())) return false
        val clip = view.clipBounds
        if (clip != null) {
            val loc = IntArray(2)
            view.getLocationOnScreen(loc)
            val sx = view.scaleX
            val sy = view.scaleY
            if (sx != 0f && sy != 0f) {
                val lx = ((x - loc[0]) / sx).toInt()
                val ly = ((y - loc[1]) / sy).toInt()
                if (!clip.contains(lx, ly)) return false
            }
        }
        val name = view.javaClass.name
        if (name.contains("ExpandableNotificationRow") ||
            name.contains("KeyguardSecurity") ||
            name.contains("Emergency") ||
            name.contains("MediaHost") ||
            name.contains("Bouncer")
        ) return true
        if (view is ViewGroup) {
            for (i in view.childCount - 1 downTo 0) {
                if (isBlockedByInteractiveView(view.getChildAt(i), x, y, screenW, screenH, depth + 1)) return true
            }
            // 放行覆盖全屏的透明布局壳层，仅拦截非全屏的可点击容器（如通知卡片、快捷入口容器）
            if (view.isClickable || view.isLongClickable) {
                val fullScreenContainer = screenW > 0 && screenH > 0 &&
                    bounds.width() >= (screenW * 0.85f).toInt() &&
                    bounds.height() >= (screenH * 0.85f).toInt()
                if (!fullScreenContainer) {
                    return true
                }
            }
            return false
        }
        if (view.isClickable || view.isLongClickable) {
            if (!isVerifiedBackgroundShell(view, bounds, screenW, screenH)) {
                return true
            }
        }
        return false
    }
}
