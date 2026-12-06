package com.frederic22.hyperextreme.hook.screenoff

import android.annotation.SuppressLint
import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserHandle
import android.util.Log
import android.view.Display
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 物理电源键 Hook 签名成对解析结果（独立抽离便于跨 API 单测）：
 * 仅当「短按入口（`powerPress`）+ 灭屏点（`goToSleep` / `sleepDefaultDisplay*`）+ 入睡通知（`startedGoingToSleep`）」
 * 全部匹配齐全时才允许安装，否则完整放弃/回退，绝不留半成品 Hook。
 */
internal data class PowerKeyMethodSpec(
    val powerPressMethods: List<Method>,
    val sleepMethods: List<SleepMethodBinding>,
    val startedGoingToSleepMethods: List<Method>,
) {
    fun isComplete(): Boolean =
        powerPressMethods.isNotEmpty() &&
            sleepMethods.isNotEmpty() &&
            startedGoingToSleepMethods.isNotEmpty()
}

internal enum class SleepSignatureKind {
    /** `(long eventTime, int reason, int flags) -> void` — `goToSleep` / `sleepDefaultDisplay`。 */
    TIME_REASON_FLAGS,
}

internal data class SleepMethodBinding(
    val method: Method,
    val kind: SleepSignatureKind,
)

internal object PowerKeySignatureResolver {
    fun resolve(pwmClass: Class<*>): PowerKeyMethodSpec {
        val declared = pwmClass.declaredMethods

        // 1. 短按入口：兼容 API 33 powerPress(long, int, boolean) 与 API 34–37 powerPress(long, int, int)
        val powerPress = declared.filter { m ->
            m.name == "powerPress" &&
                m.parameterCount == 3 &&
                m.parameterTypes[0] == Long::class.javaPrimitiveType &&
                m.parameterTypes[1] == Int::class.javaPrimitiveType &&
                (m.parameterTypes[2] == Int::class.javaPrimitiveType ||
                    m.parameterTypes[2] == Boolean::class.javaPrimitiveType)
        }

        // 2. 灭屏点：仅接管返回类型为 void 的三参 goToSleep(JII)V / sleepDefaultDisplay(JII)V；
        //    严禁接管返回 boolean 的 sleepDefaultDisplayFromPowerButton(JI)Z（返回 null 会在拆箱时抛出 NPE）。
        val sleepBindings = ArrayList<SleepMethodBinding>(2)
        for (m in declared) {
            val p = m.parameterTypes
            if ((m.name == "goToSleep" || m.name == "sleepDefaultDisplay") &&
                m.returnType == Void.TYPE &&
                p.size == 3 &&
                p[0] == Long::class.javaPrimitiveType &&
                p[1] == Int::class.javaPrimitiveType &&
                p[2] == Int::class.javaPrimitiveType
            ) {
                sleepBindings.add(SleepMethodBinding(m, SleepSignatureKind.TIME_REASON_FLAGS))
            }
        }

        // 3. 必要兜底完成点：startedGoingToSleep(...)
        val startedGoingToSleep = declared.filter { it.name == "startedGoingToSleep" }

        return PowerKeyMethodSpec(
            powerPressMethods = powerPress,
            sleepMethods = sleepBindings,
            startedGoingToSleepMethods = startedGoingToSleep,
        )
    }
}

/**
 * 物理电源键短按灭屏移交状态机（纯逻辑抽离，零 Android 框架强依赖，便于单测）：
 *
 * 1. **双阶段看门狗**：
 *    - 阶段 A（接单看门狗，`300ms`）：等待 SystemUI 回发 `ACK(accepted, animDurationMs)`；超时或 NACK 立即放行原灭屏；
 *    - 阶段 B（最终灭屏看门狗，`dur + 800ms`）：收到 `accepted=true` ACK 后不撤掉保护，切换为覆盖动画时长 + 缓冲的最终看门狗；
 *      仅当系统确认进入睡眠（`startedGoingToSleep`）或用户经第二次普通短按主动取消时才撤销；超时未睡则由 `system_server` 自动补发原灭屏；
 * 2. **无副作用二次按键取消**：
 *    - 不再在 `interceptPowerKeyDown` 提前消费 DOWN 事件，让通话/截屏组合键/长按关机/双击相机/SOS 全部走系统原生判定；
 *    - 仅在已确认的第二次普通短按（`powerPress(count == 1)`）命中挂起态时，发送带 `reqId` 的 `CANCEL` 取消对应动画并保持亮屏。
 */
internal class PowerKeyHandoffStateMachine(
    private val isEnabled: () -> Boolean,
    private val nowUptimeMs: () -> Long,
    private val scheduleWatchdog: (reqId: Long, delayMs: Long, isFinal: Boolean, onTimeout: () -> Unit) -> () -> Unit,
    private val dispatchSleepToSystemUi: (reqId: Long, eventTime: Long, flags: Int) -> Boolean,
    private val dispatchCancelToSystemUi: (reqId: Long) -> Unit,
    private val executeFallbackSleep: (eventTime: Long, flags: Int) -> Unit,
    private val ackWatchdogTimeoutMs: Long = PowerKeyBridgeProtocol.WATCHDOG_TIMEOUT_MS,
    private val finalWatchdogBufferMs: Long = PowerKeyBridgeProtocol.FINAL_WATCHDOG_BUFFER_MS,
    private val defaultFinalWatchdogMs: Long = PowerKeyBridgeProtocol.DEFAULT_FINAL_WATCHDOG_MS,
    private val minFinalWatchdogMs: Long = PowerKeyBridgeProtocol.MIN_FINAL_WATCHDOG_MS,
    private val maxFinalWatchdogMs: Long = PowerKeyBridgeProtocol.MAX_FINAL_WATCHDOG_MS,
    private val maxCancelWindowMs: Long = PowerKeyBridgeProtocol.MAX_CANCEL_WINDOW_MS,
) {
    private val lock = Any()
    private val reqSeq = AtomicLong(0L)
    private val inShortPowerPress = ThreadLocal<Boolean>()
    private val inFallbackBypass = ThreadLocal<Boolean>()

    private data class PendingHandoff(
        val reqId: Long,
        val eventTime: Long,
        val flags: Int,
        val startedUptimeMs: Long,
        var acceptedBySysUi: Boolean = false,
        var fallbackExecuted: Boolean = false,
        var cancelAckWatchdog: (() -> Unit)? = null,
        var cancelFinalWatchdog: (() -> Unit)? = null,
    )

    private var pending: PendingHandoff? = null

    fun enterShortPowerPress(count: Int): Boolean {
        if (count != 1) return false
        inShortPowerPress.set(true)
        return true
    }

    fun exitShortPowerPress(entered: Boolean) {
        if (entered) inShortPowerPress.remove()
    }

    /**
     * 在 `powerPress(eventTime, count, ...)` 入口且 `count == 1` 时调用：
     * 若当前存在有效挂起移交（等待 ACK 或动画播放中），消费本次已确认的普通短按、撤销两级看门狗、
     * 发送匹配 `reqId` 的取消广播给 SystemUI 并返回 `true`（不补发灭屏，保持亮屏）。
     */
    fun tryCancelPendingOnShortPowerPress(count: Int): Boolean {
        if (count != 1) return false
        val cancelReqId: Long = synchronized(lock) {
            val cur = pending ?: return false
            val age = nowUptimeMs() - cur.startedUptimeMs
            if (age !in 0L..maxCancelWindowMs) {
                cancelAllWatchdogsLocked(cur)
                pending = null
                return false
            }
            cancelAllWatchdogsLocked(cur)
            cur.fallbackExecuted = true
            pending = null
            cur.reqId
        }
        runCatching { dispatchCancelToSystemUi(cancelReqId) }
        return true
    }

    /**
     * 在 `PhoneWindowManager#goToSleep / sleepDefaultDisplay*` 中调用。
     * @return `true` 表示本次灭屏已被接管并移交 SystemUI（调用方应跳过原 `chain.proceed()`）；
     *         `false` 表示直接放行原系统灭屏。
     */
    fun onGoToSleepIntercept(eventTime: Long, reason: Int, flags: Int): Boolean {
        if (inFallbackBypass.get() == true) return false
        if (inShortPowerPress.get() != true) return false
        if (reason != PowerKeyBridgeProtocol.GO_TO_SLEEP_REASON_POWER_BUTTON) return false
        if (!isEnabled()) return false

        val reqId = reqSeq.incrementAndGet()
        val now = nowUptimeMs()
        val handoff = PendingHandoff(
            reqId = reqId,
            eventTime = eventTime,
            flags = flags,
            startedUptimeMs = now,
        )

        synchronized(lock) {
            pending?.let { cancelAllWatchdogsLocked(it) }
            pending = handoff
            handoff.cancelAckWatchdog = scheduleWatchdog(reqId, ackWatchdogTimeoutMs, false) {
                onAckWatchdogTimeout(reqId)
            }
        }

        val sent = runCatching { dispatchSleepToSystemUi(reqId, eventTime, flags) }.getOrDefault(false)
        if (!sent) {
            synchronized(lock) {
                if (pending?.reqId == reqId) {
                    cancelAllWatchdogsLocked(handoff)
                    pending = null
                }
            }
            return false
        }
        return true
    }

    fun computeFinalWatchdogDelayMs(animDurationMs: Long): Long =
        if (animDurationMs > 0L) {
            (animDurationMs + finalWatchdogBufferMs).coerceIn(minFinalWatchdogMs, maxFinalWatchdogMs)
        } else {
            defaultFinalWatchdogMs
        }

    fun onSystemUiAck(reqId: Long, accepted: Boolean, animDurationMs: Long = 0L) {
        var fallbackArgs: Pair<Long, Int>? = null
        synchronized(lock) {
            val cur = pending ?: return
            if (cur.reqId != reqId) return
            cur.cancelAckWatchdog?.invoke()
            cur.cancelAckWatchdog = null
            if (accepted) {
                if (cur.acceptedBySysUi) return
                cur.acceptedBySysUi = true
                val finalDelay = computeFinalWatchdogDelayMs(animDurationMs)
                cur.cancelFinalWatchdog = scheduleWatchdog(reqId, finalDelay, true) {
                    onFinalWatchdogTimeout(reqId)
                }
                return
            }
            cancelAllWatchdogsLocked(cur)
            pending = null
            if (!cur.fallbackExecuted) {
                cur.fallbackExecuted = true
                fallbackArgs = cur.eventTime to cur.flags
            }
        }
        fallbackArgs?.let { (et, fl) -> invokeFallbackProtected(et, fl) }
    }

    private fun onAckWatchdogTimeout(reqId: Long) {
        var fallbackArgs: Pair<Long, Int>? = null
        synchronized(lock) {
            val cur = pending ?: return
            if (cur.reqId != reqId || cur.acceptedBySysUi) return
            cur.cancelAckWatchdog = null
            cur.cancelFinalWatchdog?.invoke()
            cur.cancelFinalWatchdog = null
            pending = null
            if (!cur.fallbackExecuted) {
                cur.fallbackExecuted = true
                fallbackArgs = cur.eventTime to cur.flags
            }
        }
        fallbackArgs?.let { (et, fl) ->
            // 300ms 接单超时兜底前先向 SystemUI 撤销同一 reqId，杜绝迟到的 SLEEP 广播被重放或二次补发灭屏
            runCatching { dispatchCancelToSystemUi(reqId) }
            invokeFallbackProtected(et, fl)
        }
    }

    private fun onFinalWatchdogTimeout(reqId: Long) {
        var fallbackArgs: Pair<Long, Int>? = null
        synchronized(lock) {
            val cur = pending ?: return
            if (cur.reqId != reqId || !cur.acceptedBySysUi) return
            cur.cancelAckWatchdog?.invoke()
            cur.cancelAckWatchdog = null
            cur.cancelFinalWatchdog = null
            pending = null
            if (!cur.fallbackExecuted) {
                cur.fallbackExecuted = true
                fallbackArgs = cur.eventTime to cur.flags
            }
        }
        fallbackArgs?.let { (et, fl) -> invokeFallbackProtected(et, fl) }
    }

    /** 系统真正开始进入睡眠时撤销两级看门狗并清理挂起状态。 */
    fun onStartedGoingToSleep() {
        synchronized(lock) {
            val cur = pending ?: return
            cancelAllWatchdogsLocked(cur)
            pending = null
        }
    }

    fun hasPendingHandoff(): Boolean = synchronized(lock) { pending != null }

    fun isAwaitingFinalSleep(): Boolean = synchronized(lock) { pending?.acceptedBySysUi == true }

    private fun cancelAllWatchdogsLocked(cur: PendingHandoff) {
        cur.cancelAckWatchdog?.invoke()
        cur.cancelAckWatchdog = null
        cur.cancelFinalWatchdog?.invoke()
        cur.cancelFinalWatchdog = null
    }

    private fun invokeFallbackProtected(eventTime: Long, flags: Int) {
        inFallbackBypass.set(true)
        try {
            executeFallbackSleep(eventTime, flags)
        } finally {
            inFallbackBypass.remove()
        }
    }
}

/**
 * `system_server`（`android`）侧极轻量物理电源键短按灭屏接管 Hook。
 *
 * 严格约束：
 * - 零引用 Compose / Miuix / GL / Renderer / `MaskPrefs` 等任何重类；
 * - 成对匹配全部必需方法（`powerPress` + `goToSleep/sleepDefaultDisplay*` + `startedGoingToSleep`），
 *   任一缺失或挂接失败立即卸载已挂钩子并完整交还系统；
 * - 全部反射与系统调用均包裹 `runCatching`，绝不影响 `system_server` 稳定性。
 */
internal object PowerKeyScreenOffHook {

    private const val LOG_TAG = "MaskSwapHook"
    private const val CLS_PHONE_WINDOW_MANAGER = "com.android.server.policy.PhoneWindowManager"
    private const val CLS_SYSTEM_PROPERTIES = "android.os.SystemProperties"
    internal const val DEFAULT_DISPLAY_GROUP_ID = 0

    /**
     * 主屏电源键短按隔离：
     * - API 34–37 签名 `powerPress(long eventTime, int count, int displayId)` 中仅放行主屏 `DEFAULT_DISPLAY(0)`；
     * - API 33 签名 `powerPress(long eventTime, int count, boolean beganFromNonInteractive)` 第 3 参为 Boolean，直接视为有效主屏入口。
     */
    internal fun isDefaultDisplayPowerPress(thirdArg: Any?): Boolean =
        thirdArg !is Int || thirdArg == Display.DEFAULT_DISPLAY

    /**
     * 主电源组入睡隔离：
     * - API 33 单参 `startedGoingToSleep(int reason)` 为全局入睡通知，不按 `displayGroupId` 过滤；
     * - API 34+ 双参 `startedGoingToSleep(int displayGroupId, int reason)` 仅允许主电源组（`0`）撤消主屏看门狗。
     */
    internal fun isDefaultDisplayGroupSleep(paramCount: Int, firstArg: Any?): Boolean =
        paramCount <= 1 || firstArg !is Int || firstArg == DEFAULT_DISPLAY_GROUP_ID

    internal fun isDefaultDisplayGroupSleep(firstArg: Any?): Boolean =
        isDefaultDisplayGroupSleep(paramCount = 2, firstArg = firstArg)

    private val installed = AtomicBoolean(false)
    private val ackReceiverRegistered = AtomicBoolean(false)

    @Volatile
    private var pwmRef: WeakReference<Any>? = null

    @Volatile
    private var sysPropsGetMethod: Method? = null

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val stateMachine: PowerKeyHandoffStateMachine = PowerKeyHandoffStateMachine(
        isEnabled = { isPowerKeyTakeoverEnabled() },
        nowUptimeMs = { SystemClock.uptimeMillis() },
        scheduleWatchdog = { reqId, delayMs, isFinal, onTimeout ->
            val r = Runnable {
                if (isFinal) {
                    Log.w(LOG_TAG, "ScreenOff(sys_server): 最终灭屏看门狗(${delayMs}ms)超时 req=$reqId，自动补发原生灭屏")
                } else {
                    Log.w(LOG_TAG, "ScreenOff(sys_server): SystemUI 接单看门狗(${delayMs}ms)超时 req=$reqId，自动放行原生灭屏")
                }
                onTimeout()
            }
            mainHandler.postDelayed(r, delayMs)
            val cancelWatchdog: () -> Unit = { mainHandler.removeCallbacks(r) }
            cancelWatchdog
        },
        dispatchSleepToSystemUi = { reqId, eventTime, flags ->
            val pwm = pwmRef?.get()
            if (resolveContext(pwm) == null) {
                false
            } else {
                val intent = Intent(PowerKeyBridgeProtocol.ACTION_POWER_KEY_SLEEP).apply {
                    putExtra(PowerKeyBridgeProtocol.EXTRA_REQ_ID, reqId)
                    putExtra(PowerKeyBridgeProtocol.EXTRA_EVENT_TIME, eventTime)
                    putExtra(PowerKeyBridgeProtocol.EXTRA_FLAGS, flags)
                }
                mainHandler.post {
                    val host = pwmRef?.get() ?: pwm
                    val ackReady = host != null && ensureAckReceiverRegisteredOnMain(host)
                    val sent = ackReady && sendToSystemUi(intent)
                    if (!sent) {
                        stateMachine.onSystemUiAck(reqId, accepted = false)
                    }
                }
            }
        },
        dispatchCancelToSystemUi = { reqId ->
            Log.w(LOG_TAG, "ScreenOff(sys_server): 动画期间二次普通短按电源键，发送取消广播 reqId=$reqId")
            val intent = Intent(PowerKeyBridgeProtocol.ACTION_POWER_KEY_CANCEL).apply {
                putExtra(PowerKeyBridgeProtocol.EXTRA_REQ_ID, reqId)
            }
            mainHandler.post {
                sendToSystemUi(intent)
            }
        },
        executeFallbackSleep = { eventTime, flags ->
            invokeOriginalGoToSleep(eventTime, flags)
        },
    )

    @SuppressLint("PrivateApi")
    fun install(module: XposedModule, loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        runCatching {
            val spCls = Class.forName(CLS_SYSTEM_PROPERTIES, false, loader)
            sysPropsGetMethod = spCls.getMethod("get", String::class.java, String::class.java)
        }
        val pwmCls = runCatching {
            Class.forName(CLS_PHONE_WINDOW_MANAGER, false, loader)
        }.getOrNull() ?: run {
            installed.set(false)
            Log.w(LOG_TAG, "ScreenOff(sys_server): 未找到 $CLS_PHONE_WINDOW_MANAGER，跳过安装")
            return
        }

        val spec = PowerKeySignatureResolver.resolve(pwmCls)
        val hasPowerManagerFallback = runCatching {
            PowerManager::class.java.getMethod(
                "goToSleep",
                Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            true
        }.getOrDefault(false)
        if (!spec.isComplete() || !hasPowerManagerFallback) {
            installed.set(false)
            Log.w(
                LOG_TAG,
                "ScreenOff(sys_server): 电源键成对签名不完整(powerPress=${spec.powerPressMethods.size}, " +
                    "sleep=${spec.sleepMethods.size}, startedGoingToSleep=${spec.startedGoingToSleepMethods.size}, " +
                    "pmFallback=$hasPowerManagerFallback)，放弃安装并完整交还系统",
            )
            return
        }

        val handles = ArrayList<XposedInterface.HookHandle>(
            spec.powerPressMethods.size + spec.sleepMethods.size + spec.startedGoingToSleepMethods.size,
        )
        var powerPressOk = 0
        var sleepOk = 0
        var startedSleepOk = 0

        // 1. 短按入口：powerPress(long, int, int) / powerPress(long, int, boolean)
        for (m in spec.powerPressMethods) {
            runCatching {
                m.isAccessible = true
                val handle = module.hook(m).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val thirdArg = chain.getArgs().getOrNull(2)
                        if (!isDefaultDisplayPowerPress(thirdArg)) {
                            return chain.proceed()
                        }
                        chain.getThisObject()?.let { pwm ->
                            pwmRef = WeakReference(pwm)
                            ensureAckReceiverRegistered(pwm)
                        }
                        val count = (chain.getArg(1) as? Int) ?: 0
                        // 仅在已确认的第二次普通短按命中挂起态时取消动画并保持亮屏，不干扰长按/组合键/通话/SOS
                        if (stateMachine.tryCancelPendingOnShortPowerPress(count)) {
                            return null
                        }
                        val entered = stateMachine.enterShortPowerPress(count)
                        return try {
                            chain.proceed()
                        } finally {
                            stateMachine.exitShortPowerPress(entered)
                        }
                    }
                })
                handles.add(handle)
                powerPressOk++
            }.onFailure {
                Log.w(LOG_TAG, "ScreenOff(sys_server): hook powerPress 失败 ${it.javaClass.simpleName}:${it.message}")
            }
        }

        // 2. 灭屏点：仅接管 void 返回类型的 goToSleep(JII)V / sleepDefaultDisplay(JII)V
        for (binding in spec.sleepMethods) {
            runCatching {
                binding.method.isAccessible = true
                val handle = module.hook(binding.method).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        chain.getThisObject()?.let { pwm ->
                            pwmRef = WeakReference(pwm)
                            ensureAckReceiverRegistered(pwm)
                        }
                        val eventTime = (chain.getArg(0) as? Long) ?: SystemClock.uptimeMillis()
                        val reason = (chain.getArg(1) as? Int) ?: -1
                        val flags = (chain.getArg(2) as? Int) ?: 0
                        val intercepted = runCatching {
                            stateMachine.onGoToSleepIntercept(eventTime, reason, flags)
                        }.getOrDefault(false)
                        if (intercepted) {
                            Log.w(
                                LOG_TAG,
                                "ScreenOff(sys_server): 拦截物理电源键短按 ${binding.method.name}(reason=$reason flags=$flags)，已移交 SystemUI",
                            )
                            return null
                        }
                        return chain.proceed()
                    }
                })
                handles.add(handle)
                sleepOk++
            }.onFailure {
                Log.w(LOG_TAG, "ScreenOff(sys_server): hook ${binding.method.name} 失败 ${it.javaClass.simpleName}:${it.message}")
            }
        }

        // 3. 必要完成点：startedGoingToSleep(int) / startedGoingToSleep(int, int)
        for (m in spec.startedGoingToSleepMethods) {
            runCatching {
                m.isAccessible = true
                val paramCount = m.parameterCount
                val handle = module.hook(m).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val firstArg = chain.getArgs().firstOrNull()
                        if (!isDefaultDisplayGroupSleep(paramCount, firstArg)) {
                            return chain.proceed()
                        }
                        stateMachine.onStartedGoingToSleep()
                        return chain.proceed()
                    }
                })
                handles.add(handle)
                startedSleepOk++
            }.onFailure {
                Log.w(LOG_TAG, "ScreenOff(sys_server): hook startedGoingToSleep 失败 ${it.javaClass.simpleName}:${it.message}")
            }
        }

        // 原子全量校验：任一必需配对缺失则卸载全部已挂钩子并完整交还系统
        if (powerPressOk == 0 || sleepOk == 0 || startedSleepOk == 0) {
            for (h in handles) {
                runCatching { h.unhook() }
            }
            installed.set(false)
            Log.w(
                LOG_TAG,
                "ScreenOff(sys_server): 成对挂接不完整(powerPress=$powerPressOk, sleep=$sleepOk, startedGoingToSleep=$startedSleepOk)，已卸载 ${handles.size} 处钩子并完整交还系统",
            )
            return
        }

        Log.w(
            LOG_TAG,
            "ScreenOff(sys_server): 物理电源键短按接管已成对安装（powerPress=$powerPressOk, sleep=$sleepOk, startedGoingToSleep=$startedSleepOk）",
        )
    }

    private fun isPowerKeyTakeoverEnabled(): Boolean = runCatching {
        val value = sysPropsGetMethod?.invoke(
            null,
            PowerKeyBridgeProtocol.PROP_POWER_KEY_ENABLED,
            "0",
        ) as? String
        value?.trim() == "1"
    }.getOrDefault(false)

    private fun resolveContext(pwm: Any?): Context? = runCatching {
        if (pwm == null) return null
        val f = findField(pwm.javaClass, "mContext") ?: return null
        f.get(pwm) as? Context
    }.getOrNull()

    private fun ensureAckReceiverRegistered(pwm: Any) {
        if (ackReceiverRegistered.get()) return
        val pwmWeak = WeakReference(pwm)
        mainHandler.post {
            val host = pwmWeak.get() ?: pwmRef?.get() ?: return@post
            ensureAckReceiverRegisteredOnMain(host)
        }
    }

    private fun ensureAckReceiverRegisteredOnMain(pwm: Any): Boolean {
        if (ackReceiverRegistered.get()) return true
        val ctx = resolveContext(pwm) ?: return false
        if (!ackReceiverRegistered.compareAndSet(false, true)) return ackReceiverRegistered.get()
        return runCatching {
            val rx = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action != PowerKeyBridgeProtocol.ACTION_POWER_KEY_ACK) return
                    if (Build.VERSION.SDK_INT >= 34) {
                        val sender = runCatching { sentFromPackage }.getOrNull()
                            ?: runCatching {
                                Intent::class.java.getMethod("getSender").invoke(intent) as? String
                            }.getOrNull()
                        if (!PowerKeyBridgeProtocol.isTrustedSystemUiSender(sender)) return
                    }
                    val reqId = intent.getLongExtra(PowerKeyBridgeProtocol.EXTRA_REQ_ID, -1L)
                    val accepted = intent.getBooleanExtra(PowerKeyBridgeProtocol.EXTRA_ACCEPTED, false)
                    val animDurationMs = intent.getLongExtra(PowerKeyBridgeProtocol.EXTRA_ANIM_DURATION_MS, 0L)
                    if (reqId > 0L) {
                        stateMachine.onSystemUiAck(reqId, accepted, animDurationMs)
                    }
                }
            }
            val filter = IntentFilter(PowerKeyBridgeProtocol.ACTION_POWER_KEY_ACK)
            ctx.registerReceiver(
                rx,
                filter,
                PowerKeyBridgeProtocol.PERM_SYSTEM_UI_BRIDGE,
                mainHandler,
                Context.RECEIVER_EXPORTED,
            )
            Log.w(LOG_TAG, "ScreenOff(sys_server): 已注册 SystemUI ACK 接收器")
            true
        }.onFailure {
            ackReceiverRegistered.set(false)
            Log.w(LOG_TAG, "ScreenOff(sys_server): 注册 ACK 接收器失败 ${it.javaClass.simpleName}:${it.message}")
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    private fun sendToSystemUi(intent: Intent): Boolean = runCatching {
        val ctx = resolveContext(pwmRef?.get()) ?: return false
        intent.setPackage(PowerKeyBridgeProtocol.SYSTEM_UI_PACKAGE)
        intent.addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        val userSystem = runCatching {
            UserHandle::class.java.getField("SYSTEM").get(null) as? UserHandle
        }.getOrNull()
        val opts = if (Build.VERSION.SDK_INT >= 34) {
            runCatching {
                BroadcastOptions.makeBasic()
                    .setShareIdentityEnabled(true)
                    .toBundle()
            }.getOrNull()
        } else {
            null
        }
        val sentWithOpts = if (userSystem != null && opts != null) {
            runCatching {
                val m = ctx.javaClass.getMethod(
                    "sendBroadcastAsUser",
                    Intent::class.java,
                    UserHandle::class.java,
                    String::class.java,
                    Bundle::class.java,
                )
                m.invoke(ctx, intent, userSystem, PowerKeyBridgeProtocol.PERM_SYSTEM_UI_BRIDGE, opts)
                true
            }.getOrDefault(false)
        } else {
            false
        }
        if (sentWithOpts) return@runCatching true
        val sendAsUser = if (userSystem != null) {
            runCatching {
                ctx.javaClass.getMethod(
                    "sendBroadcastAsUser",
                    Intent::class.java,
                    UserHandle::class.java,
                    String::class.java,
                )
            }.getOrNull()
        } else {
            null
        }
        if (sendAsUser != null && userSystem != null) {
            sendAsUser.invoke(ctx, intent, userSystem, PowerKeyBridgeProtocol.PERM_SYSTEM_UI_BRIDGE)
        } else if (Build.VERSION.SDK_INT >= 34 && opts != null) {
            ctx.sendBroadcast(intent, PowerKeyBridgeProtocol.PERM_SYSTEM_UI_BRIDGE, opts)
        } else {
            ctx.sendBroadcast(intent, PowerKeyBridgeProtocol.PERM_SYSTEM_UI_BRIDGE)
        }
        true
    }.onFailure {
        Log.w(LOG_TAG, "ScreenOff(sys_server): 发送广播至 SystemUI 失败 ${it.javaClass.simpleName}:${it.message}")
    }.getOrDefault(false)

    private fun invokeOriginalGoToSleep(eventTime: Long, flags: Int) {
        val pwm = pwmRef?.get() ?: return
        val freshTime = SystemClock.uptimeMillis().coerceAtLeast(eventTime)
        val invoked = runCatching {
            val pmField = findField(pwm.javaClass, "mPowerManager") ?: return@runCatching false
            val pm = pmField.get(pwm) as? PowerManager ?: return@runCatching false
            val m = PowerManager::class.java.getMethod(
                "goToSleep",
                Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            m.invoke(
                pm,
                freshTime,
                PowerKeyBridgeProtocol.GO_TO_SLEEP_REASON_POWER_BUTTON,
                flags,
            )
            true
        }.onFailure {
            Log.w(LOG_TAG, "ScreenOff(sys_server): 兜底放行 goToSleep 失败 ${it.javaClass.simpleName}:${it.message}")
        }.getOrDefault(false)
        if (!invoked) {
            runCatching {
                val m = findMethod(
                    pwm.javaClass,
                    "goToSleep",
                    Long::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                )
                m?.invoke(
                    pwm,
                    freshTime,
                    PowerKeyBridgeProtocol.GO_TO_SLEEP_REASON_POWER_BUTTON,
                    flags,
                )
            }
        }
    }

    private fun findField(start: Class<*>, name: String): java.lang.reflect.Field? {
        var cur: Class<*>? = start
        while (cur != null) {
            val f = runCatching { cur.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
            if (f != null) return f
            cur = cur.superclass
        }
        return null
    }

    private fun findMethod(start: Class<*>, name: String, vararg params: Class<*>): Method? {
        var cur: Class<*>? = start
        while (cur != null) {
            val m = runCatching { cur.getDeclaredMethod(name, *params).apply { isAccessible = true } }.getOrNull()
            if (m != null) return m
            cur = cur.superclass
        }
        return null
    }
}
