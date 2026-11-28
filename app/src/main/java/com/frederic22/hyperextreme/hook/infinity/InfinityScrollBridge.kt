package com.frederic22.hyperextreme.hook.infinity

import android.app.WallpaperManager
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
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.ArrayDeque
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * 运行在 `com.miui.miwallpaper` 进程的 Infinity 桌面输入桥：
 *
 * 1. 优先 Hook `WallpaperService$Engine#doOffsetsChanged(boolean)` 与 `dispatchPointer(MotionEvent)`；
 *    若私有 `mPending*` 字段不可用，则在捕获具体桌面 Engine 后动态 Hook 其实际声明 `onOffsetsChanged` 的实现类并按方法去重；
 * 2. 优先通过 Engine 的 wallpaper flags 确认其服务于 `FLAG_SYSTEM` 且非预览态（无法确认目标或预览态时跳过）；
 * 3. 以弱键 Map 按实例独立跟踪触摸与偏移通知两项原值、宿主最新请求与接管状态，启用失败回滚、停用逐项还原所有存活实例；
 * 4. 单后台守护线程异步写 `debug.hyperextreme.infinity_offset` / `infinity_touch`，带首次回读校验、16ms 节流与末次补发。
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

    private class EngineFlagState {
        var touchManaged = false
        var touchOrig = false
        var touchHostRequested: Boolean? = null
        var offsetManaged = false
        var offsetOrig = false
        var offsetHostRequested: Boolean? = null
    }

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
    @Volatile private var doOffsetsHooked = false
    @Volatile private var cachedModule: XposedModule? = null

    // 弱键 Map 按具体 Engine 实例记录接管与还原状态
    private val enginesLock = Any()
    private val managedEngines = WeakHashMap<Any, EngineFlagState>()
    private val hookedOffsetMethods = Collections.synchronizedSet(HashSet<Method>())

    // 缓存 WallpaperService$Engine 反射成员
    private var fieldPendingX: Field? = null
    private var fieldPendingY: Field? = null
    private var fieldPendingXStep: Field? = null
    private var fieldPendingYStep: Field? = null
    private var fieldTouchEnabled: Field? = null
    private var fieldOffsetNotifEnabled: Field? = null
    private var fieldIWallpaperEngine: Field? = null
    private var methodSetTouchEnabled: Method? = null
    private var methodSetOffsetNotif: Method? = null
    private var methodIsPreview: Method? = null
    private var methodGetWallpaperFlags: Method? = null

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

    private val offsetsChangedHooker = object : XposedInterface.Hooker {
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
    }

    fun install(module: XposedModule, loader: ClassLoader): Boolean {
        cachedModule = module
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
                doOffsetsHooked = true
                count++
                hookedNames.add("doOffsetsChanged")
            }.onFailure {
                HookRuntime.log("$TAG 挂 doOffsetsChanged 失败：${it.javaClass.simpleName}: ${it.message}")
            }
        }

        // 2. 优先 Hook 框架统一触摸入口：dispatchPointer(MotionEvent)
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

        // 3. 兜底 Hook：基类 onOffsetsChanged（按方法去重，若私有字段不可用还会在捕获子类后补挂具体实现类）
        if (hookOnOffsetsChangedForClass(module, engineCls)) {
            count++
            hookedNames.add("onOffsetsChanged")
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

        // 6. 分别拦截宿主对触摸与偏移通知的修改，记录宿主最新请求以便精准还原
        hookOptional(
            module,
            engineCls,
            "setTouchEventsEnabled",
            arrayOf(Boolean::class.javaPrimitiveType!!),
            buildFlagInterceptor(isTouch = true),
        )
        hookOptional(
            module,
            engineCls,
            "setOffsetNotificationsEnabled",
            arrayOf(Boolean::class.javaPrimitiveType!!),
            buildFlagInterceptor(isTouch = false),
        )

        if (count > 0) {
            ensureWorker()
            HookRuntime.log("$TAG 已挂上 ${hookedNames.joinToString(", ")} + 桌面引擎触摸/偏移标志动态管理")
        }
        return count > 0
    }

    private fun buildFlagInterceptor(isTouch: Boolean): XposedInterface.Hooker = object : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            if (internalFlagCall.get() == true) return chain.proceed()
            val engine = chain.getThisObject()
            if (engine != null && isDesktopEngine(engine)) {
                val args = chain.getArgs()
                val idx = args.indexOfFirst { it is Boolean }
                if (idx >= 0) {
                    val requested = args[idx] as Boolean
                    val state = stateOf(engine)
                    synchronized(enginesLock) {
                        if (isTouch) state.touchHostRequested = requested else state.offsetHostRequested = requested
                    }
                    if (isBridgeEnabled() && !requested) {
                        synchronized(enginesLock) {
                            if (isTouch) {
                                if (!state.touchManaged) state.touchOrig = false
                                state.touchManaged = true
                            } else {
                                if (!state.offsetManaged) state.offsetOrig = false
                                state.offsetManaged = true
                            }
                        }
                        val replaced = args.toMutableList()
                        replaced[idx] = true
                        return chain.proceed(replaced.toTypedArray())
                    }
                }
            }
            return chain.proceed()
        }
    }

    private fun hookOnOffsetsChangedForClass(module: XposedModule, startCls: Class<*>): Boolean {
        val m = findDeclaringOffsetsMethod(startCls) ?: return false
        if (!hookedOffsetMethods.add(m)) return false
        return runCatching {
            m.isAccessible = true
            module.hook(m).intercept(offsetsChangedHooker)
            true
        }.onFailure {
            hookedOffsetMethods.remove(m)
            HookRuntime.log("$TAG 挂 ${m.declaringClass.simpleName}#onOffsetsChanged 失败：${it.message}")
        }.getOrDefault(false)
    }

    private fun findDeclaringOffsetsMethod(startCls: Class<*>): Method? {
        var cur: Class<*>? = startCls
        while (cur != null && cur != Any::class.java) {
            val m = runCatching {
                cur.getDeclaredMethod(
                    "onOffsetsChanged",
                    Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
            }.getOrNull()
            if (m != null) return m
            cur = cur.superclass
        }
        return null
    }

    private fun resolveEngineReflection(engineCls: Class<*>) {
        fieldPendingX = findField(engineCls, "mPendingXOffset")
        fieldPendingY = findField(engineCls, "mPendingYOffset")
        fieldPendingXStep = findField(engineCls, "mPendingXOffsetStep")
        fieldPendingYStep = findField(engineCls, "mPendingYOffsetStep")
        fieldTouchEnabled = findField(engineCls, "mTouchEventsEnabled")
        fieldOffsetNotifEnabled = findField(engineCls, "mOffsetNotificationsEnabled")
        fieldIWallpaperEngine = findField(engineCls, "mIWallpaperEngine")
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
        methodGetWallpaperFlags = runCatching {
            engineCls.getMethod("getWallpaperFlags").apply { isAccessible = true }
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

    /**
     * 优先通过 Engine 的 wallpaper flags 判定是否服务于 `FLAG_SYSTEM`（排除仅有 `FLAG_LOCK` 与预览态）；
     * 无法确认预览态或目标壁纸归属时返回 false，避免误改非桌面 Engine。
     */
    private fun isDesktopEngine(engine: Any?): Boolean {
        if (engine == null) return false
        val previewMethod = methodIsPreview ?: return false
        val preview = runCatching { previewMethod.invoke(engine) as? Boolean }.getOrNull() ?: return false
        if (preview) return false

        val flags = readWallpaperFlags(engine)
        if (flags != null && flags != 0) {
            return (flags and WallpaperManager.FLAG_SYSTEM) != 0
        }

        // 无 wallpaper flags 时的严格名称兜底：排除锁屏/AOD 且仅匹配已知桌面引擎类
        val name = engine.javaClass.name.lowercase(Locale.US)
        if (name.contains("keyguard") ||
            name.contains("pictorial") ||
            name.contains("lockscreen") ||
            name.contains("aod")
        ) {
            return false
        }
        return name.contains("imagewallpaper") ||
            name.contains("desktop") ||
            name.contains("home") ||
            name.contains("miwallpaper")
    }

    private fun readWallpaperFlags(engine: Any): Int? {
        methodGetWallpaperFlags?.let { m ->
            val v = runCatching { m.invoke(engine) as? Int }.getOrNull()
            if (v != null && v != 0) return v
        }
        val wrapper = runCatching { fieldIWallpaperEngine?.get(engine) }.getOrNull() ?: return null
        return runCatching {
            val f = wrapper.javaClass.getDeclaredField("mWhich").apply { isAccessible = true }
            f.getInt(wrapper)
        }.getOrNull()
    }

    private fun stateOf(engine: Any): EngineFlagState = synchronized(enginesLock) {
        managedEngines.getOrPut(engine) { EngineFlagState() }
    }

    private fun captureAndSyncEngine(engine: Any?) {
        if (engine == null) return
        stateOf(engine)
        // 若私有 mPending* 字段不可用（doOffsetsChanged 未挂上），则对实际子类声明的 onOffsetsChanged 补挂并去重
        if (!doOffsetsHooked) {
            cachedModule?.let { mod ->
                if (hookOnOffsetsChangedForClass(mod, engine.javaClass)) {
                    HookRuntime.log("$TAG 补挂实现类 ${engine.javaClass.simpleName}#onOffsetsChanged")
                }
            }
        }
        syncDesktopFlagsFor(engine, isBridgeEnabled())
    }

    private fun syncAllDesktopFlags(enable: Boolean) {
        val snapshot = synchronized(enginesLock) { managedEngines.keys.toList() }
        for (engine in snapshot) {
            syncDesktopFlagsFor(engine, enable)
        }
    }

    private fun syncDesktopFlagsFor(target: Any, enable: Boolean) {
        val state = stateOf(target)
        val needWork = synchronized(enginesLock) {
            if (enable) {
                !state.touchManaged || !state.offsetManaged
            } else {
                state.touchManaged || state.offsetManaged
            }
        }
        if (!needWork) return

        mainHandler.post {
            if (enable) {
                enableFlagsOnMain(target, state)
            } else {
                restoreFlagsOnMain(target, state)
            }
        }
    }

    private fun enableFlagsOnMain(target: Any, state: EngineFlagState) {
        if (!isBridgeEnabled()) return
        val needTouch: Boolean
        val needOffset: Boolean
        synchronized(enginesLock) {
            needTouch = !state.touchManaged
            needOffset = !state.offsetManaged
        }
        if (!needTouch && !needOffset) return

        var touchChangedHere = false
        var touchOrigBefore = false
        internalFlagCall.set(true)
        try {
            if (needTouch) {
                val orig = readBoolField(fieldTouchEnabled, target) ?: false
                val m = methodSetTouchEnabled
                if (m != null) {
                    m.invoke(target, true)
                    touchOrigBefore = orig
                    touchChangedHere = true
                    synchronized(enginesLock) {
                        state.touchOrig = orig
                        state.touchManaged = true
                    }
                }
            }
            if (needOffset) {
                val orig = readBoolField(fieldOffsetNotifEnabled, target) ?: false
                val m = methodSetOffsetNotif
                if (m != null) {
                    m.invoke(target, true)
                    synchronized(enginesLock) {
                        state.offsetOrig = orig
                        state.offsetManaged = true
                    }
                }
            }
            HookRuntime.log("$TAG 桌面引擎(${target.javaClass.simpleName}) 已开启触摸与偏移通知")
        } catch (t: Throwable) {
            // 第二项失败时回滚本次刚修改的第一项
            if (touchChangedHere) {
                val rollbackVal = synchronized(enginesLock) {
                    state.touchHostRequested ?: touchOrigBefore
                }
                if (!rollbackVal) {
                    runCatching { methodSetTouchEnabled?.invoke(target, false) }
                }
                synchronized(enginesLock) {
                    state.touchManaged = false
                }
            }
            HookRuntime.log("$TAG 开启桌面引擎标志失败（已回滚）：${t.message}")
        } finally {
            internalFlagCall.set(false)
        }
    }

    private fun restoreFlagsOnMain(target: Any, state: EngineFlagState) {
        if (isBridgeEnabled()) return
        val doTouch: Boolean
        val touchRestoreTo: Boolean
        val doOffset: Boolean
        val offsetRestoreTo: Boolean
        synchronized(enginesLock) {
            doTouch = state.touchManaged
            touchRestoreTo = state.touchHostRequested ?: state.touchOrig
            doOffset = state.offsetManaged
            offsetRestoreTo = state.offsetHostRequested ?: state.offsetOrig
        }
        if (!doTouch && !doOffset) return

        internalFlagCall.set(true)
        try {
            var restoredAny = false
            if (doTouch) {
                runCatching {
                    if (!touchRestoreTo) {
                        methodSetTouchEnabled?.invoke(target, false)
                    }
                    synchronized(enginesLock) {
                        state.touchManaged = false
                        state.touchHostRequested = null
                    }
                    restoredAny = true
                }.onFailure {
                    HookRuntime.log("$TAG 还原触摸标志失败：${it.message}")
                }
            }
            if (doOffset) {
                runCatching {
                    if (!offsetRestoreTo) {
                        methodSetOffsetNotif?.invoke(target, false)
                    }
                    synchronized(enginesLock) {
                        state.offsetManaged = false
                        state.offsetHostRequested = null
                    }
                    restoredAny = true
                }.onFailure {
                    HookRuntime.log("$TAG 还原偏移通知标志失败：${it.message}")
                }
            }
            if (restoredAny) {
                HookRuntime.log(
                    "$TAG 桌面引擎(${target.javaClass.simpleName}) 已还原标志（touch=$touchRestoreTo offset=$offsetRestoreTo）",
                )
            }
        } finally {
            internalFlagCall.set(false)
        }
    }

    private fun readBoolField(field: Field?, target: Any): Boolean? = runCatching {
        field?.getBoolean(target)
    }.getOrNull()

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
        syncAllDesktopFlags(on)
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

            // 空闲时按 1s 周期检查开关变化，及时动态开启/还原所有存活桌面引擎标志
            val hasTracked = synchronized(enginesLock) { managedEngines.isNotEmpty() }
            if (hasTracked) {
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
