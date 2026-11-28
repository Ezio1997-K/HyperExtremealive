package com.frederic22.hyperextreme.hook.infinity

import android.content.res.Resources
import android.os.SystemClock
import android.view.MotionEvent
import android.view.SurfaceHolder
import com.frederic22.hyperextreme.data.InfinityFlag
import com.frederic22.hyperextreme.hook.HookRuntime
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * 运行在 `com.miui.miwallpaper` 进程的 Infinity 桌面输入桥：
 *
 * 将 `WallpaperService$Engine#onOffsetsChanged`（翻页偏移）与 `onTouchEvent`（跟手触摸）
 * 经由 `debug.hyperextreme.infinity_offset` / `infinity_touch` 桥接给 SystemUI 的 [InfinityRenderer]。
 *
 * 稳定性与完整度保障：
 * 1. Hook 回调内仅复制基础类型并入队，绝不在触摸/主线程直接写 `SystemProperties`；
 * 2. 单个后台守护线程异步消费并执行 `SystemProperties.set`，保留首次回读校验、失败停写与单次告警；
 * 3. `onOffsetsChanged` 16ms 节流窗口内保存最新翻页位置，窗口结束自动补发末次偏移，避免停手丢末帧；
 * 4. 触摸快照携带 `<seq>,<gestureId>,<action>,<downX>,<downY>,<x>,<y>,<pressed>`，即使接收端漏读
 *    `ACTION_DOWN` 仍可根据快照恢复拖动锚点与按压状态。
 */
internal object InfinityScrollBridge {

    private const val TAG = "INFINITY_SCROLL"
    private const val CLS_ENGINE = "android.service.wallpaper.WallpaperService\$Engine"
    private const val ENABLE_CACHE_MS = 1000L
    private const val THROTTLE_MS = 16L
    private const val MAX_DISCRETE_QUEUE = 8

    private class OffsetSample(
        val x: Float,
        val y: Float,
        val xStep: Float,
        val yStep: Float,
    )

    private class TouchSample(
        val gestureId: Int,
        val action: Int,
        val downX: Float,
        val downY: Float,
        val x: Float,
        val y: Float,
        val pressed: Boolean,
    )

    private val seq = AtomicInteger(0)
    private val gestureSeq = AtomicInteger(0)
    private val writeFailedLogged = AtomicBoolean(false)
    private val writeOkLogged = AtomicBoolean(false)
    private val workerStarted = AtomicBoolean(false)

    @Volatile private var writeBlocked = false
    @Volatile private var enableCacheAt = 0L
    @Volatile private var enableCacheVal = false

    private val queueLock = Object()
    private var pendingOffset: OffsetSample? = null
    private var pendingMove: TouchSample? = null
    private val discreteTouches = ArrayDeque<TouchSample>(MAX_DISCRETE_QUEUE)

    // 仅在触摸回调内跟踪当前手势（按 gestureId 绑定按下坐标）
    @Volatile private var activeGestureId = 0
    @Volatile private var activeDownX = 0f
    @Volatile private var activeDownY = 0f
    @Volatile private var activePressed = false

    // 仅由单一后台工作线程读写
    private var lastOffsetSentAt = 0L
    private var lastOffX = Float.NaN
    private var lastOffY = Float.NaN
    private var lastStepX = Float.NaN
    private var lastStepY = Float.NaN
    private var lastMoveSentAt = 0L

    private val setPropMethod: Method? by lazy {
        runCatching {
            Class.forName("android.os.SystemProperties")
                .getMethod("set", String::class.java, String::class.java)
        }.onFailure {
            reportWriteFailure("反射 android.os.SystemProperties#set 失败：${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull()
    }

    fun install(module: XposedModule, loader: ClassLoader): Boolean {
        val engineCls = runCatching { Class.forName(CLS_ENGINE, false, loader) }.getOrNull()
        if (engineCls == null) {
            HookRuntime.log("$TAG 未找到 $CLS_ENGINE")
            return false
        }
        var count = 0

        runCatching {
            val m = engineCls.getDeclaredMethod(
                "onOffsetsChanged",
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            m.isAccessible = true
            module.hook(m).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    if (!writeBlocked && isBridgeEnabled()) {
                        runCatching {
                            val args = chain.getArgs()
                            val x = args.getOrNull(0) as? Float
                            val y = args.getOrNull(1) as? Float
                            val xStep = args.getOrNull(2) as? Float
                            val yStep = args.getOrNull(3) as? Float
                            if (x != null && y != null && xStep != null && yStep != null &&
                                x.isFinite() && y.isFinite() && xStep.isFinite() && yStep.isFinite()
                            ) {
                                enqueueOffset(x, y, xStep, yStep)
                            }
                        }
                    }
                    return chain.proceed()
                }
            })
            count++
        }.onFailure {
            HookRuntime.log("$TAG 挂 onOffsetsChanged 失败：${it.javaClass.simpleName}: ${it.message}")
        }

        runCatching {
            val m = engineCls.getDeclaredMethod("onTouchEvent", MotionEvent::class.java)
            m.isAccessible = true
            module.hook(m).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    if (!writeBlocked && isBridgeEnabled()) {
                        runCatching {
                            val ev = chain.getArgs().firstOrNull { it is MotionEvent } as? MotionEvent
                            if (ev != null) {
                                enqueueTouch(chain.getThisObject(), ev)
                            }
                        }
                    }
                    return chain.proceed()
                }
            })
            count++
        }.onFailure {
            HookRuntime.log("$TAG 挂 onTouchEvent 失败：${it.javaClass.simpleName}: ${it.message}")
        }

        if (count > 0) {
            ensureWorker()
            HookRuntime.log("$TAG 已挂上 $count 个桌面输入桥 hook（异步单线程队列 + 末次偏移补发 + 快照手势恢复）")
        }
        return count > 0
    }

    private fun isBridgeEnabled(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - enableCacheAt < ENABLE_CACHE_MS) return enableCacheVal
        val active = HookRuntime.systemProperty(InfinityFlag.PROP_ACTIVE).trim() == "1"
        val gesture = HookRuntime.systemProperty(InfinityFlag.PROP_GESTURE).trim() != "0"
        val on = active && gesture
        enableCacheVal = on
        enableCacheAt = now
        return on
    }

    private fun enqueueOffset(x: Float, y: Float, xStep: Float, yStep: Float) {
        ensureWorker()
        synchronized(queueLock) {
            pendingOffset = OffsetSample(x, y, xStep, yStep)
            queueLock.notifyAll()
        }
    }

    private fun enqueueTouch(engine: Any?, ev: MotionEvent) {
        val action = ev.actionMasked
        if (action != MotionEvent.ACTION_DOWN &&
            action != MotionEvent.ACTION_MOVE &&
            action != MotionEvent.ACTION_UP &&
            action != MotionEvent.ACTION_CANCEL &&
            action != MotionEvent.ACTION_POINTER_DOWN &&
            action != MotionEvent.ACTION_POINTER_UP
        ) {
            return
        }
        val (w, h) = surfaceSize(engine)
        val nx = (ev.x / w).coerceIn(0f, 1f)
        val ny = (ev.y / h).coerceIn(0f, 1f)
        val gid: Int
        val dx: Float
        val dy: Float
        val pressed: Boolean
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                gid = gestureSeq.incrementAndGet()
                activeGestureId = gid
                activeDownX = nx
                activeDownY = ny
                activePressed = true
                dx = nx
                dy = ny
                pressed = true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!activePressed || activeGestureId == 0) {
                    gid = gestureSeq.incrementAndGet()
                    activeGestureId = gid
                    activeDownX = nx
                    activeDownY = ny
                    activePressed = true
                } else {
                    gid = activeGestureId
                }
                dx = activeDownX
                dy = activeDownY
                pressed = true
            }
            else -> {
                gid = if (activeGestureId > 0) activeGestureId else gestureSeq.incrementAndGet()
                dx = activeDownX
                dy = activeDownY
                activePressed = false
                pressed = false
            }
        }
        val sample = TouchSample(gid, action, dx, dy, nx, ny, pressed)
        ensureWorker()
        synchronized(queueLock) {
            if (action == MotionEvent.ACTION_MOVE) {
                pendingMove = sample
            } else {
                // 离散事件（DOWN/UP/CANCEL）直接丢弃旧的挂起 MOVE，避免释放后又覆盖成按压态
                if (!pressed) pendingMove = null
                if (discreteTouches.size >= MAX_DISCRETE_QUEUE) {
                    discreteTouches.removeFirst()
                }
                discreteTouches.addLast(sample)
            }
            queueLock.notifyAll()
        }
    }

    private fun ensureWorker() {
        if (!workerStarted.compareAndSet(false, true)) return
        Thread({ workerLoop() }, "he-infinity-scroll").apply {
            isDaemon = true
            start()
        }
    }

    private fun workerLoop() {
        while (true) {
            var offToSend: OffsetSample? = null
            var touchToSend: TouchSample? = null
            var waitMs = 0L

            synchronized(queueLock) {
                if (writeBlocked) {
                    pendingOffset = null
                    pendingMove = null
                    discreteTouches.clear()
                    runCatching { queueLock.wait() }
                    return@synchronized
                }
                val now = SystemClock.elapsedRealtime()
                if (discreteTouches.isNotEmpty()) {
                    touchToSend = discreteTouches.removeFirst()
                }
                val off = pendingOffset
                if (off != null) {
                    val elapsed = now - lastOffsetSentAt
                    if (elapsed >= THROTTLE_MS) {
                        offToSend = off
                        pendingOffset = null
                    } else {
                        waitMs = (THROTTLE_MS - elapsed).coerceAtLeast(1L)
                    }
                }
                if (touchToSend == null) {
                    val mv = pendingMove
                    if (mv != null) {
                        val elapsed = now - lastMoveSentAt
                        if (elapsed >= THROTTLE_MS) {
                            touchToSend = mv
                            pendingMove = null
                        } else {
                            val remain = (THROTTLE_MS - elapsed).coerceAtLeast(1L)
                            waitMs = if (waitMs == 0L) remain else minOf(waitMs, remain)
                        }
                    }
                }
                if (offToSend == null && touchToSend == null) {
                    runCatching {
                        if (waitMs > 0L) queueLock.wait(waitMs) else queueLock.wait()
                    }
                }
            }

            if (writeBlocked) continue

            offToSend?.let { sendOffset(it) }
            touchToSend?.let { sendTouch(it) }
        }
    }

    private fun sendOffset(o: OffsetSample) {
        val same = !lastOffX.isNaN() &&
            abs(o.x - lastOffX) < 1e-4f &&
            abs(o.y - lastOffY) < 1e-4f &&
            abs(o.xStep - lastStepX) < 1e-4f &&
            abs(o.yStep - lastStepY) < 1e-4f
        if (same) return
        lastOffsetSentAt = SystemClock.elapsedRealtime()
        lastOffX = o.x
        lastOffY = o.y
        lastStepX = o.xStep
        lastStepY = o.yStep
        val id = seq.incrementAndGet()
        val payload = String.format(Locale.US, "%d,%.4f,%.4f,%.4f,%.4f", id, o.x, o.y, o.xStep, o.yStep)
        setPropertySafe(InfinityFlag.PROP_OFFSET, payload)
    }

    private fun sendTouch(t: TouchSample) {
        if (t.action == MotionEvent.ACTION_MOVE) {
            lastMoveSentAt = SystemClock.elapsedRealtime()
        }
        val id = seq.incrementAndGet()
        val payload = String.format(
            Locale.US,
            "%d,%d,%d,%.4f,%.4f,%.4f,%.4f,%d",
            id,
            t.gestureId,
            t.action,
            t.downX,
            t.downY,
            t.x,
            t.y,
            if (t.pressed) 1 else 0,
        )
        setPropertySafe(InfinityFlag.PROP_TOUCH, payload)
    }

    private fun surfaceSize(engine: Any?): Pair<Float, Float> {
        if (engine != null) {
            val frame = runCatching {
                val holder = engine.javaClass.getMethod("getSurfaceHolder").invoke(engine) as? SurfaceHolder
                holder?.surfaceFrame
            }.getOrNull()
            if (frame != null && frame.width() > 0 && frame.height() > 0) {
                return frame.width().toFloat() to frame.height().toFloat()
            }
        }
        val dm = Resources.getSystem().displayMetrics
        return dm.widthPixels.coerceAtLeast(1).toFloat() to dm.heightPixels.coerceAtLeast(1).toFloat()
    }

    private fun setPropertySafe(key: String, value: String) {
        if (writeBlocked) return
        val method = setPropMethod ?: return
        val firstAttempt = !writeOkLogged.get()
        runCatching {
            method.invoke(null, key, value)
            if (firstAttempt) {
                val readback = HookRuntime.systemProperty(key).trim()
                if (readback == value) {
                    if (writeOkLogged.compareAndSet(false, true)) {
                        HookRuntime.log("$TAG 首次写入成功（$key=$value）")
                    }
                } else {
                    reportWriteFailure(
                        "写属性回读不匹配（疑似 SELinux 拦截，key=$key want='$value' got='$readback'），已自动停用桌面桥写入",
                    )
                }
            }
        }.onFailure { t ->
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            reportWriteFailure(
                "写属性失败（key=$key，${cause.javaClass.simpleName}: ${cause.message}），已自动停用桌面桥写入",
            )
        }
    }

    private fun reportWriteFailure(reason: String) {
        writeBlocked = true
        if (writeFailedLogged.compareAndSet(false, true)) {
            HookRuntime.log("$TAG $reason")
        }
    }
}
