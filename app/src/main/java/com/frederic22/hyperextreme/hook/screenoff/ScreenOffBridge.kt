package com.frederic22.hyperextreme.hook.screenoff

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.PixelFormat
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Choreographer
import android.view.Display
import android.view.HapticFeedbackConstants
import android.view.InputEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import com.frederic22.hyperextreme.BuildConfig
import com.frederic22.hyperextreme.data.AliveDynamicFlag
import com.frederic22.hyperextreme.data.AliveFlag
import com.frederic22.hyperextreme.data.InfinityFlag
import com.frederic22.hyperextreme.data.MaskProvider
import com.frederic22.hyperextreme.hook.Coexist
import com.frederic22.hyperextreme.hook.HookRuntime
import com.frederic22.hyperextreme.hook.SpatialAod
import com.frederic22.hyperextreme.screenoff.ScreenOffConfig
import com.frederic22.hyperextreme.screenoff.ScreenOffEffect
import com.frederic22.hyperextreme.screenoff.ScreenOffRenderer
import com.frederic22.hyperextreme.screenoff.ScreenOffZone
import com.frederic22.hyperextreme.vivo.VivoPresetStore
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * 单调跨进程配置快照门禁（严格拒绝重复或倒退的 `(gen, seq)` 版本，独立抽离便于单测）。
 */
internal class ScreenOffSnapshotGate {
    private var lastGen = Long.MIN_VALUE
    private var lastSeq = Long.MIN_VALUE

    @Synchronized
    fun accept(gen: Long, seq: Long): Boolean {
        if (gen < lastGen) return false
        if (gen == lastGen && seq <= lastSeq) return false
        lastGen = gen
        lastSeq = seq
        return true
    }
}

/**
 * 冷启拉取配置失败日志节流器（独立抽离便于单测）：
 * 既避免 Direct Boot 期间高频刷屏，又确保 LSPosed 日志必然留存可读的失败原因。
 */
internal class PullFailureLogThrottle(private val minIntervalMs: Long = 15_000L) {
    private var lastLoggedAtMs = Long.MIN_VALUE

    @Synchronized
    fun shouldLog(nowUptimeMs: Long): Boolean {
        if (lastLoggedAtMs != Long.MIN_VALUE && (nowUptimeMs - lastLoggedAtMs) in 0L until minIntervalMs) {
            return false
        }
        lastLoggedAtMs = nowUptimeMs
        return true
    }

    @Synchronized
    fun reset() {
        lastLoggedAtMs = Long.MIN_VALUE
    }
}

internal enum class PostSleepDismissMode {
    /** 关闭 AOD（`doze_always_on == 0`）：系统直接断屏 `STATE_OFF`，收到 `ACTION_SCREEN_OFF` / `STATE_OFF` 立即硬撤。 */
    IMMEDIATE_ON_SCREEN_OFF,

    /** 原生 AOD 开启或状态未知：跨过 `ACTION_SCREEN_OFF` 与瞬态 `STATE_OFF`，待进入 `STATE_DOZE / STATE_DOZE_SUSPEND` 后平滑淡出。 */
    WAIT_DOZE_THEN_FADE,
}

internal data class PostSleepDismissPolicy(
    val mode: PostSleepDismissMode,
    val coverDelayMs: Long = 0L,
    val allowEarlyFinishHook: Boolean = false,
)

internal enum class WaitDozeHoldAction {
    KEEP_WAITING,
    ENTER_DOZE_FADE,
    SILENT_DISMISS_STABLE_OFF,
    TIMEOUT_FADE,
}

/**
 * `WAIT_DOZE_THEN_FADE` 轮询收敛判定器（独立抽离便于单测）：
 * - 观测到 `STATE_DOZE / STATE_DOZE_SUSPEND`：立即进入原生 AOD 平滑淡出流程；
 * - 连续观测到 `Display.STATE_OFF` 稳定达到 `stableOffThresholdMs`（默认 `700ms`）且未进入 DOZE
 *   （口袋距离传感器遮挡或点按息屏直接断屏）：提前静默撤层释放黑幕窗口，不必强等 `2200ms` 超时；
 * - 中途若脱离 `STATE_OFF`（如回到 `STATE_ON` / `STATE_UNKNOWN`），重置连续 `STATE_OFF` 起点；
 * - 超过 `maxHoldMs`（默认 `2200ms`）兜底走淡出收口。
 */
internal class WaitDozeHoldTracker(
    private val holdStartUptimeMs: Long,
    private val stableOffThresholdMs: Long = STABLE_STATE_OFF_DISMISS_MS,
    private val maxHoldMs: Long = 2_200L,
) {
    private var continuousOffSinceMs: Long = -1L

    fun evaluate(displayState: Int?, nowUptimeMs: Long): WaitDozeHoldAction {
        if (displayState == Display.STATE_DOZE || displayState == Display.STATE_DOZE_SUSPEND) {
            continuousOffSinceMs = -1L
            return WaitDozeHoldAction.ENTER_DOZE_FADE
        }
        if (displayState == Display.STATE_OFF) {
            if (continuousOffSinceMs < 0L) {
                continuousOffSinceMs = nowUptimeMs
            }
            if (nowUptimeMs - continuousOffSinceMs >= stableOffThresholdMs) {
                return WaitDozeHoldAction.SILENT_DISMISS_STABLE_OFF
            }
        } else {
            continuousOffSinceMs = -1L
        }
        return if (nowUptimeMs - holdStartUptimeMs >= maxHoldMs) {
            WaitDozeHoldAction.TIMEOUT_FADE
        } else {
            WaitDozeHoldAction.KEEP_WAITING
        }
    }

    companion object {
        const val STABLE_STATE_OFF_DISMISS_MS = 700L
    }
}

/**
 * 幂等单次睡眠放行包装器：保证无论正常播完、总超时保险丝、挂窗失败还是中途停用，
 * 被接管的 `goToSleep` 最多且必被执行一次（主动唤醒取消时则不触发）。
 */
internal class OnceSleepAction(private val action: () -> Unit) {
    private val triggered = AtomicBoolean(false)

    fun triggerOnce(): Boolean {
        if (!triggered.compareAndSet(false, true)) return false
        action()
        return true
    }

    fun isTriggered(): Boolean = triggered.get()
}

/**
 * 播放会话 `reqId` 绑定与同步取消门控（独立抽离便于单测）：
 * - 按 `powerKeyReqId` 绑定电源键移交会话，忽略过期/不匹配的 `CANCEL` 广播；
 * - 取消瞬间立即原子推进 `token` 并置 `cancelled = true`，配合主线程同步撤层，
 *   确保动画结束准备提交 `sleepOnce` 前的二次有效性校验必能拦下已取消会话。
 */
internal class ScreenOffSessionGate {
    private val lock = Any()
    private var active = false
    private var tokenSeq = 0L
    private var activeReqId = 0L
    private var cancelled = false
    private val revokedReqIds = LinkedHashSet<Long>(32)

    private fun recordRevokedLocked(reqId: Long) {
        if (reqId <= 0L) return
        revokedReqIds.remove(reqId)
        revokedReqIds.add(reqId)
        while (revokedReqIds.size > 32) {
            val oldest = revokedReqIds.iterator().next()
            revokedReqIds.remove(oldest)
        }
    }

    fun isPowerKeyReqRevoked(reqId: Long): Boolean = synchronized(lock) {
        reqId > 0L && revokedReqIds.contains(reqId)
    }

    fun tryBegin(powerKeyReqId: Long = 0L): Long? = synchronized(lock) {
        if (active) return null
        if (powerKeyReqId > 0L && revokedReqIds.contains(powerKeyReqId)) return null
        active = true
        cancelled = false
        tokenSeq++
        activeReqId = if (powerKeyReqId > 0L) powerKeyReqId else 0L
        tokenSeq
    }

    fun currentToken(): Long = synchronized(lock) { tokenSeq }

    fun isActive(): Boolean = synchronized(lock) { active }

    fun isValid(token: Long): Boolean = synchronized(lock) {
        active && tokenSeq == token && !cancelled
    }

    /** 主动亮屏/解锁或停用中断：立即推进会话代次并标为已取消。 */
    fun cancelAll(): Boolean = synchronized(lock) {
        val wasActive = active
        if (activeReqId > 0L) recordRevokedLocked(activeReqId)
        tokenSeq++
        cancelled = true
        active = false
        activeReqId = 0L
        wasActive
    }

    /**
     * 按 `reqId` 精确取消：
     * - 无条件登记 `reqId` 为已撤销，确保迟到/乱序的 `ACTION_POWER_KEY_SLEEP(reqId)` 被拒绝；
     * - 仅当当前活跃会话绑定了相同 `reqId` 时才打断当前会话并返回 `true`。
     */
    fun cancelMatchingReqId(reqId: Long): Boolean = synchronized(lock) {
        if (reqId <= 0L) return false
        recordRevokedLocked(reqId)
        if (!active || activeReqId != reqId) return false
        tokenSeq++
        cancelled = true
        active = false
        activeReqId = 0L
        true
    }

    /** 正常结束撤层或兜底放行后收口会话。 */
    fun finish(token: Long): Boolean = synchronized(lock) {
        if (tokenSeq != token) return false
        tokenSeq++
        active = false
        activeReqId = 0L
        true
    }
}

internal data class NormalizedTapOrigin(
    val normX: Float,
    val normY: Float,
)

internal data class DoubleTapConsumeResult(
    val origin: NormalizedTapOrigin?,
    val fallbackReason: String? = null,
    val sleepReason: Int? = null,
    val desktopSourceOk: Boolean = false,
    val lockscreenSourceOk: Boolean = false,
)

/**
 * 轻量双击运动学 + 来源交叉校验追踪器（独立抽离便于单测）：
 * - 仅处理单指 `DOWN / UP / POINTER_DOWN / CANCEL`，首行跳过全部 `ACTION_MOVE`（零 120Hz 滑动开销）；
 * - 按 `downTime` / `eventTime` 自动去重同一手势被多路通道重复送达的情况；
 * - 第 2 击 `ACTION_DOWN` 落在合法双击时间窗与 `doubleTapSlop` 内即立刻确认坐标（适配 HyperOS 4 桌面在第 2 击按下瞬间即触发 `goToSleep` 的时序）；
 *   保留第 2 击 `ACTION_UP` 刷新坐标以兼容锁屏 `DoubleTapHelper`；若第 2 击转为拖拽 / 多指 / `ACTION_CANCEL` 立即撤销；
 * - 严格拦截显式非触摸原因（`2/3/5/6`）与无来源背书的真实电源键（`4`）；极新鲜（`<= 250ms`）且非电源键/非超时的合法双击可直接放行。
 */
internal class DoubleTapTracker(
    @Volatile private var touchSlopPx: Float = 48f,
    @Volatile private var doubleTapSlopPx: Float = 280f,
) {
    private val lock = Any()

    private var hasPendingDown = false
    private var pendingDownTimeMs = 0L
    private var pendingDownX = 0f
    private var pendingDownY = 0f
    private var pendingMultiTouch = false
    private var pendingSecondTapConfirmed = false

    private var lastUpDownTimeMs = Long.MIN_VALUE
    private var lastUpEventTimeMs = Long.MIN_VALUE

    private var hasLastTap = false
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var lastTapEventTimeMs = 0L

    private var hasConfirmedDoubleTap = false
    private var confirmedDownTimeMs = Long.MIN_VALUE
    private var confirmedNormX = 0.5f
    private var confirmedNormY = 0.5f
    private var confirmedUptimeMs = 0L

    private var lastDesktopSourceUptimeMs = 0L
    private var lastLockscreenSourceUptimeMs = 0L

    fun updateSlops(touchSlop: Float, doubleTapSlop: Float) {
        if (touchSlop.isFinite() && touchSlop > 0f) {
            touchSlopPx = max(touchSlop * 1.5f, 36f)
        }
        if (doubleTapSlop.isFinite() && doubleTapSlop > 0f) {
            doubleTapSlopPx = max(doubleTapSlop, 240f)
        }
    }

    fun onTouchAction(
        actionMasked: Int,
        pointerCount: Int,
        rawX: Float,
        rawY: Float,
        downTimeMs: Long,
        eventTimeMs: Long,
        nowUptimeMs: Long,
        screenW: Int,
        screenH: Int,
        fromLockscreen: Boolean = false,
    ): Boolean {
        if (actionMasked != MotionEvent.ACTION_DOWN &&
            actionMasked != MotionEvent.ACTION_UP &&
            actionMasked != MotionEvent.ACTION_POINTER_DOWN &&
            actionMasked != MotionEvent.ACTION_CANCEL
        ) {
            return false
        }
        if (!rawX.isFinite() || !rawY.isFinite()) return false

        synchronized(lock) {
            when (actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (downTimeMs > 0L && downTimeMs == pendingDownTimeMs && hasPendingDown) {
                        // 全局 InputMonitor 已先确认同一击（同 downTime）时，允许锁屏 Hook 在同一锁内补记锁屏来源凭据；
                        // 普通单击因为 confirmedDownTimeMs != downTimeMs 仍返回 false，绝不误发凭据。
                        val sameConfirmed = hasConfirmedDoubleTap && confirmedDownTimeMs == downTimeMs
                        if (sameConfirmed && fromLockscreen) {
                            lastLockscreenSourceUptimeMs = nowUptimeMs
                        }
                        return sameConfirmed
                    }
                    hasPendingDown = true
                    pendingDownTimeMs = downTimeMs
                    pendingDownX = rawX
                    pendingDownY = rawY
                    pendingMultiTouch = pointerCount > 1
                    pendingSecondTapConfirmed = false

                    // HyperOS 4 桌面双击在「第 2 击 ACTION_DOWN」即触发 goToSleep，早于第 2 击 ACTION_UP 25~60ms；
                    // 在第 2 击单指按下命中时间窗与位移窗时立刻确认坐标，后续若演变为多指/拖拽/取消再撤销。
                    if (!pendingMultiTouch &&
                        pointerCount <= 1 &&
                        hasLastTap &&
                        screenW > 0 &&
                        screenH > 0
                    ) {
                        val gap = downTimeMs - lastTapEventTimeMs
                        val tapDist = hypot((rawX - lastTapX).toDouble(), (rawY - lastTapY).toDouble()).toFloat()
                        if (gap in MIN_DOUBLE_TAP_DOWN_GAP_MS..MAX_DOUBLE_TAP_INTERVAL_MS &&
                            tapDist <= doubleTapSlopPx
                        ) {
                            confirmedNormX = (rawX / screenW.toFloat()).coerceIn(0.02f, 0.98f)
                            confirmedNormY = (rawY / screenH.toFloat()).coerceIn(0.02f, 0.98f)
                            confirmedUptimeMs = nowUptimeMs
                            confirmedDownTimeMs = downTimeMs
                            hasConfirmedDoubleTap = true
                            pendingSecondTapConfirmed = true
                            if (fromLockscreen) {
                                lastLockscreenSourceUptimeMs = nowUptimeMs
                            }
                            return true
                        }
                    }
                    return false
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    val matchesConfirmed = pendingSecondTapConfirmed ||
                        (downTimeMs > 0L && downTimeMs == confirmedDownTimeMs)
                    pendingMultiTouch = true
                    pendingSecondTapConfirmed = false
                    hasLastTap = false
                    if (matchesConfirmed) {
                        hasConfirmedDoubleTap = false
                        confirmedDownTimeMs = Long.MIN_VALUE
                        confirmedUptimeMs = 0L
                        lastLockscreenSourceUptimeMs = 0L
                        lastDesktopSourceUptimeMs = 0L
                    }
                    return false
                }

                MotionEvent.ACTION_CANCEL -> {
                    val matchesConfirmed = pendingSecondTapConfirmed ||
                        (downTimeMs > 0L && downTimeMs == confirmedDownTimeMs)
                    hasPendingDown = false
                    pendingMultiTouch = false
                    pendingSecondTapConfirmed = false
                    hasLastTap = false
                    if (matchesConfirmed) {
                        hasConfirmedDoubleTap = false
                        confirmedDownTimeMs = Long.MIN_VALUE
                        confirmedUptimeMs = 0L
                        lastLockscreenSourceUptimeMs = 0L
                        lastDesktopSourceUptimeMs = 0L
                    }
                    return false
                }

                MotionEvent.ACTION_UP -> {
                    if (downTimeMs > 0L &&
                        downTimeMs == lastUpDownTimeMs &&
                        abs(eventTimeMs - lastUpEventTimeMs) < DUPLICATE_EVENT_WINDOW_MS
                    ) {
                        // 全局 InputMonitor 已先处理同一击抬手时，允许锁屏 Hook 为该已确认手势补记来源凭据。
                        val sameConfirmed = hasConfirmedDoubleTap && confirmedDownTimeMs == downTimeMs
                        if (sameConfirmed && fromLockscreen) {
                            lastLockscreenSourceUptimeMs = nowUptimeMs
                        }
                        return sameConfirmed
                    }
                    val hadDown = hasPendingDown
                    val wasMulti = pendingMultiTouch
                    val wasSecondConfirmed = pendingSecondTapConfirmed
                    val downX = pendingDownX
                    val downY = pendingDownY
                    hasPendingDown = false
                    pendingMultiTouch = false
                    pendingSecondTapConfirmed = false

                    val pressDuration = eventTimeMs - downTimeMs
                    val movedDist = hypot((rawX - downX).toDouble(), (rawY - downY).toDouble()).toFloat()
                    val cleanTap = hadDown &&
                        !wasMulti &&
                        pointerCount <= 1 &&
                        pressDuration in 0L..MAX_TAP_DURATION_MS &&
                        movedDist <= touchSlopPx &&
                        screenW > 0 &&
                        screenH > 0

                    if (!cleanTap) {
                        hasLastTap = false
                        if (wasSecondConfirmed || (downTimeMs > 0L && downTimeMs == confirmedDownTimeMs)) {
                            hasConfirmedDoubleTap = false
                            confirmedDownTimeMs = Long.MIN_VALUE
                            confirmedUptimeMs = 0L
                            lastLockscreenSourceUptimeMs = 0L
                            lastDesktopSourceUptimeMs = 0L
                        }
                        return false
                    }

                    lastUpDownTimeMs = downTimeMs
                    lastUpEventTimeMs = eventTimeMs

                    val interval = eventTimeMs - lastTapEventTimeMs
                    val tapDist = hypot((rawX - lastTapX).toDouble(), (rawY - lastTapY).toDouble()).toFloat()
                    if (hasLastTap &&
                        (wasSecondConfirmed ||
                            (interval in MIN_DOUBLE_TAP_INTERVAL_MS..MAX_DOUBLE_TAP_INTERVAL_MS &&
                                tapDist <= doubleTapSlopPx))
                    ) {
                        confirmedNormX = (rawX / screenW.toFloat()).coerceIn(0.02f, 0.98f)
                        confirmedNormY = (rawY / screenH.toFloat()).coerceIn(0.02f, 0.98f)
                        confirmedUptimeMs = nowUptimeMs
                        confirmedDownTimeMs = downTimeMs
                        hasConfirmedDoubleTap = true
                        hasLastTap = false
                        if (fromLockscreen) {
                            lastLockscreenSourceUptimeMs = nowUptimeMs
                        }
                        return true
                    } else {
                        hasLastTap = true
                        lastTapX = rawX
                        lastTapY = rawY
                        lastTapEventTimeMs = eventTimeMs
                        return false
                    }
                }
            }
        }
        return false
    }

    fun markDesktopToggleLock(nowUptimeMs: Long) {
        synchronized(lock) {
            lastDesktopSourceUptimeMs = nowUptimeMs
        }
    }

    fun markLockscreenTapUp(nowUptimeMs: Long) {
        synchronized(lock) {
            lastLockscreenSourceUptimeMs = nowUptimeMs
        }
    }

    fun clear() {
        synchronized(lock) {
            hasPendingDown = false
            pendingDownTimeMs = 0L
            pendingMultiTouch = false
            pendingSecondTapConfirmed = false
            hasLastTap = false
            hasConfirmedDoubleTap = false
            confirmedDownTimeMs = Long.MIN_VALUE
            confirmedUptimeMs = 0L
            lastDesktopSourceUptimeMs = 0L
            lastLockscreenSourceUptimeMs = 0L
        }
    }

    fun consumeIfDoubleTap(sleepReason: Int?, nowUptimeMs: Long): NormalizedTapOrigin? =
        consumeDetailed(sleepReason, nowUptimeMs).origin

    fun consumeDetailed(sleepReason: Int?, nowUptimeMs: Long): DoubleTapConsumeResult {
        synchronized(lock) {
            val hadConfirmed = hasConfirmedDoubleTap
            val normX = confirmedNormX
            val normY = confirmedNormY
            val confirmedAt = confirmedUptimeMs
            val desktopAt = lastDesktopSourceUptimeMs
            val lockscreenAt = lastLockscreenSourceUptimeMs

            // 无论是否命中，本次 goToSleep 消费后立即原子清空，杜绝陈旧坐标串用到下一次非双击熄屏
            hasConfirmedDoubleTap = false
            pendingSecondTapConfirmed = false
            hasLastTap = false
            confirmedDownTimeMs = Long.MIN_VALUE
            confirmedUptimeMs = 0L
            lastDesktopSourceUptimeMs = 0L
            lastLockscreenSourceUptimeMs = 0L

            val desktopOk = (nowUptimeMs - desktopAt) in 0L..MAX_SOURCE_FRESHNESS_MS
            val lockscreenOk = (nowUptimeMs - lockscreenAt) in 0L..MAX_SOURCE_FRESHNESS_MS
            val hasTrustedSource = desktopOk || lockscreenOk

            if (sleepReason != null && isStrictNonTouchSleepReason(sleepReason)) {
                return DoubleTapConsumeResult(
                    origin = null,
                    fallbackReason = "reason($sleepReason)",
                    sleepReason = sleepReason,
                    desktopSourceOk = desktopOk,
                    lockscreenSourceOk = lockscreenOk,
                )
            }

            // HyperOS 桌面双击经 ToggleManagerController(TOGGLE_LOCK=10) 调 goToSleep(JII) 时 reason=4；
            // 有明确桌面/锁屏双击来源背书时放行 reason=4，否则视为真实电源键/系统非触摸熄屏回退随机。
            if (sleepReason == REASON_POWER_BUTTON && !hasTrustedSource) {
                return DoubleTapConsumeResult(
                    origin = null,
                    fallbackReason = "reason(4)",
                    sleepReason = sleepReason,
                    desktopSourceOk = desktopOk,
                    lockscreenSourceOk = lockscreenOk,
                )
            }
            if (!hadConfirmed) {
                return DoubleTapConsumeResult(
                    origin = null,
                    fallbackReason = "no-doubletap",
                    sleepReason = sleepReason,
                    desktopSourceOk = desktopOk,
                    lockscreenSourceOk = lockscreenOk,
                )
            }
            val tapAge = nowUptimeMs - confirmedAt
            if (tapAge !in 0L..MAX_DOUBLE_TAP_FRESHNESS_MS) {
                return DoubleTapConsumeResult(
                    origin = null,
                    fallbackReason = "stale(${tapAge}ms)",
                    sleepReason = sleepReason,
                    desktopSourceOk = desktopOk,
                    lockscreenSourceOk = lockscreenOk,
                )
            }
            // 对极新鲜（<= 250ms）的合法双击运动学坐标：若非电源键且非显式非触摸原因，直接放行以兼容 HyperOS 4 桌面直调新路径
            val allowFreshNonPower = sleepReason != REASON_POWER_BUTTON &&
                tapAge in 0L..MAX_UNVERIFIED_NON_POWER_FRESHNESS_MS
            if (!hasTrustedSource && !allowFreshNonPower) {
                return DoubleTapConsumeResult(
                    origin = null,
                    fallbackReason = "no-source",
                    sleepReason = sleepReason,
                    desktopSourceOk = desktopOk,
                    lockscreenSourceOk = lockscreenOk,
                )
            }
            return DoubleTapConsumeResult(
                origin = NormalizedTapOrigin(normX, normY),
                fallbackReason = null,
                sleepReason = sleepReason,
                desktopSourceOk = desktopOk,
                lockscreenSourceOk = lockscreenOk,
            )
        }
    }

    companion object {
        const val MAX_TAP_DURATION_MS = 280L
        const val MIN_DOUBLE_TAP_DOWN_GAP_MS = 15L
        const val MIN_DOUBLE_TAP_INTERVAL_MS = 40L
        const val MAX_DOUBLE_TAP_INTERVAL_MS = 420L
        const val MAX_DOUBLE_TAP_FRESHNESS_MS = 350L
        const val MAX_UNVERIFIED_NON_POWER_FRESHNESS_MS = 250L
        const val MAX_SOURCE_FRESHNESS_MS = 150L
        const val REASON_POWER_BUTTON = 4
        private const val DUPLICATE_EVENT_WINDOW_MS = 35L

        // 明确的非触摸熄屏原因：TIMEOUT(2) / LID_SWITCH(3) / HDMI(5) / SLEEP_BUTTON(6)
        fun isStrictNonTouchSleepReason(reason: Int): Boolean =
            reason == 2 || reason == 3 || reason == 5 || reason == 6
    }
}

/**
 * 串行化配置快照应用协调器（独立抽离便于单测）：
 * 将 Provider 拉取与广播入口的版本门禁（[ScreenOffSnapshotGate.accept]）、配置赋值与启停副作用
 * 全部串行投递到同一执行队列，彻底杜绝冷启动旧版本线程覆盖刚收到的 `enabled=false`。
 */
internal class SnapshotApplyCoordinator(
    private val enqueue: (() -> Unit) -> Unit,
    private val gate: ScreenOffSnapshotGate = ScreenOffSnapshotGate(),
    private val onApply: (encoded: String, gen: Long, seq: Long, source: String) -> Unit,
) {
    fun submit(encoded: String?, gen: Long, seq: Long, source: String) {
        if (encoded.isNullOrBlank()) return
        enqueue {
            if (!gate.accept(gen, seq)) return@enqueue
            onApply(encoded, gen, seq, source)
        }
    }
}

/**
 * 串行化的按需 InputMonitor 启停状态机（独立抽离便于单测）：
 * 所有启停判定与创建/销毁均串行投递到同一执行队列，每次执行按最新期望状态 reconcile，
 * 消除「灭屏瞬间再亮屏」时旧 dispose 覆盖新 start 导致监听器永久缺失的竞态。
 */
internal class TapMonitorCoordinator(
    private val enqueue: (() -> Unit) -> Unit,
    private val isDesiredActive: () -> Boolean,
    private val onStart: () -> Boolean,
    private val onDispose: () -> Unit,
    private val onClearTracker: () -> Unit,
) {
    @Volatile private var active = false
    @Volatile private var unavailable = false

    fun isActive(): Boolean = active
    fun isUnavailable(): Boolean = unavailable

    fun requestSync(clearIfInactive: Boolean = false) {
        enqueue {
            reconcile(clearIfInactive)
        }
    }

    private fun reconcile(clearIfInactive: Boolean) {
        val want = isDesiredActive()
        if (!want) {
            if (clearIfInactive) onClearTracker()
            if (active) {
                active = false
                onDispose()
            }
            return
        }
        if (active || unavailable) return
        if (onStart()) {
            active = true
        } else {
            active = false
            unavailable = true
        }
    }
}

/**
 * 与 Alive / Infinity 平级的独立熄屏特效 SystemUI 桥接（不 Hook `system_server`）：
 *
 * 1. 显式应用制：默认 `enabled = false`，仅当用户主动点击「应用」后生效；
 * 2. 强制平级互斥：只要 Alive 照片 / Alive 动态 / Infinity 任一生效，或处于音乐锁屏封面 / 省电模式，
 *    立即放行原生熄屏，不叠加干扰；
 * 3. API 37 截屏主通道：首选 `WindowManagerGlobal.getWindowManagerService().captureDisplay(DEFAULT_DISPLAY, ...)`
 *    （无需 Display Token），并保留 `ScreenCapture` / `SurfaceControl` 兼容与异常兜底放行；
 * 4. 关键节点统一使用 `Log.w("MaskSwapHook", ...)`，突破真机 `[log.tag]: [W]` 静默过滤。
 */
internal object ScreenOffBridge {

    private const val LOG_TAG = "MaskSwapHook"
    private const val MODULE_PACKAGE = BuildConfig.APPLICATION_ID
    private const val CAPTURE_MAX_SHORT_SIDE = 540
    private const val CAPTURE_TIMEOUT_MS = 600L
    private const val MIN_TOTAL_FUSE_MS = 2200L
    private const val POST_END_HOLD_MAX_MS = 1200L
    private const val COMPAT_POST_END_HOLD_MAX_MS = 2200L
    private const val DYNAMIC_AOD_INTRO_SKIP_WINDOW_MS = 2500L
    private const val ALIVE_PHOTO_AOD_COVER_DELAY_MS = 350L
    private const val FULL_AOD_COVER_DELAY_MS = 900L
    private const val COMPAT_FADEOUT_DURATION_MS = 220L
    private const val CLS_DOUBLE_TAP = "com.android.keyguard.DoubleTapHelper"
    private const val CLS_TOGGLE_CONTROLLER = "com.android.systemui.statusbar.ToggleManagerController"
    private const val ACTION_TRIGGER_TOGGLE = "com.miui.app.ExtraStatusBarManager.action_TRIGGER_TOGGLE"
    private const val EXTRA_TOGGLE_ID = "com.miui.app.ExtraStatusBarManager.extra_TOGGLE_ID"
    private const val TOGGLE_LOCK = 10
    private val LAUNCHER_PACKAGES = setOf(
        "com.miui.home",
        "com.mi.android.globallauncher",
        "com.miui.fliphome",
    )

    private val installed = AtomicBoolean(false)
    private val receiversRegistered = AtomicBoolean(false)
    private val receiverRegLock = Any()
    private var cfgRxRegistered = false
    private var displayListenerRegistered = false
    private var screenRxRegistered = false
    private var powerKeyRxRegistered = false
    private var coexistListenerRegistered = false
    private val initialPullRunning = AtomicBoolean(false)
    @Volatile
    private var initialPullSucceeded = false
    private val bypassUntilUptime = AtomicLong(0L)
    private val inBypass = ThreadLocal<Boolean>()
    private val snapshotGate = ScreenOffSnapshotGate()
    private val snapshotHandler by lazy { Handler(Looper.getMainLooper()) }
    private val snapshotCoordinator = SnapshotApplyCoordinator(
        enqueue = { task -> snapshotHandler.post(task) },
        gate = snapshotGate,
        onApply = { encoded, gen, seq, source ->
            applySnapshotSerialized(encoded, gen, seq, source)
        },
    )
    private val doubleTapTracker = DoubleTapTracker()

    private val tapMonitorLock = Any()
    @Volatile
    private var hostClassLoader: ClassLoader? = null
    @Volatile
    private var latestForceScreenOff = false
    private var tapHandlerThread: HandlerThread? = null
    private var tapHandler: Handler? = null
    private var activeInputMonitor: Any? = null
    private var activeInputReceiver: Any? = null
    private val tapMonitorCoordinator = TapMonitorCoordinator(
        enqueue = { task -> ensureTapHandler().post(task) },
        isDesiredActive = {
            !latestForceScreenOff &&
                isFollowTapActive() &&
                (resolvePowerManager()?.isInteractive != false)
        },
        onStart = { startDedicatedTapMonitorOnTapThread() },
        onDispose = { disposeTapMonitorLocked() },
        onClearTracker = { doubleTapTracker.clear() },
    )

    private val captureExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "he-screenoff-cap").apply { isDaemon = true }
    }

    @Volatile
    private var currentConfig: ScreenOffConfig = ScreenOffConfig()

    @Volatile
    private var cachedPowerManager: PowerManager? = null

    @Volatile
    private var player: OverlayPlayer? = null

    /** 最近一次非亮屏（OFF / DOZE / DOZE_SUSPEND）显示状态，用于区分黑屏/非全屏 AOD 唤醒。 */
    @Volatile
    private var lastNonOnDisplayState: Int = Display.STATE_UNKNOWN

    /** 最近一次熄屏特效播完并释放原生灭屏的 uptime（用于通知动态壁纸跳过残缺入场动画）。 */
    @Volatile
    private var lastScreenOffFxFinishedUptimeMs = 0L

    private val pullFailureLogThrottle = PullFailureLogThrottle(minIntervalMs = 15_000L)
    private val pendingUnlockRetry = AtomicBoolean(false)

    internal fun shouldTriggerInitialPullOnSystemAction(action: String?): Boolean =
        action == Intent.ACTION_USER_UNLOCKED ||
            action == Intent.ACTION_SCREEN_ON ||
            action == Intent.ACTION_USER_PRESENT

    /**
     * 供 `InfinityRenderer` / `AliveDynamicRenderer` 在 `enterAodInternal()` 中查询：
     * 仅当「兼容动态壁纸」开启且刚刚播完熄屏特效（2500ms 窗口内）时返回 `true`，
     * 指示渲染器以 `animate = false` 直接落位 AOD 稳态。
     */
    fun shouldSkipDynamicAodIntro(): Boolean {
        val cfg = currentConfig
        if (!cfg.enabled || !cfg.compatDynamicWallpaper) return false
        val at = lastScreenOffFxFinishedUptimeMs
        return at > 0L && (SystemClock.uptimeMillis() - at) in 0L..DYNAMIC_AOD_INTRO_SKIP_WINDOW_MS
    }

    internal fun recordScreenOffFxFinishedNow() {
        lastScreenOffFxFinishedUptimeMs = SystemClock.uptimeMillis()
    }

    internal fun clearScreenOffFxFinished() {
        lastScreenOffFxFinishedUptimeMs = 0L
    }

    private fun logDiag(msg: String) {
        Log.w(LOG_TAG, msg)
        HookRuntime.log(msg)
    }

    fun install(module: XposedModule, loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        hostClassLoader = loader
        ensureReceiversRegistered()
        triggerInitialConfigPullAsync("install")

        val pmClass = runCatching {
            Class.forName("android.os.PowerManager", false, loader)
        }.getOrElse { PowerManager::class.java }

        var hooked = 0
        val methods = pmClass.declaredMethods.filter { it.name == "goToSleep" }
        for (method in methods) {
            runCatching {
                method.isAccessible = true
                module.hook(method).intercept(GoToSleepHooker(method))
                hooked++
            }
        }
        val aodHooks = installAodReadOnlyObservers(module, loader)
        val tapHooks = installTapTrackingHooks(module, loader)
        logDiag(
            "ScreenOff(sysui): PowerManager#goToSleep 已挂接 $hooked 个重载，AOD 只读观察挂接 $aodHooks 处，双击坐标观察挂接 $tapHooks 处",
        )
    }

    private fun isFollowTapActive(): Boolean {
        val cfg = currentConfig
        return cfg.enabled && cfg.zone == ScreenOffZone.FOLLOW_TAP.index
    }

    private fun currentDisplaySize(ctx: Context?): Pair<Int, Int> {
        if (ctx != null) {
            runCatching {
                val wm = ctx.getSystemService(WindowManager::class.java)
                val bounds = wm?.currentWindowMetrics?.bounds
                if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                    return bounds.width() to bounds.height()
                }
            }
        }
        val dm = Resources.getSystem().displayMetrics
        return dm.widthPixels.coerceAtLeast(1) to dm.heightPixels.coerceAtLeast(1)
    }

    private val intentGetSenderMethod: Method? by lazy {
        runCatching { Intent::class.java.getMethod("getSender") }.getOrNull()
    }

    private val isMiuiHyperOsEnv: Boolean by lazy {
        isMiuiOrHyperOs(
            miuiVersionName = HookRuntime.systemProperty("ro.miui.ui.version.name"),
            hyperOsVersionName = HookRuntime.systemProperty("ro.mi.os.version.name"),
        )
    }

    internal fun isMiuiOrHyperOs(miuiVersionName: String?, hyperOsVersionName: String?): Boolean =
        !miuiVersionName.isNullOrBlank() || !hyperOsVersionName.isNullOrBlank()

    private fun readIntentSender(intent: Intent): String? =
        runCatching { intentGetSenderMethod?.invoke(intent) as? String }.getOrNull()

    internal fun resolveDesktopToggleSender(
        sdkInt: Int,
        sentFromPackage: String?,
        intentSender: String?,
        isMiuiHyperOs: Boolean = true,
    ): String? {
        if (sdkInt >= 34 && !sentFromPackage.isNullOrBlank()) {
            return sentFromPackage
        }
        if (!isMiuiHyperOs) return null
        return intentSender?.takeIf { it.isNotBlank() }
    }

    internal fun isTrustedDesktopToggleSender(
        sdkInt: Int,
        sentFromPackage: String?,
        intentSender: String? = null,
        isMiuiHyperOs: Boolean = true,
    ): Boolean {
        val resolved = resolveDesktopToggleSender(sdkInt, sentFromPackage, intentSender, isMiuiHyperOs)
            ?: return false
        val fromVerifiedChannel =
            (sdkInt >= 34 && !sentFromPackage.isNullOrBlank()) ||
                (isMiuiHyperOs && !intentSender.isNullOrBlank())
        return fromVerifiedChannel && resolved in LAUNCHER_PACKAGES
    }

    private fun feedMotionEvent(
        ev: MotionEvent,
        ctx: Context?,
        fromLockscreen: Boolean = false,
    ): Boolean {
        val action = ev.actionMasked
        if (action != MotionEvent.ACTION_DOWN &&
            action != MotionEvent.ACTION_UP &&
            action != MotionEvent.ACTION_POINTER_DOWN &&
            action != MotionEvent.ACTION_CANCEL
        ) {
            return false
        }
        val (sw, sh) = currentDisplaySize(ctx ?: HookRuntime.appContext())
        return doubleTapTracker.onTouchAction(
            actionMasked = action,
            pointerCount = ev.pointerCount,
            rawX = ev.rawX,
            rawY = ev.rawY,
            downTimeMs = ev.downTime,
            eventTimeMs = ev.eventTime,
            nowUptimeMs = SystemClock.uptimeMillis(),
            screenW = sw,
            screenH = sh,
            fromLockscreen = fromLockscreen,
        )
    }

    /**
     * 只读旁路安装：
     * 1. 锁屏 `DoubleTapHelper#onTouchEvent(MotionEvent)`：直接记录锁屏双击坐标与来源；
     * 2. 桌面 `ToggleManagerController` 广播接收器：识别桌面包发起的 `TOGGLE_LOCK(10)` 来源；
     * 3. 降级兜底 `android.view.InputEventReceiver#dispatchInputEvent(int, InputEvent)`：
     *    仅在按需 `InputMonitor` 未激活且开启「跟随点击」时生效，零额外 IPC / 零隐藏 API stub。
     */
    @android.annotation.SuppressLint("BlockedPrivateApi", "PrivateApi")
    private fun installTapTrackingHooks(module: XposedModule, loader: ClassLoader): Int {
        var count = 0

        // 1. Lockscreen DoubleTapHelper#onTouchEvent(MotionEvent)
        runCatching {
            val cls = Class.forName(CLS_DOUBLE_TAP, false, loader)
            val m = cls.getDeclaredMethod("onTouchEvent", MotionEvent::class.java)
            m.isAccessible = true
            module.hook(m).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    if (isFollowTapActive()) {
                        val ev = chain.getArg(0) as? MotionEvent
                        if (ev != null) {
                            val action = ev.actionMasked
                            if (action == MotionEvent.ACTION_DOWN ||
                                action == MotionEvent.ACTION_UP ||
                                action == MotionEvent.ACTION_POINTER_DOWN ||
                                action == MotionEvent.ACTION_CANCEL
                            ) {
                                // 传入 fromLockscreen = true，在同一把锁内原子确认/补记锁屏来源凭据或撤销手势
                                feedMotionEvent(ev, HookRuntime.appContext(), fromLockscreen = true)
                            }
                        }
                    }
                    return chain.proceed()
                }
            })
            count++
        }

        // 2. Desktop ToggleManagerController BroadcastReceiver#onReceive(Context, Intent)
        runCatching {
            val receivers = resolveToggleReceiverClasses(loader)
            for (cls in receivers) {
                val onReceive = runCatching {
                    cls.getDeclaredMethod("onReceive", Context::class.java, Intent::class.java)
                }.getOrNull() ?: continue
                onReceive.isAccessible = true
                module.hook(onReceive).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        if (isFollowTapActive()) {
                            val intent = chain.getArg(1) as? Intent
                            if (intent?.action == ACTION_TRIGGER_TOGGLE &&
                                intent.getIntExtra(EXTRA_TOGGLE_ID, -1) == TOGGLE_LOCK
                            ) {
                                val sentFrom = if (Build.VERSION.SDK_INT >= 34) {
                                    val rxObj = chain.thisObject as? BroadcastReceiver
                                    runCatching { rxObj?.sentFromPackage }.getOrNull()
                                } else {
                                    null
                                }
                                // 仅在已确认的 MIUI/HyperOS 环境且 sentFromPackage 为 null 时回退反射读取 AMS 写入的 Intent#getSender()
                                val intentSender = if (sentFrom.isNullOrBlank() && isMiuiHyperOsEnv) {
                                    readIntentSender(intent)
                                } else {
                                    null
                                }
                                if (isTrustedDesktopToggleSender(
                                        sdkInt = Build.VERSION.SDK_INT,
                                        sentFromPackage = sentFrom,
                                        intentSender = intentSender,
                                        isMiuiHyperOs = isMiuiHyperOsEnv,
                                    )
                                ) {
                                    doubleTapTracker.markDesktopToggleLock(SystemClock.uptimeMillis())
                                }
                            }
                        }
                        return chain.proceed()
                    }
                })
                count++
            }
        }

        // 3. Fallback global SPY observer via framework InputEventReceiver#dispatchInputEvent
        runCatching {
            val cls = Class.forName("android.view.InputEventReceiver", false, loader)
            val m = cls.getDeclaredMethod(
                "dispatchInputEvent",
                Int::class.javaPrimitiveType,
                InputEvent::class.java,
            )
            m.isAccessible = true
            module.hook(m).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    if (isFollowTapActive() && !tapMonitorCoordinator.isActive()) {
                        val ev = chain.getArg(1) as? MotionEvent
                        if (ev != null) {
                            feedMotionEvent(ev, HookRuntime.appContext())
                        }
                    }
                    return chain.proceed()
                }
            })
            count++
        }

        return count
    }

    private fun resolveToggleReceiverClasses(loader: ClassLoader): List<Class<*>> {
        val result = LinkedHashSet<Class<*>>()
        val host = runCatching { Class.forName(CLS_TOGGLE_CONTROLLER, false, loader) }.getOrNull()
            ?: return emptyList()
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
        return result.toList()
    }

    private fun ensureTapHandler(): Handler {
        synchronized(tapMonitorLock) {
            tapHandler?.let { return it }
            val thread = HandlerThread("he-screenoff-tap").apply {
                isDaemon = true
                start()
            }
            val h = Handler(thread.looper)
            tapHandlerThread = thread
            tapHandler = h
            return h
        }
    }

    /**
     * 按需启停独立 `InputMonitor`：
     * - 仅在 `enabled && zone == FOLLOW_TAP` 且亮屏时创建；
     * - 停用、切走触发区域或灭屏时立即 `dispose()`，绝不常驻；
     * - 所有启停判定与实际创建/销毁均经 [tapMonitorCoordinator] 串行到同一后台 `Handler`，
     *   每次执行按最新期望状态 reconcile，彻底消除灭屏瞬间再亮屏导致的监听器缺失竞态。
     */
    private fun syncTapMonitorState(forceScreenOff: Boolean = false) {
        latestForceScreenOff = forceScreenOff
        val clearIfInactive = forceScreenOff || !isFollowTapActive()
        val hasHandler = synchronized(tapMonitorLock) { tapHandler != null }
        if (!hasHandler && (forceScreenOff || !isFollowTapActive())) {
            if (clearIfInactive) doubleTapTracker.clear()
            return
        }
        tapMonitorCoordinator.requestSync(clearIfInactive = clearIfInactive)
    }

    @android.annotation.SuppressLint("BlockedPrivateApi", "PrivateApi")
    private fun startDedicatedTapMonitorOnTapThread(): Boolean {
        val ctx = HookRuntime.appContext() ?: return false
        val loader = hostClassLoader ?: ctx.classLoader ?: return false
        runCatching {
            val vc = ViewConfiguration.get(ctx)
            doubleTapTracker.updateSlops(vc.scaledTouchSlop.toFloat(), vc.scaledDoubleTapSlop.toFloat())
        }
        synchronized(tapMonitorLock) {
            var monitorCompat: Any? = null
            try {
                val monitorCls = Class.forName(
                    "com.android.systemui.shared.system.InputMonitorCompat",
                    false,
                    loader,
                )
                val listenerCls = Class.forName(
                    "com.android.systemui.shared.system.InputChannelCompat\$InputEventListener",
                    false,
                    loader,
                )
                val monitorCtor = monitorCls.getDeclaredConstructor(
                    String::class.java,
                    Int::class.javaPrimitiveType,
                ).apply { isAccessible = true }
                monitorCompat = monitorCtor.newInstance("he-screenoff-tap", Display.DEFAULT_DISPLAY)

                val proxy = Proxy.newProxyInstance(
                    loader,
                    arrayOf(listenerCls),
                ) { _, method, args ->
                    if (method.name == "onInputEvent") {
                        val ev = args?.firstOrNull() as? MotionEvent
                        if (ev != null && isFollowTapActive()) {
                            feedMotionEvent(ev, ctx)
                        }
                    }
                    null
                }
                val looper = Looper.myLooper() ?: throw IllegalStateException("looper-null")
                val choreographer = Choreographer.getInstance()
                val getReceiver = monitorCls.getMethod(
                    "getInputReceiver",
                    Looper::class.java,
                    Choreographer::class.java,
                    listenerCls,
                ).apply { isAccessible = true }
                val receiver = getReceiver.invoke(monitorCompat, looper, choreographer, proxy)
                    ?: throw IllegalStateException("getInputReceiver-null")

                activeInputMonitor = monitorCompat
                activeInputReceiver = receiver
                logDiag("ScreenOff(sysui): 已启用按需 InputMonitorCompat 捕获双击坐标")
                return true
            } catch (t: Throwable) {
                if (monitorCompat != null) {
                    runCatching { monitorCompat.javaClass.getMethod("dispose").invoke(monitorCompat) }
                }
                val cause = t.cause ?: t
                logDiag(
                    "ScreenOff(sysui): 按需 InputMonitorCompat 不可用(${cause.javaClass.simpleName}:${cause.message})，自动降级至 InputEventReceiver 旁路",
                )
                return false
            }
        }
    }

    private fun disposeTapMonitorLocked() {
        synchronized(tapMonitorLock) {
            val rx = activeInputReceiver
            val mon = activeInputMonitor
            activeInputReceiver = null
            activeInputMonitor = null
            if (rx != null) {
                runCatching { rx.javaClass.getMethod("dispose").invoke(rx) }
            }
            if (mon != null) {
                runCatching { mon.javaClass.getMethod("dispose").invoke(mon) }
            }
        }
    }

    /**
     * 纯只读原生 AOD 观察点（零篡改系统 AOD 状态机，不拦截 `fullAodEnable` / `alwaysOnEnabled` / `setDozeScreenState` 参数）：
     *
     * 1. `DreamService#setDozeScreenState(int)`：纯只读监听首次进入 `STATE_DOZE / STATE_DOZE_SUSPEND` 的精确锚点，
     *    触发黑幕 `OverlayView` 按策略延迟/平滑淡出，绝不修改原入参；
     * 2. `DozeServicePluginImpl#dealWithDoAnimationToAodFinishMsg`：可选早期收敛锚点，全屏 AOD 或 Alive 照片兼容模式下
     *    可在系统 AOD 入场动画收口时提前启动 220ms 淡出。
     */
    @android.annotation.SuppressLint("BlockedPrivateApi", "PrivateApi")
    private fun installAodReadOnlyObservers(module: XposedModule, loader: ClassLoader): Int {
        var count = 0
        runCatching {
            val cls = Class.forName("android.service.dreams.DreamService", false, loader)
            val m = cls.getDeclaredMethod("setDozeScreenState", Int::class.javaPrimitiveType)
            m.isAccessible = true
            module.hook(m).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val state = chain.getArgs().firstOrNull() as? Int
                    if (state == Display.STATE_DOZE || state == Display.STATE_DOZE_SUSPEND) {
                        player?.onDozeScreenStateEntered(state)
                    }
                    return chain.proceed()
                }
            })
            count++
        }
        runCatching {
            val cls = Class.forName("com.miui.aod.DozeServicePluginImpl", false, loader)
            val m = cls.declaredMethods.firstOrNull { it.name == "dealWithDoAnimationToAodFinishMsg" }
            if (m != null) {
                m.isAccessible = true
                module.hook(m).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        player?.onAodIntroAnimationFinished()
                        return chain.proceed()
                    }
                })
                count++
            }
        }
        return count
    }

    private fun resolvePowerManager(): PowerManager? {
        cachedPowerManager?.let { return it }
        val pm = runCatching {
            HookRuntime.appContext()?.getSystemService(PowerManager::class.java)
        }.getOrNull()
        if (pm != null) cachedPowerManager = pm
        return pm
    }

    /**
     * 播完熄屏特效并释放原生 `goToSleep` 后的 `OverlayView` 撤层/淡出策略（纯逻辑，独立抽离便于单测）：
     * - 关 AOD（`dozeAlwaysOn == false`）：系统直接硬件断电 `STATE_OFF`，收到 `ACTION_SCREEN_OFF` / `STATE_OFF` 立即硬撤；
     * - 普通 AOD（`dozeAlwaysOn == true && fullScreenAodOn == false`）：跨过瞬态 `STATE_OFF`，等切入 `DOZE` 后淡出；
     *   其中 Alive 照片受零触碰红线约束，切入 `DOZE` 后先遮盖 350ms（可被 `dealWithDoAnimationToAodFinishMsg` 提前收口）；
     * - 全屏 AOD（`dozeAlwaysOn == true && fullScreenAodOn == true`）：不篡改系统全屏 AOD 动画，全程以黑幕盖住
     *   锁屏压暗/缩放过渡，待进入 `DOZE` 后至少遮盖 900ms 再 220ms 淡出。提前收口回调不得打断这段最短遮盖，
     *   避免黑幕早于原生全屏 AOD 压暗结束而露出亮度跳变；
     * - 读取 `Settings.Secure` 异常（`dozeAlwaysOn == null`）：保守走等待 `DOZE` 淡出 + 超时保险丝兜底。
     */
    internal fun resolvePostSleepDismissPolicy(
        dozeAlwaysOn: Boolean?,
        fullScreenAodOn: Boolean?,
        activeCompatChain: String?,
    ): PostSleepDismissPolicy = when (dozeAlwaysOn) {
        false -> PostSleepDismissPolicy(mode = PostSleepDismissMode.IMMEDIATE_ON_SCREEN_OFF)
        true -> when {
            fullScreenAodOn == true -> PostSleepDismissPolicy(
                mode = PostSleepDismissMode.WAIT_DOZE_THEN_FADE,
                coverDelayMs = FULL_AOD_COVER_DELAY_MS,
                allowEarlyFinishHook = true,
            )
            activeCompatChain == "Alive" -> PostSleepDismissPolicy(
                mode = PostSleepDismissMode.WAIT_DOZE_THEN_FADE,
                coverDelayMs = ALIVE_PHOTO_AOD_COVER_DELAY_MS,
                allowEarlyFinishHook = true,
            )
            else -> PostSleepDismissPolicy(
                mode = PostSleepDismissMode.WAIT_DOZE_THEN_FADE,
                coverDelayMs = 0L,
                allowEarlyFinishHook = false,
            )
        }
        null -> PostSleepDismissPolicy(
            mode = PostSleepDismissMode.WAIT_DOZE_THEN_FADE,
            coverDelayMs = if (activeCompatChain == "Alive") ALIVE_PHOTO_AOD_COVER_DELAY_MS else 0L,
            allowEarlyFinishHook = activeCompatChain == "Alive",
        )
    }

    /** 严格解析 `Settings.Secure` 布尔值：仅 `"0"` / `"1"` 返回确定值，键缺失或不可解析返回 `null`（走保守等待）。 */
    internal fun parseSecureBoolOrNull(raw: String?): Boolean? = when (raw?.trim()) {
        "1" -> true
        "0" -> false
        else -> null
    }

    private fun readSecureBoolOrNull(ctx: Context, key: String): Boolean? = runCatching {
        parseSecureBoolOrNull(Settings.Secure.getString(ctx.contentResolver, key))
    }.getOrNull()

    /** 纯逻辑生效门控（独立抽离便于单测）。 */
    internal fun isEffectAllowedForConfig(
        cfg: ScreenOffConfig,
        isPowerSaveMode: Boolean,
        musicCoverOn: Boolean,
        activeDynamicChain: String?,
    ): Boolean {
        if (!cfg.enabled) return false
        if (cfg.respectLpm && isPowerSaveMode) return false
        if (musicCoverOn) return false
        if (cfg.skipWhenAliveActive && activeDynamicChain != null) return false
        return true
    }

    /** 统一生效门控（含省电模式 `respectLpm`、音乐锁屏让路与动态壁纸互斥/兼容分流）。 */
    private fun isEffectAllowedNow(cfg: ScreenOffConfig, pm: PowerManager?): Boolean =
        isEffectAllowedForConfig(
            cfg = cfg,
            isPowerSaveMode = pm?.isPowerSaveMode == true,
            musicCoverOn = Coexist.musicCoverOn || Coexist.isCoverActiveRaw(),
            activeDynamicChain = activeConflictingChain(),
        )

    fun onApplicationReady() {
        ensureReceiversRegistered()
        triggerInitialConfigPullAsync("app-ready")
    }

    private fun isTrustedModuleSender(rx: BroadcastReceiver): Boolean {
        if (Build.VERSION.SDK_INT < 34) return true
        val pkg = runCatching { rx.sentFromPackage }.getOrNull()
        return pkg == MODULE_PACKAGE
    }

    private fun applySnapshot(encoded: String?, gen: Long, seq: Long, source: String) {
        snapshotCoordinator.submit(encoded, gen, seq, source)
    }

    private fun applySnapshotSerialized(encoded: String, gen: Long, seq: Long, source: String) {
        val updated = ScreenOffConfig.decode(encoded)
        currentConfig = updated
        initialPullSucceeded = true
        logDiag(
            "ScreenOff(sysui): 配置已更新($source) gen=$gen seq=$seq enabled=${updated.enabled} fx=${updated.effectKey} rnd=${updated.randomEffect} zn=${updated.zone} dur=${updated.durationMs}ms compat=${updated.compatDynamicWallpaper}",
        )
        syncTapMonitorState()
        if (!isEffectAllowedNow(updated, resolvePowerManager())) {
            player?.abortAndReleaseSleep("config-disabled-or-conflict")
        }
    }

    private fun ensureReceiversRegistered() {
        if (receiversRegistered.get()) return
        val ctx = HookRuntime.appContext() ?: return
        synchronized(receiverRegLock) {
            if (receiversRegistered.get()) return
            val displayManager = runCatching { ctx.getSystemService(DisplayManager::class.java) }.getOrNull()
            runCatching {
                if (!cfgRxRegistered) {
                    val cfgRx = object : BroadcastReceiver() {
                        override fun onReceive(context: Context?, intent: Intent?) {
                            if (!isTrustedModuleSender(this)) return
                            if (intent?.action != VivoPresetStore.ACTION_SCREENOFF_CONFIG) return
                            val encoded = intent.getStringExtra(VivoPresetStore.EXTRA_SCREENOFF_CFG)
                            val gen = intent.getLongExtra(VivoPresetStore.EXTRA_PROCESS_GEN, 0L)
                            val seq = intent.getLongExtra(VivoPresetStore.EXTRA_SNAPSHOT_SEQ, 0L)
                            applySnapshot(encoded, gen, seq, "broadcast")
                        }
                    }
                    ctx.registerReceiver(
                        cfgRx,
                        IntentFilter(VivoPresetStore.ACTION_SCREENOFF_CONFIG),
                        VivoPresetStore.PERM_VIVO_BRIDGE,
                        null,
                        Context.RECEIVER_EXPORTED,
                    )
                    cfgRxRegistered = true
                }

                if (!displayListenerRegistered && displayManager != null) {
                    runCatching {
                        val initState = displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.state
                        if (initState != null && initState != Display.STATE_ON && initState != Display.STATE_UNKNOWN) {
                            lastNonOnDisplayState = initState
                        }
                        displayManager.registerDisplayListener(
                            object : DisplayManager.DisplayListener {
                                override fun onDisplayAdded(displayId: Int) = Unit
                                override fun onDisplayRemoved(displayId: Int) = Unit
                                override fun onDisplayChanged(displayId: Int) {
                                    if (displayId != Display.DEFAULT_DISPLAY) return
                                    val st = runCatching {
                                        displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.state
                                    }.getOrNull() ?: return
                                    if (st != Display.STATE_ON && st != Display.STATE_UNKNOWN) {
                                        lastNonOnDisplayState = st
                                    }
                                }
                            },
                            snapshotHandler,
                        )
                        displayListenerRegistered = true
                    }
                }

                if (!screenRxRegistered) {
                    val screenRx = object : BroadcastReceiver() {
                        override fun onReceive(context: Context?, intent: Intent?) {
                            when (intent?.action) {
                                Intent.ACTION_SCREEN_OFF -> {
                                    runCatching {
                                        val st = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.state
                                        if (st != null && st != Display.STATE_ON && st != Display.STATE_UNKNOWN) {
                                            lastNonOnDisplayState = st
                                        }
                                    }
                                    SpatialAod.onScreenOffObserved()
                                    syncTapMonitorState(forceScreenOff = true)
                                    player?.onSystemScreenOff()
                                }
                                Intent.ACTION_SCREEN_ON -> {
                                    clearScreenOffFxFinished()
                                    player?.cancelOnWakeUp()
                                    SpatialAod.onScreenOnObserved(
                                        ctx = context ?: ctx,
                                        lastNonOnDisplayState = lastNonOnDisplayState,
                                    )
                                    syncTapMonitorState(forceScreenOff = false)
                                    if (shouldTriggerInitialPullOnSystemAction(intent.action)) {
                                        triggerInitialConfigPullAsync("screen-on")
                                    }
                                }
                                Intent.ACTION_USER_PRESENT -> {
                                    clearScreenOffFxFinished()
                                    player?.cancelOnWakeUp()
                                    SpatialAod.onUnlockObserved()
                                    syncTapMonitorState(forceScreenOff = false)
                                    if (shouldTriggerInitialPullOnSystemAction(intent.action)) {
                                        triggerInitialConfigPullAsync("user-present")
                                    }
                                }
                                Intent.ACTION_USER_UNLOCKED -> {
                                    if (shouldTriggerInitialPullOnSystemAction(intent.action)) {
                                        triggerInitialConfigPullAsync("user-unlocked")
                                    }
                                }
                            }
                        }
                    }
                    val screenFilter = IntentFilter().apply {
                        addAction(Intent.ACTION_SCREEN_OFF)
                        addAction(Intent.ACTION_SCREEN_ON)
                        addAction(Intent.ACTION_USER_PRESENT)
                        addAction(Intent.ACTION_USER_UNLOCKED)
                    }
                    ctx.registerReceiver(screenRx, screenFilter, Context.RECEIVER_EXPORTED)
                    screenRxRegistered = true
                }

                if (!powerKeyRxRegistered) {
                    // 接收来自 system_server（PowerKeyScreenOffHook）的物理电源键短按移交与中途取消广播
                    val powerKeyRx = object : BroadcastReceiver() {
                        override fun onReceive(context: Context?, intent: Intent?) {
                            if (Build.VERSION.SDK_INT >= 34) {
                                val uid = runCatching { sentFromUid }.getOrDefault(-1)
                                val sender = runCatching { sentFromPackage }.getOrNull()
                                    ?: intent?.let { readIntentSender(it) }
                                if (!PowerKeyBridgeProtocol.isTrustedSystemServerSender(uid, sender)) return
                            }
                            when (intent?.action) {
                                PowerKeyBridgeProtocol.ACTION_POWER_KEY_SLEEP -> {
                                    val reqId = intent.getLongExtra(PowerKeyBridgeProtocol.EXTRA_REQ_ID, -1L)
                                    val flags = intent.getIntExtra(PowerKeyBridgeProtocol.EXTRA_FLAGS, 0)
                                    handlePowerKeySleepHandoff(ctx, reqId, flags)
                                }
                                PowerKeyBridgeProtocol.ACTION_POWER_KEY_CANCEL -> {
                                    val reqId = intent.getLongExtra(PowerKeyBridgeProtocol.EXTRA_REQ_ID, -1L)
                                    if (player?.cancelByPowerKeyReqId(reqId) == true) {
                                        clearScreenOffFxFinished()
                                    }
                                }
                            }
                        }
                    }
                    val powerKeyFilter = IntentFilter().apply {
                        addAction(PowerKeyBridgeProtocol.ACTION_POWER_KEY_SLEEP)
                        addAction(PowerKeyBridgeProtocol.ACTION_POWER_KEY_CANCEL)
                    }
                    ctx.registerReceiver(
                        powerKeyRx,
                        powerKeyFilter,
                        PowerKeyBridgeProtocol.PERM_SYSTEM_UI_BRIDGE,
                        null,
                        Context.RECEIVER_EXPORTED,
                    )
                    powerKeyRxRegistered = true
                }

                if (!coexistListenerRegistered) {
                    Coexist.addListener {
                        if (Coexist.musicCoverOn) {
                            player?.abortAndReleaseSleep("music-cover")
                        }
                    }
                    coexistListenerRegistered = true
                }

                runCatching {
                    val vc = ViewConfiguration.get(ctx)
                    doubleTapTracker.updateSlops(vc.scaledTouchSlop.toFloat(), vc.scaledDoubleTapSlop.toFloat())
                }
                if (player == null) {
                    player = OverlayPlayer(ctx.applicationContext ?: ctx)
                }
                syncTapMonitorState()
                receiversRegistered.set(true)
                logDiag("ScreenOff(sysui): 配置与屏态监听已注册")
            }.onFailure {
                logDiag(
                    "ScreenOff(sysui): 注册监听失败 ${it.javaClass.simpleName}:${it.message} " +
                        "(cfg=$cfgRxRegistered scr=$screenRxRegistered pwr=$powerKeyRxRegistered)",
                )
            }
        }
    }

    private fun triggerInitialConfigPullAsync(reason: String = "init") {
        if (initialPullSucceeded) return
        if (!initialPullRunning.compareAndSet(false, true)) {
            if (reason == "user-unlocked") {
                pendingUnlockRetry.set(true)
            }
            return
        }
        Thread {
            var lastFailureCause = "unknown"
            try {
                repeat(6) { attempt ->
                    if (initialPullSucceeded) return@Thread
                    val ctx = HookRuntime.appContext()
                    if (ctx == null) {
                        lastFailureCause = "ctx-null"
                    } else {
                        val callRes = runCatching {
                            ctx.contentResolver.call(
                                MaskProvider.configUri(),
                                MaskProvider.METHOD_SCREENOFF_CONFIG,
                                null,
                                null,
                            )
                        }
                        val pulled = callRes.getOrNull()
                        val err = callRes.exceptionOrNull()
                        if (err != null) {
                            lastFailureCause = "${err.javaClass.simpleName}:${err.message}"
                        } else if (pulled == null) {
                            lastFailureCause = "null-bundle"
                        } else {
                            val encoded = pulled.getString(MaskProvider.KEY_SCREENOFF_CFG)
                            val gen = pulled.getLong(MaskProvider.KEY_SCREENOFF_GEN, 0L)
                            val seq = pulled.getLong(MaskProvider.KEY_SCREENOFF_SEQ, 0L)
                            if (!encoded.isNullOrBlank()) {
                                pullFailureLogThrottle.reset()
                                applySnapshot(encoded, gen, seq, "provider")
                                return@Thread
                            } else {
                                lastFailureCause = "blank-cfg"
                            }
                        }
                    }
                    if (attempt < 5) {
                        runCatching { Thread.sleep(1500L) }
                    }
                }
                if (!initialPullSucceeded && pullFailureLogThrottle.shouldLog(SystemClock.uptimeMillis())) {
                    logDiag("ScreenOff(sysui): 冷拉取配置失败(reason=$reason attempts=6 cause=$lastFailureCause)")
                }
            } finally {
                initialPullRunning.set(false)
                if (!initialPullSucceeded && pendingUnlockRetry.getAndSet(false)) {
                    triggerInitialConfigPullAsync("user-unlocked-retry")
                }
            }
        }.apply {
            name = "he-screenoff-sync"
            isDaemon = true
        }.start()
    }

    private fun activeConflictingChain(): String? = when {
        HookRuntime.systemProperty(AliveFlag.PROP_ACTIVE).trim() == "1" -> "Alive"
        HookRuntime.systemProperty(AliveDynamicFlag.PROP_ACTIVE).trim() == "1" -> "AliveDynamic"
        HookRuntime.systemProperty(InfinityFlag.PROP_ACTIVE).trim() == "1" -> "Infinity"
        else -> null
    }

    private class GoToSleepHooker(private val method: Method) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            if (inBypass.get() == true || SystemClock.uptimeMillis() < bypassUntilUptime.get()) {
                return chain.proceed()
            }

            ensureReceiversRegistered()
            if (!initialPullSucceeded) triggerInitialConfigPullAsync("go-to-sleep")
            val cfg = currentConfig
            if (!cfg.enabled) return chain.proceed()

            val pm = chain.getThisObject() as? PowerManager ?: return chain.proceed()
            cachedPowerManager = pm
            if (!pm.isInteractive) return chain.proceed()
            if (!isEffectAllowedNow(cfg, pm)) {
                val reason = when {
                    cfg.respectLpm && pm.isPowerSaveMode -> "省电模式"
                    Coexist.musicCoverOn || Coexist.isCoverActiveRaw() -> "音乐锁屏封面"
                    else -> "互斥(${activeConflictingChain() ?: "unknown"})"
                }
                logDiag("ScreenOff(sysui): $reason 放行原生熄屏")
                return chain.proceed()
            }

            val activePlayer = player ?: return chain.proceed()
            val effect = cfg.resolveEffect()
            val seed = SystemClock.elapsedRealtimeNanos()
            val capturedArgs = chain.getArgs().toTypedArray()
            val sleepReason = capturedArgs.getOrNull(1) as? Int
            val tapResult = if (cfg.zone == ScreenOffZone.FOLLOW_TAP.index) {
                doubleTapTracker.consumeDetailed(sleepReason, SystemClock.uptimeMillis())
            } else {
                null
            }
            val sleepOnce = OnceSleepAction {
                invokeRealGoToSleep(pm, method, capturedArgs)
            }

            val compatChain = if (cfg.compatDynamicWallpaper) activeConflictingChain() else null
            // 接管后全程由 OverlayPlayer 与单次幂等 sleepOnce 负责放行，Hook 侧绝不再重复调用 chain.proceed()
            val taken = activePlayer.startAsyncCaptureAndPlay(
                cfg = cfg,
                fx = effect,
                seed = seed,
                tapOrigin = tapResult?.origin,
                tapFallbackReason = tapResult?.fallbackReason,
                sleepReason = sleepReason,
                tapDesktopSrc = tapResult?.desktopSourceOk ?: false,
                tapLockscreenSrc = tapResult?.lockscreenSourceOk ?: false,
                pm = pm,
                methodName = "${method.name}(${method.parameterCount})",
                sleepOnce = sleepOnce,
                compatDynamicChain = compatChain,
            )
            if (!taken) {
                // 已有播放会话正在进行中，吞掉重复触发，避免触发两次原生熄屏
                return null
            }
            return null
        }
    }

    /**
     * 处理来自 `system_server`（`PowerKeyScreenOffHook`）的物理电源键短按灭屏移交：
     * - 校验 `isEffectAllowedNow()` 与亮屏态；拒绝接管立即回发 NACK，由 `system_server` 零延迟放行原灭屏；
     * - 确认接管立即回发 ACK 取消 300ms 看门狗，固定走默认/随机起点（不消费双击坐标），
     *   动画播完后由 SystemUI 主动调 `PowerManager#goToSleep` 执行真灭屏。
     */
    private fun handlePowerKeySleepHandoff(ctx: Context, reqId: Long, flags: Int) {
        if (reqId <= 0L) return
        val activePlayer = player
        if (activePlayer != null && activePlayer.isPowerKeyReqRevoked(reqId)) {
            logDiag("ScreenOff(sysui): 丢弃已撤销/过期的电源键移交 reqId=$reqId")
            return
        }
        val cfg = currentConfig
        val pm = resolvePowerManager()
        if (pm == null || activePlayer == null || !pm.isInteractive || !isEffectAllowedNow(cfg, pm)) {
            sendPowerKeyAck(ctx, reqId, accepted = false)
            return
        }
        val effect = cfg.resolveEffect()
        val seed = SystemClock.elapsedRealtimeNanos()
        val compatChain = if (cfg.compatDynamicWallpaper) activeConflictingChain() else null
        val sleepOnce = OnceSleepAction {
            if (!activePlayer.isPowerKeyReqRevoked(reqId)) {
                invokePowerManagerGoToSleepDirect(pm, flags)
            }
        }
        val started = activePlayer.startAsyncCaptureAndPlay(
            cfg = cfg,
            fx = effect,
            seed = seed,
            tapOrigin = null,
            tapFallbackReason = "power-key",
            sleepReason = PowerKeyBridgeProtocol.GO_TO_SLEEP_REASON_POWER_BUTTON,
            tapDesktopSrc = false,
            tapLockscreenSrc = false,
            pm = pm,
            methodName = "powerKeyHandoff(req=$reqId)",
            sleepOnce = sleepOnce,
            compatDynamicChain = compatChain,
            powerKeyReqId = reqId,
        )
        if (!started && activePlayer.isPowerKeyReqRevoked(reqId)) {
            logDiag("ScreenOff(sysui): 会话启动复核命中已撤销 reqId=$reqId，静默丢弃")
            return
        }
        sendPowerKeyAck(
            ctx = ctx,
            reqId = reqId,
            accepted = started,
            animDurationMs = if (started) cfg.durationMs.toLong() else 0L,
        )
    }

    private fun sendPowerKeyAck(
        ctx: Context,
        reqId: Long,
        accepted: Boolean,
        animDurationMs: Long = 0L,
    ) {
        runCatching {
            val intent = Intent(PowerKeyBridgeProtocol.ACTION_POWER_KEY_ACK).apply {
                setPackage(PowerKeyBridgeProtocol.SYSTEM_SERVER_PACKAGE)
                addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                putExtra(PowerKeyBridgeProtocol.EXTRA_REQ_ID, reqId)
                putExtra(PowerKeyBridgeProtocol.EXTRA_ACCEPTED, accepted)
                if (animDurationMs > 0L) {
                    putExtra(PowerKeyBridgeProtocol.EXTRA_ANIM_DURATION_MS, animDurationMs)
                }
            }
            if (Build.VERSION.SDK_INT >= 34) {
                val opts = BroadcastOptions.makeBasic()
                    .setShareIdentityEnabled(true)
                    .toBundle()
                ctx.sendBroadcast(intent, PowerKeyBridgeProtocol.PERM_SYSTEM_UI_BRIDGE, opts)
            } else {
                ctx.sendBroadcast(intent, PowerKeyBridgeProtocol.PERM_SYSTEM_UI_BRIDGE)
            }
        }.onFailure {
            logDiag("ScreenOff(sysui): 回发电源键 ACK 失败 req=$reqId ${it.javaClass.simpleName}:${it.message}")
        }
    }

    private fun invokePowerManagerGoToSleepDirect(pm: PowerManager, flags: Int) {
        bypassUntilUptime.set(SystemClock.uptimeMillis() + 800L)
        inBypass.set(true)
        try {
            val ok = runCatching {
                val m = PowerManager::class.java.getMethod(
                    "goToSleep",
                    Long::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
                m.invoke(
                    pm,
                    SystemClock.uptimeMillis(),
                    PowerKeyBridgeProtocol.GO_TO_SLEEP_REASON_POWER_BUTTON,
                    flags,
                )
                true
            }.getOrDefault(false)
            if (!ok) {
                runCatching {
                    val m = PowerManager::class.java.getMethod("goToSleep", Long::class.javaPrimitiveType)
                    m.invoke(pm, SystemClock.uptimeMillis())
                }.onFailure { err ->
                    logDiag("ScreenOff(sysui): 电源键移交放行 goToSleep 失败 ${err.javaClass.simpleName}:${err.message}")
                }
            }
        } finally {
            inBypass.set(false)
        }
    }

    private fun invokeRealGoToSleep(pm: PowerManager, method: Method, originalArgs: Array<Any?>) {
        bypassUntilUptime.set(SystemClock.uptimeMillis() + 800L)
        inBypass.set(true)
        try {
            val refreshed = originalArgs.clone()
            val firstLong = refreshed.indexOfFirst { it is Long }
            if (firstLong >= 0) {
                refreshed[firstLong] = SystemClock.uptimeMillis()
            }
            val ok = runCatching {
                method.isAccessible = true
                method.invoke(pm, *refreshed)
                true
            }.getOrDefault(false)
            if (!ok) {
                runCatching {
                    val m = PowerManager::class.java.getMethod("goToSleep", Long::class.javaPrimitiveType)
                    m.invoke(pm, SystemClock.uptimeMillis())
                }.onFailure { err ->
                    logDiag("ScreenOff(sysui): 放行 goToSleep 失败 ${err.javaClass.simpleName}:${err.message}")
                }
            }
        } finally {
            inBypass.set(false)
        }
    }

    private data class CaptureResult(
        val bitmap: Bitmap?,
        val via: String = "",
        val error: String? = null,
    )

    /**
     * SystemUI 进程内截屏（优先走 Android 14–17 官方 `IWindowManager#captureDisplay`，无需 Display Token）。
     * 任意异常或返回 null 均安全捕获并返回诊断摘要，调用方立即放行原生熄屏。
     */
    private fun captureScreenSafe(): CaptureResult {
        val errors = ArrayList<String>(6)

        // 1. 首选：IWindowManager#captureDisplay(DEFAULT_DISPLAY, captureArgs, syncListener)
        val wmsBmp = captureViaWindowManagerService(errors)
        if (wmsBmp != null) {
            return finalizeCapturedBitmap(wmsBmp, "wms")
        }

        // 2. 兼容回退：旧版 DisplayToken 路径（Android 13 或带 token 接口的 ROM）
        val token = getInternalDisplayToken(errors)
        if (token != null) {
            captureViaWindowScreenCapture(token, errors)?.let { return finalizeCapturedBitmap(it, "sc1") }
            captureViaWindowScreenCaptureSyncListener(token, errors)?.let { return finalizeCapturedBitmap(it, "sc2") }
            captureViaSurfaceControl(token, errors)?.let { return finalizeCapturedBitmap(it, "sf") }
        }

        return CaptureResult(null, error = errors.joinToString(";").ifEmpty { "capture-null" })
    }

    private fun finalizeCapturedBitmap(raw: Bitmap, via: String): CaptureResult = try {
        CaptureResult(prepareSoftwareScaledBitmap(raw), via = via)
    } catch (t: Throwable) {
        runCatching { if (!raw.isRecycled) raw.recycle() }
        CaptureResult(null, error = "bitmap-prep($via):${t.javaClass.simpleName}:${t.message}")
    }

    private fun prepareSoftwareScaledBitmap(src: Bitmap): Bitmap {
        var soft: Bitmap? = null
        var handedOff = false
        try {
            soft = if (src.config == Bitmap.Config.HARDWARE) {
                src.copy(Bitmap.Config.ARGB_8888, false)
                    ?: throw IllegalStateException("hardware-copy-null")
            } else {
                src
            }
            val shortSide = minOf(soft.width, soft.height)
            val finalBmp = if (shortSide <= CAPTURE_MAX_SHORT_SIDE || shortSide <= 0) {
                soft
            } else {
                val scale = CAPTURE_MAX_SHORT_SIDE.toFloat() / shortSide.toFloat()
                val dstW = (soft.width * scale).toInt().coerceAtLeast(1)
                val dstH = (soft.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(soft, dstW, dstH, true)
            }
            if (soft !== src && !src.isRecycled) src.recycle()
            if (finalBmp !== soft && !soft.isRecycled) soft.recycle()
            handedOff = true
            return finalBmp
        } finally {
            if (!handedOff) {
                if (soft != null && soft !== src && !soft.isRecycled) {
                    runCatching { soft.recycle() }
                }
                if (!src.isRecycled) {
                    runCatching { src.recycle() }
                }
            }
        }
    }

    /**
     * 通过 `WindowManagerGlobal.getWindowManagerService().captureDisplay(DEFAULT_DISPLAY, ...)` 截屏。
     * 动态匹配 `captureDisplay` 重载（兼容 Android 14 / 15 / 16 / 17 的 CaptureArgs 与 ScreenCaptureListener 变化）。
     */
    private fun captureViaWindowManagerService(errors: MutableList<String>): Bitmap? = try {
        val wmgClass = Class.forName("android.view.WindowManagerGlobal")
        val wms = wmgClass.getMethod("getWindowManagerService").invoke(null)
            ?: return null.also { errors.add("wms:null") }

        val candidates = wms.javaClass.methods.filter { m ->
            m.name == "captureDisplay" &&
                m.parameterTypes.isNotEmpty() &&
                (m.parameterTypes[0] == Int::class.javaPrimitiveType || m.parameterTypes[0] == Int::class.javaObjectType)
        }
        if (candidates.isEmpty()) {
            errors.add("wms:no-captureDisplay")
            null
        } else {
            var captured: Bitmap? = null
            for (m in candidates) {
                val params = m.parameterTypes
                val syncListener = createSyncCaptureListenerOrNull(errors)
                val args = arrayOfNulls<Any>(params.size)
                var buildable = true
                for (i in params.indices) {
                    val p = params[i]
                    args[i] = when {
                        i == 0 && (p == Int::class.javaPrimitiveType || p == Int::class.javaObjectType) ->
                            Display.DEFAULT_DISPLAY
                        p.name.contains("ScreenCaptureListener") -> {
                            if (syncListener == null || !p.isInstance(syncListener)) {
                                buildable = false
                                null
                            } else {
                                syncListener
                            }
                        }
                        p.name.contains("CaptureArgs") -> buildCaptureArgsOrNull(p)
                        p == Boolean::class.javaPrimitiveType || p == Boolean::class.javaObjectType -> false
                        else -> null
                    }
                }
                if (!buildable) continue

                val invokeResult = try {
                    m.isAccessible = true
                    m.invoke(wms, *args)
                } catch (t: Throwable) {
                    val cause = t.cause ?: t
                    errors.add("wms(${params.size}):${cause.javaClass.simpleName}:${cause.message}")
                    continue
                }

                // 情况 A：同步返回 ScreenshotHardwareBuffer / Bitmap
                val direct = extractBitmapFromBuffer(invokeResult)
                if (direct != null) {
                    captured = direct
                    break
                }

                // 情况 B：结果通过 SynchronousScreenCaptureListener#getBuffer() 同步回传
                if (syncListener != null) {
                    val buf = runCatching {
                        syncListener.javaClass.getMethod("getBuffer").invoke(syncListener)
                    }.onFailure { err ->
                        val cause = err.cause ?: err
                        errors.add("wms-getBuf:${cause.javaClass.simpleName}:${cause.message}")
                    }.getOrNull()
                    val fromListener = extractBitmapFromBuffer(buf)
                    if (fromListener != null) {
                        captured = fromListener
                        break
                    } else {
                        errors.add("wms(${params.size}):buf-null")
                    }
                }
            }
            captured
        }
    } catch (t: Throwable) {
        val cause = t.cause ?: t
        errors.add("wms:${cause.javaClass.simpleName}:${cause.message}")
        null
    }

    private fun createSyncCaptureListenerOrNull(errors: MutableList<String>): Any? {
        // Android 17 (API 37) 将内部同步截屏监听迁移至 android.window.ScreenCaptureInternal
        val candidates = arrayOf(
            "android.window.ScreenCaptureInternal",
            "android.window.ScreenCapture",
        )
        for (clsName in candidates) {
            val listener = try {
                val cls = Class.forName(clsName)
                cls.getMethod("createSyncCaptureListener").invoke(null)
            } catch (t: Throwable) {
                val cause = t.cause ?: t
                errors.add("syncL(${clsName.substringAfterLast('.')}):${cause.javaClass.simpleName}")
                null
            }
            if (listener != null) return listener
        }
        return null
    }

    private fun buildCaptureArgsOrNull(argsClass: Class<*>): Any? = runCatching {
        val builderClass = Class.forName("${argsClass.name}\$Builder")
        val ctor = builderClass.constructors.firstOrNull { it.parameterCount == 0 } ?: return@runCatching null
        val builder = ctor.newInstance()
        runCatching {
            builderClass.getMethod("setCaptureSecureLayers", Boolean::class.javaPrimitiveType)
                .invoke(builder, false)
        }
        builderClass.getMethod("build").invoke(builder)
    }.getOrNull()

    private fun extractBitmapFromBuffer(buffer: Any?): Bitmap? {
        if (buffer == null) return null
        if (buffer is Bitmap) return buffer
        val hw = runCatching {
            buffer.javaClass.getMethod("getHardwareBuffer").invoke(buffer) as? HardwareBuffer
        }.getOrNull()
        try {
            if (hw != null) {
                val cs = runCatching {
                    buffer.javaClass.getMethod("getColorSpace").invoke(buffer) as? ColorSpace
                }.getOrNull()
                Bitmap.wrapHardwareBuffer(hw, cs)?.let { return it }
            }
            runCatching {
                (buffer.javaClass.getMethod("asBitmap").invoke(buffer) as? Bitmap)?.let { return it }
            }
            return null
        } finally {
            if (hw != null) {
                runCatching { hw.close() }
            }
        }
    }

    private fun captureViaWindowScreenCapture(token: IBinder, errors: MutableList<String>): Bitmap? =
        try {
            val scClass = Class.forName("android.window.ScreenCapture")
            val argsClass = Class.forName("android.window.ScreenCapture\$DisplayCaptureArgs")
            val builderClass = Class.forName("android.window.ScreenCapture\$DisplayCaptureArgs\$Builder")
            val builder = builderClass.getConstructor(IBinder::class.java).newInstance(token)
            runCatching {
                builderClass.getMethod("setUseIdentityTransform", Boolean::class.javaPrimitiveType)
                    .invoke(builder, true)
            }
            runCatching {
                builderClass.getMethod("setCaptureSecureLayers", Boolean::class.javaPrimitiveType)
                    .invoke(builder, false)
            }
            val args = builderClass.getMethod("build").invoke(builder)
            val buffer = scClass.getMethod("captureDisplay", argsClass).invoke(null, args)
            extractBitmapFromBuffer(buffer).also { if (it == null) errors.add("sc1:null") }
        } catch (t: Throwable) {
            errors.add("sc1:${(t.cause ?: t).javaClass.simpleName}")
            null
        }

    private fun captureViaWindowScreenCaptureSyncListener(
        token: IBinder,
        errors: MutableList<String>,
    ): Bitmap? = try {
        val scClass = Class.forName("android.window.ScreenCapture")
        val argsClass = Class.forName("android.window.ScreenCapture\$DisplayCaptureArgs")
        val builderClass = Class.forName("android.window.ScreenCapture\$DisplayCaptureArgs\$Builder")
        val listenerClass = Class.forName("android.window.ScreenCapture\$ScreenCaptureListener")
        val builder = builderClass.getConstructor(IBinder::class.java).newInstance(token)
        runCatching {
            builderClass.getMethod("setUseIdentityTransform", Boolean::class.javaPrimitiveType)
                .invoke(builder, true)
        }
        runCatching {
            builderClass.getMethod("setCaptureSecureLayers", Boolean::class.javaPrimitiveType)
                .invoke(builder, false)
        }
        val args = builderClass.getMethod("build").invoke(builder)
        val syncListener = scClass.getMethod("createSyncCaptureListener").invoke(null) ?: return null
        val ret = scClass.getMethod("captureDisplay", argsClass, listenerClass).invoke(null, args, syncListener)
        if (ret is Int && ret != 0) {
            errors.add("sc2:rc=$ret")
            null
        } else {
            val buffer = syncListener.javaClass.getMethod("getBuffer").invoke(syncListener)
            extractBitmapFromBuffer(buffer).also { if (it == null) errors.add("sc2:buf=null") }
        }
    } catch (t: Throwable) {
        errors.add("sc2:${(t.cause ?: t).javaClass.simpleName}")
        null
    }

    private fun captureViaSurfaceControl(token: IBinder, errors: MutableList<String>): Bitmap? =
        try {
            val scClass = Class.forName("android.view.SurfaceControl")
            val argsClass = Class.forName("android.view.SurfaceControl\$DisplayCaptureArgs")
            val builderClass = Class.forName("android.view.SurfaceControl\$DisplayCaptureArgs\$Builder")
            val builder = builderClass.getConstructor(IBinder::class.java).newInstance(token)
            runCatching {
                builderClass.getMethod("setCaptureSecureLayers", Boolean::class.javaPrimitiveType)
                    .invoke(builder, false)
            }
            val args = builderClass.getMethod("build").invoke(builder)
            val buffer = scClass.getMethod("captureDisplay", argsClass).invoke(null, args)
            extractBitmapFromBuffer(buffer).also { if (it == null) errors.add("sf:null") }
        } catch (t: Throwable) {
            errors.add("sf:${(t.cause ?: t).javaClass.simpleName}")
            null
        }

    private fun getInternalDisplayToken(errors: MutableList<String>): IBinder? {
        runCatching {
            val sc = Class.forName("android.view.SurfaceControl")
            val m = sc.methods.firstOrNull { it.name == "getInternalDisplayToken" && it.parameterCount == 0 }
            if (m != null) {
                (m.invoke(null) as? IBinder)?.let { return it }
            }
        }.onFailure { errors.add("tok1:${it.javaClass.simpleName}") }

        runCatching {
            val dc = Class.forName("com.android.server.display.DisplayControl")
            val ids = dc.getMethod("getPhysicalDisplayIds").invoke(null) as? LongArray
            if (ids != null && ids.isNotEmpty()) {
                val tok = dc.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
                    .invoke(null, ids[0]) as? IBinder
                if (tok != null) return tok
            }
        }.onFailure { errors.add("tok2:${it.javaClass.simpleName}") }

        runCatching {
            val sc = Class.forName("android.view.SurfaceControl")
            val ids = sc.getMethod("getPhysicalDisplayIds").invoke(null) as? LongArray
            if (ids != null && ids.isNotEmpty()) {
                val tok = sc.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
                    .invoke(null, ids[0]) as? IBinder
                if (tok != null) return tok
            }
        }.onFailure { errors.add("tok3:${it.javaClass.simpleName}") }

        return null
    }

    /**
     * SystemUI 侧全屏硬件加速 Canvas 叠加层播放器：
     * - 接管瞬间在专用工作线程异步截屏与缩放，并同步启动截屏超时 + 总超时保险丝，绝不阻塞 SystemUI 主线程；
     * - 正常播完 / 截屏失败 / 挂窗失败 / 超时保险丝 / 中途停用均统一收敛至幂等 [OnceSleepAction]，
     *   确保原生 `goToSleep` 恰好执行一次，既不吞熄屏也不重复触发；
     * - 主动唤醒（`ACTION_SCREEN_ON` / `ACTION_USER_PRESENT`）单独走不睡眠撤层分支；
     * - 主窗口与备用窗口均强制附带 `FLAG_SECURE`，防止敏感内容通过截屏/录屏泄漏。
     */
    private class OverlayPlayer(private val ctx: Context) {
        private val mainHandler = Handler(Looper.getMainLooper())
        private val wm = ctx.getSystemService(WindowManager::class.java)
        private val sessionGate = ScreenOffSessionGate()

        private var overlayView: OverlayView? = null
        private var animator: ValueAnimator? = null
        private var fadeOutAnimator: ValueAnimator? = null
        private var currentBitmap: Bitmap? = null
        private val pendingSleepRef = AtomicReference<OnceSleepAction?>(null)
        private var captureTimeoutRunnable: Runnable? = null
        private var holdCheckRunnable: Runnable? = null
        private var totalFuseRunnable: Runnable? = null
        private var dismissedAfterScreenOffRunnable: Runnable? = null
        private var compatFadeDelayRunnable: Runnable? = null
        private var activeCompatChain: String? = null
        private var activeDismissPolicy: PostSleepDismissPolicy =
            PostSleepDismissPolicy(PostSleepDismissMode.IMMEDIATE_ON_SCREEN_OFF)
        private var dozeEntered = false
        private var fadeOutStarted = false
        private var waitingForScreenOff = false

        fun startAsyncCaptureAndPlay(
            cfg: ScreenOffConfig,
            fx: ScreenOffEffect,
            seed: Long,
            tapOrigin: NormalizedTapOrigin?,
            tapFallbackReason: String?,
            sleepReason: Int?,
            tapDesktopSrc: Boolean,
            tapLockscreenSrc: Boolean,
            pm: PowerManager,
            methodName: String,
            sleepOnce: OnceSleepAction,
            compatDynamicChain: String? = null,
            powerKeyReqId: Long = 0L,
        ): Boolean {
            val token = sessionGate.tryBegin(powerKeyReqId) ?: return false
            pendingSleepRef.set(sleepOnce)
            val dozeAlwaysOn = readSecureBoolOrNull(ctx, "doze_always_on")
            val fullScreenAodOn = readSecureBoolOrNull(ctx, "full_screen_aod_on")
            val dismissPolicy = resolvePostSleepDismissPolicy(
                dozeAlwaysOn = dozeAlwaysOn,
                fullScreenAodOn = fullScreenAodOn,
                activeCompatChain = compatDynamicChain,
            )
            val totalFuseMs = if (dismissPolicy.mode == PostSleepDismissMode.WAIT_DOZE_THEN_FADE) {
                maxOf(MIN_TOTAL_FUSE_MS, cfg.durationMs.toLong() + COMPAT_POST_END_HOLD_MAX_MS + 600L)
            } else {
                maxOf(MIN_TOTAL_FUSE_MS, cfg.durationMs.toLong() + 700L)
            }

            // 接管起立即在主线程挂上总超时保险丝与截屏阶段超时，确保任何卡死都不会吞掉熄屏
            mainHandler.post {
                if (!sessionGate.isValid(token)) return@post
                waitingForScreenOff = false
                activeCompatChain = compatDynamicChain
                activeDismissPolicy = dismissPolicy
                dozeEntered = false
                fadeOutStarted = false

                val capGuard = Runnable {
                    if (sessionGate.isValid(token) && overlayView == null) {
                        logDiag("ScreenOff(sysui): 截屏超时(${CAPTURE_TIMEOUT_MS}ms)，立即放行原生熄屏")
                        invalidateAndReleaseSleepOnMain(token, sleepOnce)
                    }
                }
                captureTimeoutRunnable = capGuard
                mainHandler.postDelayed(capGuard, CAPTURE_TIMEOUT_MS)

                val fuse = Runnable {
                    if (sessionGate.isValid(token)) {
                        logDiag("ScreenOff(sysui): 总保险丝(${totalFuseMs}ms)撤层并确保放行原生熄屏")
                        invalidateAndReleaseSleepOnMain(token, sleepOnce)
                    }
                }
                totalFuseRunnable = fuse
                mainHandler.postDelayed(fuse, totalFuseMs)
            }

            // 截屏 / getBuffer() / 复制 / 缩放全部在独立后台线程完成
            captureExecutor.execute {
                if (!sessionGate.isValid(token)) return@execute
                val capture = captureScreenSafe()
                val bmp = capture.bitmap
                if (!sessionGate.isValid(token)) {
                    if (bmp != null && !bmp.isRecycled) runCatching { bmp.recycle() }
                    return@execute
                }
                mainHandler.post {
                    if (!sessionGate.isValid(token)) {
                        if (bmp != null && !bmp.isRecycled) runCatching { bmp.recycle() }
                        return@post
                    }
                    captureTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                    captureTimeoutRunnable = null

                    if (bmp == null) {
                        logDiag("ScreenOff(sysui): 截屏不可用(${capture.error ?: "null"})，直接放行原生熄屏")
                        invalidateAndReleaseSleepOnMain(token, sleepOnce)
                        return@post
                    }
                    if (!isEffectAllowedNow(currentConfig, pm)) {
                        if (!bmp.isRecycled) runCatching { bmp.recycle() }
                        logDiag("ScreenOff(sysui): 截屏期间已停用/互斥，立即放行原生熄屏")
                        invalidateAndReleaseSleepOnMain(token, sleepOnce)
                        return@post
                    }
                    val originTag = when {
                        tapOrigin != null ->
                            String.format(java.util.Locale.US, "tap=(%.2f,%.2f)", tapOrigin.normX, tapOrigin.normY)
                        cfg.zone == ScreenOffZone.FOLLOW_TAP.index && tapFallbackReason != null ->
                            "zn=${cfg.zone} fallback=$tapFallbackReason"
                        else -> "zn=${cfg.zone}"
                    }
                    val compatTag = compatDynamicChain?.let { " compat=$it" } ?: ""
                    logDiag(
                        "ScreenOff(sysui): 拦截 $methodName via=${capture.via} fx=${fx.key} $originTag$compatTag " +
                            "aod=$dozeAlwaysOn/$fullScreenAodOn dismiss=${dismissPolicy.mode.name}(${dismissPolicy.coverDelayMs}ms) " +
                            "reason=$sleepReason src=$tapDesktopSrc/$tapLockscreenSrc dur=${cfg.durationMs}ms bmp=${bmp.width}x${bmp.height}",
                    )
                    runPlaybackOnMain(token, cfg, fx, seed, tapOrigin, bmp, sleepOnce, compatDynamicChain, dismissPolicy)
                }
            }
            return true
        }

        private fun runPlaybackOnMain(
            token: Long,
            cfg: ScreenOffConfig,
            fx: ScreenOffEffect,
            seed: Long,
            tapOrigin: NormalizedTapOrigin?,
            bitmap: Bitmap,
            sleepOnce: OnceSleepAction,
            compatDynamicChain: String?,
            dismissPolicy: PostSleepDismissPolicy,
        ) {
            if (!sessionGate.isValid(token)) {
                if (!bitmap.isRecycled) runCatching { bitmap.recycle() }
                return
            }
            currentBitmap?.let { if (!it.isRecycled) runCatching { it.recycle() } }
            currentBitmap = bitmap
            pendingSleepRef.set(sleepOnce)
            waitingForScreenOff = false
            activeCompatChain = compatDynamicChain
            activeDismissPolicy = dismissPolicy
            dozeEntered = false
            fadeOutStarted = false

            val renderer = ScreenOffRenderer(
                effect = fx,
                config = cfg,
                seed = seed,
                customOriginNormX = tapOrigin?.normX,
                customOriginNormY = tapOrigin?.normY,
            )
            val view = OverlayView(ctx, renderer, bitmap)
            val secureFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_SECURE
            // 统一使用 TRANSLUCENT，使普通 AOD / 全屏 AOD / 兼容动态壁纸均可在进入 DOZE 后平滑 220ms Alpha 淡出
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                2026, // TYPE_DISPLAY_OVERLAY
                secureFlags,
                PixelFormat.TRANSLUCENT,
            ).apply {
                title = "HyperExtremeScreenOffFx"
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }

            var addErr: String? = null
            val added = runCatching { wm.addView(view, lp); true }.getOrElse { firstErr ->
                addErr = "${firstErr.javaClass.simpleName}:${firstErr.message}"
                lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                lp.flags = secureFlags
                runCatching { wm.addView(view, lp); true }.getOrElse { secondErr ->
                    addErr = "$addErr | fallback:${secondErr.javaClass.simpleName}:${secondErr.message}"
                    false
                }
            }
            if (!added) {
                logDiag("ScreenOff(sysui): WindowManager.addView 失败($addErr)，回退原生熄屏")
                invalidateAndReleaseSleepOnMain(token, sleepOnce)
                return
            }

            overlayView = view
            if (cfg.haptic) {
                runCatching { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
            }

            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = cfg.durationMs.toLong()
                interpolator = LinearInterpolator()
                addUpdateListener { va ->
                    if (sessionGate.isValid(token)) {
                        view.progress = va.animatedValue as Float
                        view.invalidate()
                    }
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) = Unit

                    override fun onAnimationEnd(animation: Animator) {
                        if (!sessionGate.isValid(token)) return
                        view.progress = 1f
                        view.invalidate()
                        // 提交真灭屏前再次核验会话有效性，杜绝已取消/已唤醒后仍误发灭屏
                        if (!sessionGate.isValid(token)) return
                        val sleepAction = pendingSleepRef.getAndSet(null) ?: return
                        if (!sessionGate.isValid(token)) return
                        waitingForScreenOff = true
                        recordScreenOffFxFinishedNow()
                        sleepAction.triggerOnce()
                        waitDisplayOffOrTimeout(token, SystemClock.uptimeMillis())
                    }
                })
            }
            animator = anim
            anim.start()
        }

        private fun waitDisplayOffOrTimeout(token: Long, holdStartUptime: Long) {
            val dozeTracker = WaitDozeHoldTracker(
                holdStartUptimeMs = holdStartUptime,
                stableOffThresholdMs = WaitDozeHoldTracker.STABLE_STATE_OFF_DISMISS_MS,
                maxHoldMs = COMPAT_POST_END_HOLD_MAX_MS,
            )
            val check = object : Runnable {
                override fun run() {
                    if (!sessionGate.isValid(token)) return
                    val now = SystemClock.uptimeMillis()
                    val state = runCatching { overlayView?.display?.state }.getOrNull()
                    if (activeDismissPolicy.mode == PostSleepDismissMode.WAIT_DOZE_THEN_FADE) {
                        when (dozeTracker.evaluate(state, now)) {
                            WaitDozeHoldAction.ENTER_DOZE_FADE -> {
                                handleDozeEnteredOnMain(token, "display-poll($state)")
                            }
                            WaitDozeHoldAction.SILENT_DISMISS_STABLE_OFF -> {
                                logDiag(
                                    "ScreenOff(sysui): WAIT_DOZE 连续 STATE_OFF 稳定 >= ${WaitDozeHoldTracker.STABLE_STATE_OFF_DISMISS_MS}ms（口袋/点按直断屏），提前静默撤层",
                                )
                                scheduleCleanDismiss(token, 0L)
                            }
                            WaitDozeHoldAction.TIMEOUT_FADE -> {
                                startFadeOutOnMain(token, "aod-hold-timeout")
                            }
                            WaitDozeHoldAction.KEEP_WAITING -> {
                                mainHandler.postDelayed(this, 40L)
                            }
                        }
                        return
                    }
                    val elapsed = now - holdStartUptime
                    val displayDark = state == Display.STATE_OFF ||
                        state == Display.STATE_DOZE ||
                        state == Display.STATE_DOZE_SUSPEND
                    if (displayDark || elapsed >= POST_END_HOLD_MAX_MS) {
                        scheduleCleanDismiss(token, 0L)
                    } else {
                        mainHandler.postDelayed(this, 40L)
                    }
                }
            }
            holdCheckRunnable = check
            mainHandler.postDelayed(check, 60L)
        }

        fun onSystemScreenOff() {
            mainHandler.post {
                val token = sessionGate.currentToken()
                if (sessionGate.isValid(token) && waitingForScreenOff && overlayView != null) {
                    // 原生 AOD（普通/全屏）下必须跨过 ACTION_SCREEN_OFF 与瞬态 STATE_OFF，等待切入 DOZE 再淡出，防止二次亮屏闪屏
                    if (activeDismissPolicy.mode == PostSleepDismissMode.WAIT_DOZE_THEN_FADE) return@post
                    scheduleCleanDismiss(token, 0L)
                }
            }
        }

        /** `DreamService#setDozeScreenState(STATE_DOZE / STATE_DOZE_SUSPEND)` 纯只读触发锚点。 */
        fun onDozeScreenStateEntered(state: Int) {
            mainHandler.post {
                val token = sessionGate.currentToken()
                if (!sessionGate.isValid(token) || !waitingForScreenOff || overlayView == null) return@post
                if (activeDismissPolicy.mode != PostSleepDismissMode.WAIT_DOZE_THEN_FADE) return@post
                handleDozeEnteredOnMain(token, "setDozeScreenState($state)")
            }
        }

        /** 可选早期收敛锚点：`DozeServicePluginImpl#dealWithDoAnimationToAodFinishMsg`。 */
        fun onAodIntroAnimationFinished() {
            mainHandler.post {
                val token = sessionGate.currentToken()
                if (!sessionGate.isValid(token) || !waitingForScreenOff || overlayView == null) return@post
                if (!activeDismissPolicy.allowEarlyFinishHook || !dozeEntered || fadeOutStarted) return@post
                // 最短遮盖还没走完时，系统收口回调可能早于原生压暗结束。保留定时，不提前揭幕。
                if (compatFadeDelayRunnable != null) return@post
                startFadeOutOnMain(token, "aod-intro-finish-early")
            }
        }

        private fun handleDozeEnteredOnMain(token: Long, trigger: String) {
            if (!sessionGate.isValid(token) || fadeOutStarted) return
            if (dozeEntered) return
            dozeEntered = true
            holdCheckRunnable?.let { mainHandler.removeCallbacks(it) }
            holdCheckRunnable = null

            val coverDelayMs = activeDismissPolicy.coverDelayMs
            if (coverDelayMs > 0L) {
                val delayTask = Runnable {
                    if (sessionGate.isValid(token)) {
                        startFadeOutOnMain(token, "$trigger+${coverDelayMs}ms")
                    }
                }
                compatFadeDelayRunnable = delayTask
                mainHandler.postDelayed(delayTask, coverDelayMs)
            } else {
                startFadeOutOnMain(token, trigger)
            }
        }

        private fun startFadeOutOnMain(token: Long, reason: String) {
            if (!sessionGate.isValid(token) || fadeOutStarted) return
            val view = overlayView ?: run {
                sessionGate.finish(token)
                cleanupOnMain()
                return
            }
            fadeOutStarted = true
            compatFadeDelayRunnable?.let { mainHandler.removeCallbacks(it) }
            compatFadeDelayRunnable = null
            holdCheckRunnable?.let { mainHandler.removeCallbacks(it) }
            holdCheckRunnable = null
            logDiag(
                "ScreenOff(sysui): 原生 AOD 黑幕平滑淡出(${COMPAT_FADEOUT_DURATION_MS}ms, chain=${activeCompatChain ?: "static"}, by=$reason)",
            )
            val fade = ValueAnimator.ofFloat(view.alpha, 0f).apply {
                duration = COMPAT_FADEOUT_DURATION_MS
                interpolator = LinearInterpolator()
                addUpdateListener { va ->
                    if (sessionGate.isValid(token)) {
                        view.alpha = va.animatedValue as Float
                    }
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (sessionGate.finish(token)) {
                            cleanupOnMain()
                        }
                    }
                })
            }
            fadeOutAnimator = fade
            fade.start()
        }

        /** 主动亮屏/解锁取消：立即原子失效会话，主线程同步撤层，绝不补发原生睡眠。 */
        fun cancelOnWakeUp() {
            sessionGate.cancelAll()
            pendingSleepRef.set(null)
            runOnMainImmediate {
                cleanupOnMain()
            }
        }

        fun isPowerKeyReqRevoked(reqId: Long): Boolean = sessionGate.isPowerKeyReqRevoked(reqId)

        /** 按 `reqId` 精确取消电源键移交会话（忽略过期/不匹配的旧取消）。 */
        fun cancelByPowerKeyReqId(reqId: Long): Boolean {
            if (!sessionGate.cancelMatchingReqId(reqId)) {
                return false
            }
            pendingSleepRef.set(null)
            logDiag("ScreenOff(sysui): 收到匹配取消广播 reqId=$reqId，同步撤层保持亮屏")
            runOnMainImmediate {
                cleanupOnMain()
            }
            return true
        }

        private fun runOnMainImmediate(action: () -> Unit) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                action()
            } else {
                mainHandler.post(action)
            }
        }

        /** 停用/互斥中断：按会话号立即撤层，并妥善放行已接管但尚未执行的睡眠请求。 */
        fun abortAndReleaseSleep(reason: String) {
            runOnMainImmediate {
                val sleepToRelease = pendingSleepRef.getAndSet(null)
                val wasActive = sessionGate.cancelAll()
                if (!wasActive && overlayView == null && sleepToRelease == null) return@runOnMainImmediate
                cleanupOnMain()
                if (sleepToRelease != null && !sleepToRelease.isTriggered()) {
                    logDiag("ScreenOff(sysui): 中断撤层($reason)，放行已接管原生熄屏")
                    sleepToRelease.triggerOnce()
                }
            }
        }

        private fun invalidateAndReleaseSleepOnMain(token: Long, sleepOnce: OnceSleepAction) {
            if (!sessionGate.finish(token)) return
            pendingSleepRef.compareAndSet(sleepOnce, null)
            cleanupOnMain()
            sleepOnce.triggerOnce()
        }

        private fun scheduleCleanDismiss(token: Long, delayMs: Long) {
            dismissedAfterScreenOffRunnable?.let { mainHandler.removeCallbacks(it) }
            val task = Runnable {
                if (sessionGate.finish(token)) {
                    cleanupOnMain()
                }
            }
            dismissedAfterScreenOffRunnable = task
            if (delayMs <= 0L) {
                task.run()
            } else {
                mainHandler.postDelayed(task, delayMs)
            }
        }

        private fun cleanupOnMain() {
            captureTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            captureTimeoutRunnable = null
            holdCheckRunnable?.let { mainHandler.removeCallbacks(it) }
            holdCheckRunnable = null
            totalFuseRunnable?.let { mainHandler.removeCallbacks(it) }
            totalFuseRunnable = null
            dismissedAfterScreenOffRunnable?.let { mainHandler.removeCallbacks(it) }
            dismissedAfterScreenOffRunnable = null
            compatFadeDelayRunnable?.let { mainHandler.removeCallbacks(it) }
            compatFadeDelayRunnable = null
            activeCompatChain = null
            activeDismissPolicy = PostSleepDismissPolicy(PostSleepDismissMode.IMMEDIATE_ON_SCREEN_OFF)
            dozeEntered = false
            fadeOutStarted = false
            waitingForScreenOff = false
            pendingSleepRef.set(null)
            animator?.cancel()
            animator = null
            fadeOutAnimator?.cancel()
            fadeOutAnimator = null
            overlayView?.let { v ->
                runCatching { wm.removeViewImmediate(v) }
            }
            overlayView = null
            currentBitmap?.let { if (!it.isRecycled) runCatching { it.recycle() } }
            currentBitmap = null
        }

        private class OverlayView(
            context: Context,
            private val renderer: ScreenOffRenderer,
            private val bitmap: Bitmap,
        ) : View(context) {
            var progress: Float = 0f
            private var prepared = false

            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                if (w > 0 && h > 0) {
                    renderer.prepare(w, h, bitmap)
                    prepared = true
                }
            }

            override fun onDraw(canvas: Canvas) {
                if (!prepared && width > 0 && height > 0) {
                    renderer.prepare(width, height, bitmap)
                    prepared = true
                }
                renderer.draw(canvas, progress)
            }
        }
    }
}
