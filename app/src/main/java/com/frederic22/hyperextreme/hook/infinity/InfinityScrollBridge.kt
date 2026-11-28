package com.frederic22.hyperextreme.hook.infinity

import android.content.res.Resources
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.SurfaceHolder
import com.frederic22.hyperextreme.data.InfinityFlag
import com.frederic22.hyperextreme.hook.HookRuntime
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * 运行在 `com.miui.miwallpaper` 进程的 Infinity 桌面输入桥：
 *
 * 1. 优先 Hook `WallpaperService$Engine#doOffsetsChanged(boolean)`（反射读取框架同步好的
 *    `mPendingXOffset / mPendingYOffset / mPendingXOffsetStep / mPendingYOffsetStep`）与
 *    `dispatchPointer(MotionEvent)`，绕开 MIUI `ImageWallpaper$DesktopEngine` 覆写虚方法不调 `super` 的问题，
 *    同时保留 `onOffsetsChanged` / `onTouchEvent` 作为降级兜底；
 * 2. 仅对活跃的非锁屏桌面 `Engine`（弱引用管理）在启用桌面跟随时，在主线程动态补调
 *    `setTouchEventsEnabled(true)` 与 `setOffsetNotificationsEnabled(true)`，并拦截宿主改回 `false`；
 *    关闭 Infinity 或关闭「桌面滑动跟随」后自动还原为 `false`；
 * 3. 单后台守护线程异步写 `debug.hyperextreme.infinity_offset` / `infinity_touch`，带首次回读校验、
 *    16ms 节流与末次偏移补发。
 */
internal object InfinityScrollBridge {

    private const val TAG = "INFINITY_SCROLL"
    private const val CLS_ENGINE = "android.service.wallpaper.WallpaperService\$Engine"
    private const val ENABLE_CACHE_MS = 800L
    private const val IDLE_FLAG_SYNC_MS = 1000L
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
    private val offsetOkLogged = AtomicBoolean(false)
    private val touchOkLogged = AtomicBoolean(false)
    private val workerStarted = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val internalFlagCall = ThreadLocal<Boolean>()

    @Volatile private var writeBlocked = false
    @Volatile private var enableCacheAt = 0L
    @Volatile private var enableCacheVal = false
    @Volatile private var dispatchPointerHooked = false

    // 活跃桌面 Engine 弱引用与标志同步状态
    @Volatile private var desktopEngineRef: WeakReference<Any>? = null
    @Volatile private var flagsApplied = false
    @Volatile private var appliedEngineHash = 0

    // 缓存 WallpaperService$Engine 反射成员
    private var fieldPendingX: Field? = null
    private var fieldPendingY: Field? = null
    private var fieldPendingXStep: Field? = null
    private var fieldPendingYStep: Field? = null
    private var methodSetTouchEnabled: Method? = null
    private var methodSetOffsetNotif: Method? = null
    private var methodIsPreview: Method? = null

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
        resolveEngineReflection(engineCls)

        var count = 0
        val hookedNames = ArrayList<String>(8)

        // 1. 优先 Hook 框架统一调度入口：doOffsetsChanged(boolean)
        if (fieldPendingX != null && fieldPendingY != null &&
            fieldPendingXStep != null && fieldPendingYStep != null
        ) {
            runCatching {
                val m = engineCls.getDeclaredMethod("doOffsetsChanged", Boolean::class.javaPrimitiveType)
                m.isAccessible = true
                module.hook(m).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val engine = chain.getThisObject()
                        if (isDesktopEngine(engine)) {
                            captureAndSyncEngine(engine)
                            if (!writeBlocked && isBridgeEnabled()) {
                                readPendingOffsets(engine)
                            }
                        }
                        return chain.proceed()
                    }
                })
                count++
                hookedNames.add("doOffsetsChanged")
            }.onFailure {
                HookRuntime.log("$TAG 挂 doOffsetsChanged 失败：${it.javaClass.simpleName}: ${it.message}")
            }
        }

        // 2. 优先 Hook 框架统一触摸入口：dispatchPointer(MotionEvent)
        // 注意：AOSP dispatchPointer 末尾会 recycle(event)，因此必须在 proceed 前提取坐标
        runCatching {
            val m = engineCls.getDeclaredMethod("dispatchPointer", MotionEvent::class.java)
            m.isAccessible = true
            module.hook(m).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val engine = chain.getThisObject()
                    if (isDesktopEngine(engine)) {
                        captureAndSyncEngine(engine)
                        if (!writeBlocked && isBridgeEnabled()) {
                            runCatching {
                                val ev = chain.getArgs().firstOrNull { it is MotionEvent } as? MotionEvent
                                if (ev != null) enqueueTouch(engine, ev)
                            }
                        }
                    }
                    return chain.proceed()
                }
            })
            dispatchPointerHooked = true
            count++
            hookedNames.add("dispatchPointer")
        }.onFailure {
            HookRuntime.log("$TAG 挂 dispatchPointer 失败：${it.javaClass.simpleName}: ${it.message}")
        }

        // 3. 兜底 Hook：onOffsetsChanged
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
                    val engine = chain.getThisObject()
                    if (isDesktopEngine(engine)) {
                        captureAndSyncEngine(engine)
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
                    }
                    return chain.proceed()
                }
            })
            count++
            hookedNames.add("onOffsetsChanged")
        }.onFailure {
            HookRuntime.log("$TAG 挂 onOffsetsChanged 失败：${it.javaClass.simpleName}: ${it.message}")
        }

        // 4. 兜底 Hook：onTouchEvent（仅当 dispatchPointer 未挂上时消费，避免重复入队）
        runCatching {
            val m = engineCls.getDeclaredMethod("onTouchEvent", MotionEvent::class.java)
            m.isAccessible = true
            module.hook(m).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val engine = chain.getThisObject()
                    if (!dispatchPointerHooked && isDesktopEngine(engine)) {
                        captureAndSyncEngine(engine)
                        if (!writeBlocked && isBridgeEnabled()) {
                            runCatching {
                                val ev = chain.getArgs().firstOrNull { it is MotionEvent } as? MotionEvent
                                if (ev != null) enqueueTouch(engine, ev)
                            }
                        }
                    }
                    return chain.proceed()
                }
            })
            count++
            hookedNames.add("onTouchEvent")
        }.onFailure {
            HookRuntime.log("$TAG 挂 onTouchEvent 失败：${it.javaClass.simpleName}: ${it.message}")
        }

        // 5. 生命周期采集（捕获活跃的桌面 Engine，无需重启 miwallpaper 即可动态同步开关）
        val captureHooker = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val res = chain.proceed()
                val engine = chain.getThisObject()
                if (isDesktopEngine(engine)) {
                    captureAndSyncEngine(engine)
                }
                return res
            }
        }
        hookOptional(module, engineCls, "onCreate", arrayOf(SurfaceHolder::class.java), captureHooker)
        hookOptional(module, engineCls, "onVisibilityChanged", arrayOf(Boolean::class.javaPrimitiveType!!), captureHooker)
        hookOptional(
            module,
            engineCls,
            "onSurfaceChanged",
            arrayOf(
                SurfaceHolder::class.java,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
            ),
            captureHooker,
        )

        // 6. 拦截宿主把桌面 Engine 的触摸 / 偏移通知改回 false
        val keepFlagTrueHooker = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                if (internalFlagCall.get() == true) return chain.proceed()
                val engine = chain.getThisObject()
                if (isDesktopEngine(engine)) {
                    rememberDesktopEngine(engine)
                    if (isBridgeEnabled()) {
                        val args = chain.getArgs()
                        val idx = args.indexOfFirst { it is Boolean }
                        if (idx >= 0 && args[idx] == false) {
                            val replaced = args.toMutableList()
                            replaced[idx] = true
                            return chain.proceed(replaced.toTypedArray())
                        }
                    }
                }
                return chain.proceed()
            }
        }
        hookOptional(module, engineCls, "setTouchEventsEnabled", arrayOf(Boolean::class.javaPrimitiveType!!), keepFlagTrueHooker)
        hookOptional(module, engineCls, "setOffsetNotificationsEnabled", arrayOf(Boolean::class.javaPrimitiveType!!), keepFlagTrueHooker)

        if (count > 0) {
            ensureWorker()
            HookRuntime.log("$TAG 已挂上 ${hookedNames.joinToString(", ")} + 桌面引擎触摸/偏移标志动态管理")
        }
        return count > 0
    }

    private fun resolveEngineReflection(engineCls: Class<*>) {
        fieldPendingX = findField(engineCls, "mPendingXOffset")
        fieldPendingY = findField(engineCls, "mPendingYOffset")
        fieldPendingXStep = findField(engineCls, "mPendingXOffsetStep")
        fieldPendingYStep = findField(engineCls, "mPendingYOffsetStep")
        methodSetTouchEnabled = runCatching {
            engineCls.getMethod("setTouchEventsEnabled", Boolean::class.javaPrimitiveType).apply {
                isAccessible = true
            }
        }.getOrNull()
        methodSetOffsetNotif = runCatching {
            engineCls.getMethod("setOffsetNotificationsEnabled", Boolean::class.javaPrimitiveType).apply {
                isAccessible = true
            }
        }.getOrNull()
        methodIsPreview = runCatching {
            engineCls.getMethod("isPreview").apply { isAccessible = true }
        }.getOrNull()
    }

    private fun findField(cls: Class<*>, name: String): Field? = runCatching {
        cls.getDeclaredField(name).apply { isAccessible = true }
    }.getOrNull()

    private fun hookOptional(
        module: XposedModule,
        cls: Class<*>,
        name: String,
        params: Array<Class<*>>,
        hooker: XposedInterface.Hooker,
    ) {
        runCatching {
            val m = cls.getDeclaredMethod(name, *params)
            m.isAccessible = true
            module.hook(m).intercept(hooker)
        }
    }

    private fun isDesktopEngine(engine: Any?): Boolean {
        if (engine == null) return false
        val preview = runCatching { methodIsPreview?.invoke(engine) as? Boolean }.getOrDefault(false) ?: false
        if (preview) return false
        val name = engine.javaClass.name.lowercase(Locale.US)
        if (name.contains("keyguard") ||
            name.contains("pictorial") ||
            name.contains("lockscreen") ||
            name.contains("aod")
        ) {
            return false
        }
        return true
    }

    private fun rememberDesktopEngine(engine: Any) {
        val current = desktopEngineRef?.get()
        if (current !== engine) {
            desktopEngineRef = WeakReference(engine)
        }
    }

    private fun captureAndSyncEngine(engine: Any?) {
        if (engine == null) return
        rememberDesktopEngine(engine)
        syncDesktopFlags(engine, isBridgeEnabled())
    }

    private fun syncDesktopFlags(engine: Any?, enable: Boolean) {
        if (engine == null) return
        val hash = System.identityHashCode(engine)
        if (enable && flagsApplied && appliedEngineHash == hash) return
        if (!enable && !flagsApplied) return
        mainHandler.post {
            val target = desktopEngineRef?.get() ?: engine
            val targetHash = System.identityHashCode(target)
            if (enable && flagsApplied && appliedEngineHash == targetHash) return@post
            if (!enable && !flagsApplied) return@post
            internalFlagCall.set(true)
            try {
                methodSetTouchEnabled?.invoke(target, enable)
                methodSetOffsetNotif?.invoke(target, enable)
                flagsApplied = enable
                appliedEngineHash = if (enable) targetHash else 0
                HookRuntime.log(
                    "$TAG 桌面引擎(${target.javaClass.simpleName}) 已${if (enable) "开启" else "还原"}触摸与偏移通知",
                )
            } catch (t: Throwable) {
                HookRuntime.log("$TAG 同步桌面引擎标志失败（enable=$enable）：${t.message}")
            } finally {
                internalFlagCall.set(false)
            }
        }
    }

    private fun readPendingOffsets(engine: Any?) {
        if (engine == null) return
        runCatching {
            val x = fieldPendingX?.getFloat(engine) ?: return
            val y = fieldPendingY?.getFloat(engine) ?: return
            val xStep = fieldPendingXStep?.getFloat(engine) ?: return
            val yStep = fieldPendingYStep?.getFloat(engine) ?: return
            if (x.isFinite() && y.isFinite() && xStep.isFinite() && yStep.isFinite()) {
                enqueueOffset(x, y, xStep, yStep)
            }
        }
    }

    private fun isBridgeEnabled(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - enableCacheAt < ENABLE_CACHE_MS) return enableCacheVal
        val active = HookRuntime.systemProperty(InfinityFlag.PROP_ACTIVE).trim() == "1"
        val gesture = HookRuntime.systemProperty(InfinityFlag.PROP_GESTURE).trim() != "0"
        val on = active && gesture
        enableCacheVal = on
        enableCacheAt = now
        desktopEngineRef?.get()?.let { syncDesktopFlags(it, on) }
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
                    runCatching { queueLock.wait(IDLE_FLAG_SYNC_MS) }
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
                    val sleepMs = if (waitMs > 0L) waitMs else IDLE_FLAG_SYNC_MS
                    runCatching { queueLock.wait(sleepMs) }
                }
            }

            // 空闲时也按 1s 周期检查开关变化，及时动态开启/还原桌面引擎标志
            if (desktopEngineRef?.get() != null) {
                isBridgeEnabled()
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
        setPropertySafe(InfinityFlag.PROP_OFFSET, payload, offsetOkLogged)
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
        setPropertySafe(InfinityFlag.PROP_TOUCH, payload, touchOkLogged)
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

    private fun setPropertySafe(key: String, value: String, okFlag: AtomicBoolean) {
        if (writeBlocked) return
        val method = setPropMethod ?: return
        val firstAttempt = !okFlag.get()
        runCatching {
            method.invoke(null, key, value)
            if (firstAttempt) {
                val readback = HookRuntime.systemProperty(key).trim()
                if (readback == value) {
                    if (okFlag.compareAndSet(false, true)) {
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
