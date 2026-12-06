package com.frederic22.hyperextreme.hook

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Display
import com.frederic22.hyperextreme.data.MaskPrefs
import com.frederic22.hyperextreme.data.SpatialFlag
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.util.concurrent.ConcurrentHashMap

/**
 * 非全屏 AOD / 黑屏（`STATE_OFF`）亮屏提前退场协调器（独立抽离便于单测）：
 *
 * 真机毫秒级时间轴（HyperOS 4 / API 37）：
 * - `T+31 ms`: `ACTION_SCREEN_ON` 到达 SystemUI；
 * - `T+59 ~ T+259 ms`: OLED 硬件通电黑屏窗（`SF.setDisplayPowerMode` 约 200ms，`os_brightness=0`）；
 * - `T+273 ms`: 系统才回调 `doWallpaperBlackAnim(show=true)`；`T+274 ms` 背光正式抬起。
 *
 * 策略：
 * - 当动态壁纸处于 AOD 态且判定为「非全屏 AOD / 黑屏 `STATE_OFF` 唤醒」时，在 `ACTION_SCREEN_ON` 后延迟
 *   [earlyDelayMs]（默认 100ms，落于硬件通电黑屏窗中段）提前调用一次 `onExitAod()`，将留光 `EXIT_DELAY_MS`（150ms）
 *   与首帧过渡消化在硬件通电黑屏期内；
 * - 若原生 `doWallpaperBlackAnim(show=true)` 早于定时到达，立即取消定时并放行原生退场；
 * - 若提前退场已触发，随后 [dedupWindowMs]（800ms）内到达的原生 `doWallpaperBlackAnim(show=true)` 返回 `false`
 *   保持严格幂等，避免重复触发或覆写已解锁状态。
 */
internal class EarlyAodExitCoordinator(
    private val scheduleDelayed: (delayMs: Long, task: () -> Unit) -> (() -> Unit),
    private val onEarlyExitFire: () -> Boolean,
    private val earlyDelayMs: Long = EARLY_EXIT_DELAY_MS,
) {
    private val lock = Any()
    private var inAodSession = false
    private var aodSessionId = 0L
    private var dispatchedEarlyExitSessionId = 0L
    private var generation = 0L
    private var cancelPending: (() -> Unit)? = null

    fun isInAodSession(): Boolean = synchronized(lock) { inAodSession }

    fun currentSessionId(): Long = synchronized(lock) { aodSessionId }

    fun onEnterAod() {
        val prevCancel: (() -> Unit)?
        synchronized(lock) {
            generation++
            if (!inAodSession) {
                aodSessionId++
                inAodSession = true
            }
            prevCancel = cancelPending
            cancelPending = null
        }
        prevCancel?.invoke()
    }

    fun onScreenOff() {
        val prevCancel: (() -> Unit)?
        synchronized(lock) {
            generation++
            prevCancel = cancelPending
            cancelPending = null
        }
        prevCancel?.invoke()
    }

    fun onUnlockOrUserPresent() {
        val prevCancel: (() -> Unit)?
        synchronized(lock) {
            generation++
            inAodSession = false
            prevCancel = cancelPending
            cancelPending = null
        }
        prevCancel?.invoke()
    }

    fun onScreenOn(
        isNonFullAodOrDisplayOff: Boolean,
        musicYielding: Boolean = false,
    ): Boolean {
        val prevCancel: (() -> Unit)?
        val gen: Long
        val targetSessionId: Long
        synchronized(lock) {
            if (!inAodSession || !isNonFullAodOrDisplayOff || musicYielding) {
                return false
            }
            if (dispatchedEarlyExitSessionId == aodSessionId && aodSessionId > 0L) {
                return false
            }
            generation++
            gen = generation
            targetSessionId = aodSessionId
            prevCancel = cancelPending
            cancelPending = null
        }
        prevCancel?.invoke()

        val cancelHandle = scheduleDelayed(earlyDelayMs) {
            val shouldAttempt = synchronized(lock) {
                generation == gen &&
                    inAodSession &&
                    aodSessionId == targetSessionId &&
                    dispatchedEarlyExitSessionId != targetSessionId
            }
            if (!shouldAttempt) return@scheduleDelayed
            val dispatched = runCatching { onEarlyExitFire() }.getOrDefault(false)
            synchronized(lock) {
                if (generation == gen && aodSessionId == targetSessionId) {
                    cancelPending = null
                    if (dispatched) {
                        inAodSession = false
                        dispatchedEarlyExitSessionId = targetSessionId
                    }
                }
            }
        }
        synchronized(lock) {
            if (generation == gen && inAodSession && dispatchedEarlyExitSessionId != targetSessionId) {
                cancelPending = cancelHandle
            } else if (generation != gen) {
                cancelHandle.invoke()
            }
        }
        return true
    }

    /**
     * 原生 `doWallpaperBlackAnim(show=true)` 到达：
     * - 按本次 `aodSessionId` 精确判定是否已**实际完成**提前退场分发；
     * - 仅当同一 AOD 会话已实际分发时返回 `false` 跳过重复调用，否则取消待发定时并返回 `true`。
     */
    fun onNativeExitAod(): Boolean {
        val prevCancel: (() -> Unit)?
        val allowNative: Boolean
        synchronized(lock) {
            generation++
            prevCancel = cancelPending
            cancelPending = null
            inAodSession = false
            val alreadyDispatched = aodSessionId > 0L && dispatchedEarlyExitSessionId == aodSessionId
            if (alreadyDispatched) {
                dispatchedEarlyExitSessionId = 0L
            }
            allowNative = !alreadyDispatched
        }
        prevCancel?.invoke()
        return allowNative
    }

    companion object {
        const val EARLY_EXIT_DELAY_MS = 100L
    }
}

/**
 * 全屏 AOD 压暗渐变曲线（对齐 HyperOS 原生 `WallpaperParam` 缓启节拍，消除 `black=0.5 -> 0.3` 二次回调引起的 V 型回弹）。
 */
internal enum class AodDimCurve {
    /** 首次进全屏 AOD（~750ms）：三次缓启缓停，T+176~200ms 仅走 ~5~8%，绝不跌穿后续 0.70 目标。 */
    ENTER_SMOOTH,

    /** AOD 期间收到 `onBrightnessChanged` 改目标（~550ms）：三次缓出无缝续接，保持单调无停顿。 */
    RETARGET_SMOOTH,

    /** 退出 AOD 或自定义全黑 AOD（300ms）：线性快切。 */
    LINEAR,
}

internal object AodDimTiming {
    const val FULL_AOD_ENTER_MS = 750L
    const val FULL_AOD_RETARGET_MS = 550L
    const val FAST_DIM_MS = 300L

    fun evalCurve(rawT: Float, curve: AodDimCurve): Float {
        val t = rawT.coerceIn(0f, 1f)
        return when (curve) {
            AodDimCurve.ENTER_SMOOTH -> {
                if (t < 0.5f) {
                    4f * t * t * t
                } else {
                    val f = -2f * t + 2f
                    1f - (f * f * f) * 0.5f
                }
            }
            AodDimCurve.RETARGET_SMOOTH -> {
                val u = 1f - t
                1f - u * u * u
            }
            AodDimCurve.LINEAR -> t
        }
    }

    fun stepValue(from: Float, target: Float, rawT: Float, curve: AodDimCurve): Float {
        val eased = evalCurve(rawT, curve)
        return (from + (target - from) * eased).coerceIn(0f, 1f)
    }
}

/**
 * 空间壁纸的 **AOD（息屏显示）适配**（2026-10-30，v1.5.76）。
 *
 * ## 系统在 AOD 上做了什么（反编译实证）
 *
 * `KeyguardPanelViewController#linkageViewAnim(show, …)` 是锁屏 ↔ AOD 的唯一入口，
 * 它按 `miuiFullAodManager.fullAodEnable()` 分两条路：
 *
 * | 模式 | 壁纸 | 我们的层 |
 * |---|---|---|
 * | 与锁屏一致（全屏 AOD） | leash `setMatrix(1.0)`（锁屏是 1.05 ⇒ 缩 5%）＋ `setWallPaperAnimProcess(0.5)` | 缩放**跟**（子层继承），压暗**不跟** |
 * | 自定义 AOD | 不缩放，`setWallPaperAnimProcess(1.0)` | 全黑**不跟** |
 *
 * 压暗走的是 MIUI 私有的壁纸专有通道（`SurfaceControl.Transaction#setWallPaperAnimProcess` /
 * `ViewRootImpl#setWallpaperBlack`），只作用于 miwallpaper 自己的 Surface，**不辐射 leash 的
 * 兄弟子层** —— 这就是真机实测「我们的视图完全不参与全黑 / 参与了但不够暗」的原因。
 *
 * ## 为什么挂 `doWallpaperBlackAnim`
 *
 * 它是两种模式**都会经过**的那个方法（L1602 全屏分支、L1712 自定义分支各一次），
 * 而且第二个参数 `black` 就是系统的目标压暗值：
 *
 * ```
 * 全屏 AOD  : getDefaultWallpaperBlack() → ro.miui.special.aod.mask（未设）⇒ 0.5
 * 自定义 AOD: 硬编码 1.0f
 * ```
 *
 * ⇒ 直接拿参数用，**不写死常量**，换机 / 改属性都不会偏。
 *
 * ## 与其它链的关系
 *
 * 与解锁淡出（[SpatialUnlockFade]）互斥：AOD 是 `mMiKeyguardFadingAway` 全程 false 的
 * 另一条路，不会同时触发。本链只碰 [SpatialRenderer] 的压暗/冻结与 [SpatialOverlay]
 * 的缩放，不读不写任何 parallax / 锁屏遮罩字段。
 */
internal object SpatialAod {

    private const val LOG_TAG = "MaskSwapHook"
    private const val CLS_PANEL = "com.android.keyguard.panel.KeyguardPanelViewController"
    private const val METHOD_BLACK = "doWallpaperBlackAnim"

    private val earlyExitHandler by lazy { Handler(Looper.getMainLooper()) }
    private val earlyExitCoordinator = EarlyAodExitCoordinator(
        scheduleDelayed = { delayMs, task ->
            val r = Runnable { task() }
            earlyExitHandler.postDelayed(r, delayMs)
            val cancel: () -> Unit = { earlyExitHandler.removeCallbacks(r) }
            cancel
        },
        onEarlyExitFire = { dispatchEarlyDynamicExitAod() },
    )

    internal fun isNonFullAodWake(
        lastNonOnDisplayState: Int,
        fullAodSettingOn: Boolean?,
    ): Boolean = when {
        lastNonOnDisplayState == Display.STATE_OFF -> true
        fullAodSettingOn == null -> false // 读取 full_screen_aod_on 异常时保守沿用原生退场
        else -> !fullAodSettingOn
    }

    private fun hasRunningDynamicChain(): Boolean =
        AliveRenderer.isRunning() ||
            com.frederic22.hyperextreme.hook.infinity.InfinityRenderer.isRunning() ||
            com.frederic22.hyperextreme.hook.alivedynamic.AliveDynamicRenderer.isRunning()

    private fun isAnyDynamicMusicYielding(): Boolean =
        Coexist.musicCoverOn ||
            Coexist.isCoverActiveRaw() ||
            AliveRenderer.isMusicYielded() ||
            com.frederic22.hyperextreme.hook.infinity.InfinityRenderer.isMusicYielded() ||
            com.frederic22.hyperextreme.hook.alivedynamic.AliveDynamicRenderer.isMusicYielded()

    fun onEnterAodObserved() {
        earlyExitCoordinator.onEnterAod()
    }

    fun onScreenOffObserved() {
        earlyExitCoordinator.onScreenOff()
    }

    fun onUnlockObserved() {
        earlyExitCoordinator.onUnlockOrUserPresent()
    }

    fun onScreenOnObserved(
        ctx: Context?,
        lastNonOnDisplayState: Int,
    ) {
        if (!hasRunningDynamicChain()) return
        val fullAodSettingOn: Boolean? = if (ctx == null) {
            null
        } else {
            runCatching {
                Settings.Secure.getInt(ctx.contentResolver, "full_screen_aod_on", 0) == 1
            }.getOrNull()
        }
        val nonFullOrOff = isNonFullAodWake(lastNonOnDisplayState, fullAodSettingOn)
        val scheduled = earlyExitCoordinator.onScreenOn(
            isNonFullAodOrDisplayOff = nonFullOrOff,
            musicYielding = isAnyDynamicMusicYielding(),
        )
        if (scheduled) {
            val msg = "SpatialAod: 调度非全屏AOD/黑屏提前退场(session=${earlyExitCoordinator.currentSessionId()}, delay=${EarlyAodExitCoordinator.EARLY_EXIT_DELAY_MS}ms, lastDisp=$lastNonOnDisplayState, fullAod=$fullAodSettingOn)"
            Log.w(LOG_TAG, msg)
            HookRuntime.log(msg)
        }
    }

    private fun dispatchEarlyDynamicExitAod(): Boolean {
        if (isAnyDynamicMusicYielding()) return false
        val fired = ArrayList<String>(3)
        if (AliveRenderer.isRunning()) {
            if (runCatching { AliveRenderer.onExitAod(); true }.getOrDefault(false)) {
                fired.add("Alive")
            }
        }
        if (com.frederic22.hyperextreme.hook.infinity.InfinityRenderer.isRunning()) {
            if (runCatching { com.frederic22.hyperextreme.hook.infinity.InfinityRenderer.onExitAod(); true }.getOrDefault(false)) {
                fired.add("Infinity")
            }
        }
        if (com.frederic22.hyperextreme.hook.alivedynamic.AliveDynamicRenderer.isRunning()) {
            if (runCatching { com.frederic22.hyperextreme.hook.alivedynamic.AliveDynamicRenderer.onExitAod(); true }.getOrDefault(false)) {
                fired.add("AliveDynamic")
            }
        }
        if (fired.isNotEmpty()) {
            val msg = "SpatialAod: 已触发非全屏AOD/黑屏提前退场 onExitAod(${fired.joinToString(",")}, session=${earlyExitCoordinator.currentSessionId()})"
            Log.w(LOG_TAG, msg)
            HookRuntime.log(msg)
            return true
        }
        return false
    }

    /** 同一条日志只打一次（方法每次进/出 AOD 都会调，但没必要每次都刷）。 */
    private val logged = ConcurrentHashMap<String, Boolean>()

    /**
     * **诊断日志**（2026-11-07，排查「AOD 自定义模式 → 锁屏压暗不恢复」）。
     *
     * `doWallpaperBlackAnim` 在 AOD 期间会被系统反复调（真机实测 0.1~1.8s 一次），
     * 全打会刷爆日志；但 `show` 变化那一刻必须留痕，否则无法判断某次退出到底
     * 收没收 `show=true`。⇒ **状态跳变必打，同状态节流 2s 一条**。
     * 本轮只加日志，不改任何压暗 / 冻结逻辑。
     */
    @Volatile private var callLogAt = 0L
    @Volatile private var callLogShow = -1 // -1 未初始化 / 0 = false / 1 = true
    private const val CALL_LOG_MS = 2000L

    /** 与 [SpatialForegroundHider] / [SpatialUnlockFade] 同一判据 + 300ms 缓存。 */
    @Volatile private var cacheAt = 0L
    @Volatile private var cacheValue = false
    private const val CACHE_MS = 300L

    private fun enabled(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - cacheAt < CACHE_MS) return cacheValue
        val active = HookRuntime.systemProperty(SpatialFlag.PROP_ACTIVE).trim() == "1"
        val scope = HookRuntime.systemProperty(SpatialFlag.PROP_SCOPE).trim().toIntOrNull()
            ?: MaskPrefs.SPATIAL_SCOPE_LOCK
        // 桌面档没有锁屏份，AOD 不涉及我们
        cacheValue = active && scope != MaskPrefs.SPATIAL_SCOPE_DESKTOP
        cacheAt = now
        return cacheValue
    }

    fun install(module: XposedModule, loader: ClassLoader): Boolean {
        val cls = runCatching { Class.forName(CLS_PANEL, false, loader) }.getOrNull()
        if (cls == null) {
            log("未找到 $CLS_PANEL")
            return false
        }
        val m = cls.declaredMethods.firstOrNull { it.name == METHOD_BLACK } ?: run {
            log("未找到 $METHOD_BLACK")
            return false
        }
        return runCatching {
            m.isAccessible = true
            module.hook(m).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val args = chain.getArgs()
                    // 参数：(boolean show, float black, int type, boolean anim, AnimationTracker)
                    // ⚠️ 不假定下标：getArgs() 可能带接收者，按类型/位置兜底取。
                    val show = args.getOrNull(0) as? Boolean
                        ?: args.filterIsInstance<Boolean>().firstOrNull()
                    val black = args.filterIsInstance<Float>().firstOrNull()
                    if (show == false) {
                        onEnterAodObserved()
                    }
                    // ⚠️ **Alive 在跑时把这次压黑整个拦掉**（2026-11-07）。
                    //
                    // HyperOS 的自定义 AOD 会给 `black = 1.0`，系统随后把壁纸层压到全黑；
                    // 我们的 SC 挂在壁纸 leash 下，会被一起压暗 ⇒ AOD 里只剩黑屏，
                    // 「启航」的小球根本看不见（真机日志 black=1.00 / dim=0.00 已证实）。
                    //
                    // 只拦 Alive 这一条：四条壁纸链互斥，此刻空间 / 光栅不可能在跑；
                    // 而 Alive 需要 AOD 持续自转，本来就不能让系统把壁纸压没。
                    if (show == false && AliveRenderer.isRunning()) {
                        val musicYield = Coexist.musicCoverOn ||
                            Coexist.isCoverActiveRaw() ||
                            AliveRenderer.isMusicYielded()
                        if (!musicYield) {
                            runCatching { AliveRenderer.onEnterAod(black ?: 1f) }
                            log(
                                "Alive 在跑 ⇒ 拦下 doWallpaperBlackAnim（不压黑，" +
                                    "black=${"%.2f".format(black ?: 1f)}）",
                            )
                            return null
                        }
                        log(
                            "Alive 音乐锁屏让路中 ⇒ 放行原生 doWallpaperBlackAnim" +
                                "（black=${"%.2f".format(black ?: 1f)}）",
                        )
                    }
                    if (show == false && com.frederic22.hyperextreme.hook.infinity.InfinityRenderer.isRunning()) {
                        val musicYield = Coexist.musicCoverOn ||
                            Coexist.isCoverActiveRaw() ||
                            com.frederic22.hyperextreme.hook.infinity.InfinityRenderer.isMusicYielded()
                        if (!musicYield) {
                            runCatching {
                                com.frederic22.hyperextreme.hook.infinity.InfinityRenderer.onEnterAod(black ?: 1f)
                            }
                            log(
                                "Infinity 在跑 ⇒ 拦下 doWallpaperBlackAnim（不压黑，" +
                                    "black=${"%.2f".format(black ?: 1f)}）",
                            )
                            return null
                        }
                        log(
                            "Infinity 音乐锁屏让路中 ⇒ 放行原生 doWallpaperBlackAnim" +
                                "（black=${"%.2f".format(black ?: 1f)}）",
                        )
                    }
                    if (show == false && com.frederic22.hyperextreme.hook.alivedynamic.AliveDynamicRenderer.isRunning()) {
                        val musicYield = Coexist.musicCoverOn ||
                            Coexist.isCoverActiveRaw() ||
                            com.frederic22.hyperextreme.hook.alivedynamic.AliveDynamicRenderer.isMusicYielded()
                        if (!musicYield) {
                            runCatching {
                                com.frederic22.hyperextreme.hook.alivedynamic.AliveDynamicRenderer.onEnterAod(black ?: 1f)
                            }
                            log(
                                "Alive动态壁纸在跑 ⇒ 拦下 doWallpaperBlackAnim（不压黑，" +
                                    "black=${"%.2f".format(black ?: 1f)}）",
                            )
                            return null
                        }
                        log(
                            "Alive动态壁纸音乐锁屏让路中 ⇒ 放行原生 doWallpaperBlackAnim" +
                                "（black=${"%.2f".format(black ?: 1f)}）",
                        )
                    }
                    val result = chain.proceed()
                    if (show == null || black == null) return result
                    // 诊断：每次调用的 show/black 都要能复盘（状态跳变必打，同状态 2s 一条）。
                    val now = android.os.SystemClock.elapsedRealtime()
                    val s = if (show) 1 else 0
                    if (s != callLogShow || now - callLogAt >= CALL_LOG_MS) {
                        callLogShow = s
                        callLogAt = now
                        log("call show=$show black=${"%.2f".format(black)} @$now")
                    }
                    // **光栅壁纸也要这套时机**（2026-11-04）：它不做静止归位，只在这里重设基点。
                    // 与空间壁纸的开关无关，各自判各自在不在跑（没跑就是空操作）。
                    runCatching {
                        if (show) RasterRenderer.onExitAod() else RasterRenderer.onEnterAod(black)
                    }
                    val allowDynamicExit = if (show) {
                        earlyExitCoordinator.onNativeExitAod().also { allowed ->
                            if (!allowed && hasRunningDynamicChain()) {
                                val msg = "SpatialAod: 原生 doWallpaperBlackAnim(show=true) 命中提前退场幂等去重，跳过重复 onExitAod"
                                Log.w(LOG_TAG, msg)
                                HookRuntime.log(msg)
                            }
                        }
                    } else {
                        true
                    }
                    // Alive 壁纸也吃同一个时机（没在跑就是空操作；提前退场已触发时严格幂等跳过）。
                    runCatching {
                        if (show) {
                            if (allowDynamicExit) AliveRenderer.onExitAod()
                        } else {
                            AliveRenderer.onEnterAod(black)
                        }
                    }
                    // Infinity 壁纸同理（没在跑就是空操作）。
                    runCatching {
                        if (show) {
                            if (allowDynamicExit) {
                                com.frederic22.hyperextreme.hook.infinity.InfinityRenderer.onExitAod()
                            }
                        } else {
                            com.frederic22.hyperextreme.hook.infinity.InfinityRenderer.onEnterAod(black)
                        }
                    }
                    // Alive 动态壁纸同理（没在跑就是空操作）。
                    runCatching {
                        if (show) {
                            if (allowDynamicExit) {
                                com.frederic22.hyperextreme.hook.alivedynamic.AliveDynamicRenderer.onExitAod()
                            }
                        } else {
                            com.frederic22.hyperextreme.hook.alivedynamic.AliveDynamicRenderer.onEnterAod(black)
                        }
                    }
                    if (!enabled()) return result
                    runCatching {
                        if (show) {
                            logOnce("exit", "退出 AOD（回锁屏）→ 亮度复位 + 解冻")
                            SpatialRenderer.onExitAod()
                            SpatialOverlay.onExitAod()
                        } else {
                            logOnce(
                                "enter",
                                "进入 AOD（black=${"%.2f".format(black)}，" +
                                    "压暗到 ${"%.2f".format(1f - black.coerceIn(0f, 1f))}）" +
                                    "→ 先归位再冻结",
                            )
                            SpatialRenderer.onEnterAod(black)
                            SpatialOverlay.onEnterAod(black)
                        }
                    }.onFailure { log("AOD 处理异常：${it.javaClass.simpleName}: ${it.message}") }
                    return result
                }
            })
            log("已挂上（$METHOD_BLACK：AOD 进/出 → 压暗 + 主体淡出（不缩放））")
            true
        }.getOrElse {
            log("挂 $METHOD_BLACK 失败：$it")
            false
        }
    }

    private fun logOnce(key: String, msg: String) {
        if (logged.putIfAbsent(key, true) == null) log(msg)
    }

    private fun log(msg: String) = HookRuntime.log("SPATIAL AOD $msg")
}
