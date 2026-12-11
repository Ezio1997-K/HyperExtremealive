package com.frederic22.hyperextreme.hook.alivedynamic

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.AssetManager
import android.content.res.Resources
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.view.Choreographer
import android.view.Surface
import com.frederic22.hyperextreme.BuildConfig
import com.frederic22.hyperextreme.data.AliveDynamicFlag
import com.frederic22.hyperextreme.data.AliveDynamicStyleSpec
import com.frederic22.hyperextreme.hook.Coexist
import com.frederic22.hyperextreme.hook.ForegroundGate
import com.frederic22.hyperextreme.hook.HookRuntime
import com.frederic22.hyperextreme.hook.KeyguardContentGate
import com.frederic22.hyperextreme.hook.SpatialForegroundHider
import com.frederic22.hyperextreme.hook.infinity.InfinityAodExposure
import kotlin.math.abs
import kotlin.math.min

/**
 * Alive 动态壁纸独立 SystemUI GLES30 / MediaCodec 渲染器（阶段 1B-1 MVP：4 / 201 / 401）。
 *
 * 与阶段 1A 的 [com.frederic22.hyperextreme.hook.AliveRenderer] 及阶段 1C 的
 * [com.frederic22.hyperextreme.hook.infinity.InfinityRenderer] **完全隔离**
 * （独立 GL 线程、独立 EGL3 上下文、独立 `he-adyn-lock` / `he-adyn-desk` SurfaceControl），
 * 同时完整复用阶段 1C 验证通过的稳定性基线：
 * 1. `@Volatile handler` + 可取消 `postDelayed` 重试挂载（绝不在 GL 线程 `Thread.sleep`）；
 * 2. 创建 `Surface` 后立即登记 `Mount`，异常时无原生句柄泄漏；
 * 3. 转场双层同画 + 800ms 解锁锁存防过期 `KEYGUARD` 回弹 + `change()` 后立即 `advance()` 锚定起点；
 * 4. 严格管理视频硬解 `MediaCodec` 可见态：灭屏/AOD、MC 让路、切换/停用立即 `stop/release`；
 * 5. `Coexist` 150ms 平滑淡出/淡入锁屏份 + `effectiveAlpha` 门控 + 独立 AOD 曝光后处理。
 */
internal object AliveDynamicRenderer {

    private const val TAG = "ALIVE_DYN"
    private const val MODULE_PACKAGE = BuildConfig.APPLICATION_ID
    private const val REMOUNT_DEBOUNCE_MS = 500L
    private const val MOUNT_RETRY_DELAY_MS = 250L
    private const val MAX_MOUNT_RETRIES = 24
    private val BBQ_RECOVERY_RETRY_DELAYS_MS = longArrayOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 15_000L)
    private const val MAX_GYRO_UNREG_RETRIES = 5
    private const val GYRO_UNREG_RETRY_MS = 200L
    private const val UNLOCK_LATCH_MS = 800L
    private const val MUSIC_FADE_MS = 150L
    private const val AOD_BOOST_DELAY_MS = 550L
    private const val AOD_RAMP_MS = 650L

    private class Mount(
        val locked: Boolean,
        val sc: android.view.SurfaceControl,
        val surface: Surface,
        var eglSurface: EGLSurface? = null,
    )

    private var thread: HandlerThread? = null
    @Volatile private var handler: Handler? = null
    private var choreographer: Choreographer? = null

    @Volatile private var runningVariant = 0
    @Volatile private var mountAttached = false
    @Volatile private var musicYielded = false
    @Volatile private var aodActive = false
    @Volatile private var aodBrightnessConfig = 0f
    private var fgPaused = false
    private var fgListener: ((Int) -> Unit)? = null

    private var appCtx: Context? = null
    private var screenW = 0
    private var screenH = 0

    private val mounts = ArrayList<Mount>(2)
    private var sharedLeash = false
    private var attachedLeashSig: String? = null
    private var lastRemountAt = 0L
    private var mountGeneration = 0
    private var mountRetryTask: Runnable? = null
    private var bbqRecoveryRetryTask: Runnable? = null
    private var bbqRecoveryRetryAttempt = 0
    private var bbqParentSeenValid = false

    private var display: EGLDisplay? = null
    private var context: EGLContext? = null
    private var eglConfig: EGLConfig? = null

    private var scene: AliveDynamicScene? = null
    private val aodExposure = InfinityAodExposure()

    /** 当前场景态：0 = AOD，1 = 锁屏，2 = 桌面。 */
    private var sceneMode = 1
    private var unlockLatchUntil = 0L
    private var enteredAodAtMs = 0L
    private var darkMode = false
    private var keepLockMode = false
    private var continuousMode = true

    private var currentLockAlpha = 1f
    private var currentDeskAlpha = 1f
    private var musicFadeTick: Runnable? = null
    private var musicFadeTargetLock: Float? = null

    private var dirty = true
    private var framePosted = false
    private var swapCount = 0
    private var swapErr = 0

    private var screenReceiver: BroadcastReceiver? = null
    private var musicListenerInstalled = false
    private var sensorManager: SensorManager? = null
    private var gyroActive = false
    private var gyroIdleSuppressed = false
    private var gyroUnregRetryTask: Runnable? = null
    private var gyroUnregAttempts = 0
    private val gyroListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (!gyroActive || runningVariant <= 0) return
            if (event.sensor.type == Sensor.TYPE_GYROSCOPE) {
                val s = scene ?: return
                s.onGyroscope(event.values[0], event.values[1], event.values[2], event.timestamp)
                if (shouldKeepDrawing()) scheduleFrame()
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    fun isRunning(): Boolean = runningVariant > 0

    fun isMountAttached(): Boolean = mountAttached

    fun isMusicYielded(): Boolean = musicYielded

    /** 仅当 Alive 动态壁纸正在运行且开启自定义息屏亮度时返回 true，供 SystemUI AOD 遮罩钩子门控。 */
    fun hasCustomAodBrightness(): Boolean = runningVariant > 0 && aodBrightnessConfig > 0.01f

    fun start(
        ctx: Context,
        variant: Int,
        dark: Boolean,
        keepLock: Boolean,
        continuous: Boolean,
        aodBrightness: Float = 0f,
    ) {
        if (!AliveDynamicStyleSpec.supports(variant)) {
            HookRuntime.log("$TAG 不支持的动态样式编号：$variant")
            return
        }
        val h = ensureHandler()
        h.post {
            if (runningVariant == variant && dark == darkMode && keepLock == keepLockMode && scene != null) {
                applyLiveOptionsInternal(continuous, aodBrightness)
                return@post
            }
            if (runningVariant > 0 || scene != null || display != null || mounts.isNotEmpty()) {
                stopInternal("切换或重建 $runningVariant → $variant")
            }
            runCatching {
                startInternal(ctx, variant, dark, keepLock, continuous, aodBrightness)
            }.onFailure {
                HookRuntime.log("$TAG 启动失败（variant=$variant）：${it.javaClass.simpleName}: ${it.message}")
                stopInternal("启动失败")
            }
        }
    }

    fun applyLiveOptions(continuous: Boolean, aodBrightness: Float = 0f) {
        handler?.post {
            if (runningVariant <= 0) return@post
            applyLiveOptionsInternal(continuous, aodBrightness)
        }
    }

    fun stop() {
        handler?.post { stopInternal("外部关闭") }
    }

    @Synchronized
    private fun ensureHandler(): Handler {
        handler?.let { return it }
        val t = HandlerThread("he-adyn-gl").apply { start() }
        thread = t
        return Handler(t.looper).also { handler = it }
    }

    private fun startInternal(
        ctx: Context,
        variant: Int,
        dark: Boolean,
        keepLock: Boolean,
        continuous: Boolean,
        aodBrightness: Float,
    ) {
        val t0 = SystemClock.elapsedRealtime()
        appCtx = ctx.applicationContext ?: ctx
        choreographer = runCatching { Choreographer.getInstance() }.getOrNull()

        val dm = Resources.getSystem().displayMetrics
        screenW = dm.widthPixels.coerceAtLeast(1)
        screenH = dm.heightPixels.coerceAtLeast(1)

        darkMode = dark
        keepLockMode = keepLock
        continuousMode = continuous
        aodBrightnessConfig = if (aodBrightness > 0.01f) aodBrightness else 0f
        mountAttached = false
        cancelBbqRecoveryRetry()
        attachedLeashSig = null
        bbqParentSeenValid = false
        aodActive = false
        musicYielded = false
        fgPaused = ForegroundGate.zone == ForegroundGate.APP
        gyroIdleSuppressed = false
        cancelMusicFade()
        currentLockAlpha = 1f
        currentDeskAlpha = 1f
        unlockLatchUntil = 0L
        enteredAodAtMs = 0L
        swapCount = 0
        swapErr = 0

        val assets = openModuleAssets(appCtx!!)
            ?: error("无法加载模块 APK assets（$MODULE_PACKAGE）")

        initEgl()

        for (locked in booleanArrayOf(true, false)) {
            val name = if (locked) "he-adyn-lock" else "he-adyn-desk"
            val sc = android.view.SurfaceControl.Builder()
                .setName(name)
                .setBufferSize(screenW, screenH)
                .build()
            val surface = try {
                Surface(sc)
            } catch (t: Throwable) {
                removeSurfaceControl(sc)
                throw t
            }
            val mount = Mount(locked, sc, surface, null)
            mounts.add(mount)
            val es = EGL14.eglCreateWindowSurface(
                display, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0,
            )
            check(es != null && es != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface 失败（$name）" }
            mount.eglSurface = es
        }
        check(EGL14.eglMakeCurrent(display, mounts[0].eglSurface, mounts[0].eglSurface, context)) {
            "eglMakeCurrent 失败"
        }

        val desktop = readShowingDesktop(appCtx!!)
        sceneMode = if (desktop) 2 else 1
        val glHandler = handler!!
        val created = AliveDynamicScene.create(
            assets = assets,
            variant = variant,
            dark = darkMode,
            keepLock = keepLockMode,
            continuous = continuousMode,
            width = screenW,
            height = screenH,
            initialScene = sceneMode,
            glHandler = glHandler,
            invalidate = {
                dirty = true
                scheduleFrame()
            },
            onGyroIdle = {
                if (runningVariant > 0) {
                    gyroIdleSuppressed = true
                    syncGyroSensor(false)
                    if (shouldKeepDrawing()) scheduleFrame()
                }
            },
        )
        created.advance(System.nanoTime(), continuousMode)
        scene = created
        runningVariant = variant

        // 首帧先画（视频场景会自动画 PNG 缩略图，零黑屏）
        drawMounts(both = true)

        watchScreen(appCtx!!)
        hookForegroundGate()
        if (!musicListenerInstalled) {
            musicListenerInstalled = true
            Coexist.addListener { handler?.post { onMusicChanged() } }
        }

        attachOrScheduleRetry(initial = true, startedAt = t0)
    }

    private fun onAttachedReady(startedAt: Long?) {
        if (runningVariant <= 0) return
        val coverActive = Coexist.musicCoverOn || (sceneMode != 2 && Coexist.isCoverActiveRaw())
        if (coverActive) {
            musicYielded = true
            currentLockAlpha = 0f
            currentDeskAlpha = 1f
            applyAlphaBoth(0f, 1f)
            HookRuntime.log("$TAG 挂载完成时 MC 封面已在锁屏上 ⇒ 锁屏份让路（0 / 1）")
        } else {
            applyInitialAlpha()
        }
        syncSceneVisibility()
        AliveDynamicFlag.pushRendering(true)
        runCatching { SpatialForegroundHider.refresh() }
        dirty = false
        if (!(musicYielded && sceneMode != 2)) {
            drawMounts(both = !hasDedicatedDeskMount() || !musicYielded)
            if (shouldKeepDrawing()) scheduleFrame()
        }

        if (startedAt != null) {
            HookRuntime.log(
                "$TAG 渲染器已启动：variant=$runningVariant scene=$sceneMode dark=$darkMode " +
                    "keepLock=$keepLockMode continuous=$continuousMode aodBright=${"%.2f".format(aodBrightnessConfig)} " +
                    "${screenW}×${screenH} mounts=${mounts.size} shared=$sharedLeash " +
                    "(${SystemClock.elapsedRealtime() - startedAt}ms)",
            )
        }
    }

    private fun initEgl() {
        val d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(d != null && d != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay 失败" }
        val ver = IntArray(2)
        check(EGL14.eglInitialize(d, ver, 0, ver, 1)) { "eglInitialize 失败" }
        display = d

        val cfg3 = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_DEPTH_SIZE, 16,
            EGL14.EGL_NONE,
        )
        val cfg2 = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_DEPTH_SIZE, 16,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        val chosen = (EGL14.eglChooseConfig(d, cfg3, 0, configs, 0, 1, num, 0) && num[0] > 0) ||
            (EGL14.eglChooseConfig(d, cfg2, 0, configs, 0, 1, num, 0) && num[0] > 0)
        check(chosen && configs[0] != null) { "eglChooseConfig (ES3+Depth) 失败" }
        eglConfig = configs[0]

        val ctx = EGL14.eglCreateContext(
            d, eglConfig, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0,
        )
        check(ctx != null && ctx != EGL14.EGL_NO_CONTEXT) { "eglCreateContext (ES3) 失败" }
        context = ctx
    }

    private fun applyLiveOptionsInternal(continuous: Boolean, aodBrightness: Float) {
        val nextBright = if (aodBrightness > 0.01f) aodBrightness else 0f
        val changed = continuous != continuousMode || abs(nextBright - aodBrightnessConfig) > 0.005f
        continuousMode = continuous
        aodBrightnessConfig = nextBright
        scene?.setContinuous(continuous)
        if (sceneMode == 0 && nextBright > 0.01f && enteredAodAtMs == 0L) {
            enteredAodAtMs = SystemClock.elapsedRealtime() - AOD_BOOST_DELAY_MS - AOD_RAMP_MS
        }
        if (changed) {
            dirty = true
            drawMounts(both = true)
            scheduleFrame()
            HookRuntime.log("$TAG 实时更新参数：continuous=$continuous aodBright=${"%.2f".format(nextBright)}")
        }
    }

    /** 统一驱动视频硬解器与 3D 立体陀螺仪可见态：灭屏/AOD/MC 让路/前台切入应用/静止到期立即停用释放，唤醒/交互恢复。 */
    private fun syncSceneVisibility(clearGyroIdle: Boolean = false) {
        if (clearGyroIdle) gyroIdleSuppressed = false
        // 切到前台 App（桌面场景）时：只「冻结」画面（停帧推进 / 停陀螺仪），
        // 但绝不再 setVisible(false)——否则底层系统原壁纸会露出来：
        //   ① 打开 App 的过渡过程中看到原图；② 最近任务模糊采样取到原图。
        val fgAppFrozen = fgPaused && sceneMode == 2 && !aodActive
        val visible = runningVariant > 0 &&
            screenOn() &&
            !aodActive &&
            sceneMode != 0 &&
            !(musicYielded && sceneMode != 2)
        scene?.setVisible(visible)
        syncGyroSensor(visible && !fgAppFrozen && !gyroIdleSuppressed && scene?.needsGyroscope() == true)
    }

    /**
     * 隐藏 / 恢复底层系统原壁纸（桌面那一份）。
     *
     * 见 [MiuiBbqSurfaceBridge.setWallpaperAlpha]。Alive 挂成壁纸浮层后把原壁纸显隐掉，
     * 使「最近任务模糊」与「打开 App 过渡」都不再取到原图。失败只记日志、按原样回退。
     */
    private fun setOriginalWallpaperHidden(hidden: Boolean) {
        val ctx = appCtx ?: return
        val ok = runCatching {
            MiuiBbqSurfaceBridge.setWallpaperAlpha(
                ctx,
                MiuiBbqSurfaceBridge.DESKTOP_WHICH,
                if (hidden) 0f else 1f,
            )
        }.getOrDefault(false)
        HookRuntime.log("$TAG 原壁纸(桌面)${if (hidden) "隐藏" else "恢复"} ok=$ok")
    }

    private fun hookForegroundGate() {
        if (fgListener != null) return
        val listener: (Int) -> Unit = { _ ->
            handler?.post { onForegroundZone(ForegroundGate.zone) }
        }
        fgListener = listener
        ForegroundGate.addListener(listener)
        // 注册后立刻按最新分区在 GL Handler 上对账一次，避免启动与注册窗口漏掉切态
        handler?.post { onForegroundZone(ForegroundGate.zone) }
    }

    private fun unhookForegroundGate() {
        val listener = fgListener ?: return
        fgListener = null
        ForegroundGate.removeListener(listener)
    }

    private fun onForegroundZone(zone: Int) {
        if (runningVariant <= 0) return
        val wantPause = zone == ForegroundGate.APP
        if (wantPause == fgPaused) return
        fgPaused = wantPause
        if (wantPause) {
            syncSceneVisibility()
            if (sceneMode == 2 && !aodActive) {
                framePosted = false
                choreographer?.removeFrameCallback(frameCallback)
            }
            HookRuntime.log("$TAG 前台切入应用 → 暂停渲染/视频硬解/陀螺仪")
        } else {
            HookRuntime.log("$TAG 前台回到桌面/锁屏（zone=$zone）→ 恢复渲染")
            dirty = true
            syncSceneVisibility(clearGyroIdle = true)
            if (shouldKeepDrawing() || dirty) scheduleFrame()
        }
    }

    private fun syncGyroSensor(enable: Boolean) {
        cancelGyroUnregRetry()
        val ctx = appCtx
        val mgr = sensorManager ?: (ctx?.getSystemService(Context.SENSOR_SERVICE) as? SensorManager)?.also {
            sensorManager = it
        }
        if (enable) {
            if (gyroActive) return
            val gyro = mgr?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return
            val h = handler ?: return
            runCatching {
                if (mgr.registerListener(gyroListener, gyro, SensorManager.SENSOR_DELAY_UI, h)) {
                    gyroActive = true
                    gyroUnregAttempts = 0
                }
            }.onFailure {
                HookRuntime.log("$TAG 注册陀螺仪失败：${it.message}")
            }
        } else {
            scene?.onGyroscopePause()
            if (!gyroActive) return
            if (mgr == null) {
                gyroActive = false
                gyroUnregAttempts = 0
                return
            }
            runCatching {
                mgr.unregisterListener(gyroListener)
            }.onSuccess {
                gyroActive = false
                gyroUnregAttempts = 0
            }.onFailure { err ->
                gyroUnregAttempts++
                HookRuntime.log(
                    "$TAG 注销陀螺仪失败（第 $gyroUnregAttempts/$MAX_GYRO_UNREG_RETRIES 次）：${err.message}",
                )
                if (gyroUnregAttempts < MAX_GYRO_UNREG_RETRIES) {
                    val h = handler ?: return
                    val task = Runnable {
                        gyroUnregRetryTask = null
                        syncGyroSensor(false)
                    }
                    gyroUnregRetryTask = task
                    h.postDelayed(task, GYRO_UNREG_RETRY_MS)
                }
            }
        }
    }

    private fun cancelGyroUnregRetry() {
        gyroUnregRetryTask?.let { handler?.removeCallbacks(it) }
        gyroUnregRetryTask = null
    }

    // ───────────────────────────── 三态回调 ─────────────────────────────

    fun onScrimState(state: String) {
        handler?.post {
            if (runningVariant <= 0) return@post
            when {
                state.contains("AOD") || state.contains("PULSING") -> {
                    if (!aodActive || sceneMode != 0) {
                        enterAodInternal("scrim=$state")
                    }
                }
                state.contains("UNLOCKED") -> {
                    // 先立即出桌面帧覆盖底层默认壁纸，再做 leash 新鲜度校验
                    transitionTo(2, animate = true, reason = "scrim=$state")
                    checkLeashFresh("解锁")
                }
                state.contains("KEYGUARD") -> {
                    if (!screenOn()) return@post
                    if (sceneMode == 2 && SystemClock.elapsedRealtime() < unlockLatchUntil) {
                        return@post
                    }
                    val lockNow = KeyguardContentGate.state == KeyguardContentGate.STATE_KEYGUARD ||
                        KeyguardContentGate.state == KeyguardContentGate.STATE_SHADE_LOCKED
                    if (lockNow && (aodActive || sceneMode != 1)) {
                        aodActive = false
                        transitionTo(1, animate = true, reason = "scrim=$state")
                    }
                }
            }
        }
    }

    fun onEnterAod(black: Float) {
        handler?.post {
            if (runningVariant <= 0) return@post
            if (!aodActive || sceneMode != 0) {
                enterAodInternal("doWallpaperBlackAnim(${"%.2f".format(black)})")
            }
        }
    }

    fun onExitAod() {
        handler?.post {
            if (runningVariant <= 0) return@post
            val yielding = musicYielded || Coexist.musicCoverOn || Coexist.isCoverActiveRaw()
            if (yielding) {
                aodActive = false
                val desktopNow = sceneMode == 2 || (appCtx?.let { readShowingDesktop(it) } == true)
                if (desktopNow) {
                    transitionTo(2, animate = false, reason = "onExitAod·音乐指纹直解")
                } else if (sceneMode == 0) {
                    transitionTo(1, animate = false, reason = "onExitAod·音乐让路")
                }
                return@post
            }
            checkLeashFresh("出AOD")
            aodActive = false
            if (sceneMode == 0) {
                transitionTo(1, animate = true, reason = "onExitAod")
            } else {
                syncSceneVisibility()
            }
        }
    }

    fun fadeOutOnUnlock() {
        handler?.post {
            if (runningVariant <= 0) return@post
            aodActive = false
            if (sceneMode != 2) {
                transitionTo(2, animate = true, reason = "fadeOutOnUnlock")
            } else {
                unlockLatchUntil = SystemClock.elapsedRealtime() + UNLOCK_LATCH_MS
            }
        }
    }

    fun resetAlpha() {
        handler?.post {
            if (runningVariant <= 0) return@post
            val yielding = musicYielded || Coexist.musicCoverOn || Coexist.isCoverActiveRaw()
            if (yielding) {
                cancelMusicFade()
                musicYielded = true
                currentLockAlpha = 0f
                applyAlphaBoth(0f, 1f)
            } else {
                applyAlphaBoth(1f, 1f)
            }
            if (screenOn() && !aodActive && sceneMode == 0) {
                transitionTo(1, animate = true, reason = "resetAlpha")
            } else {
                syncSceneVisibility()
            }
        }
    }

    fun fadeOutAndStop() {
        handler?.post { enterMusicYieldInternal() }
    }

    fun resumeFromMusic() {
        handler?.post { exitMusicYieldInternal() }
    }

    private fun onMusicChanged() {
        if (runningVariant <= 0) return
        if (Coexist.musicCoverOn) {
            enterMusicYieldInternal()
        } else {
            exitMusicYieldInternal()
        }
    }

    private fun enterMusicYieldInternal() {
        if (runningVariant <= 0) return
        if (musicYielded &&
            (musicFadeTargetLock == 0f || (musicFadeTick == null && currentLockAlpha <= 0.001f))
        ) {
            return
        }
        cancelMusicFade()
        musicYielded = true
        HookRuntime.log("$TAG MC 全屏封面 → ${MUSIC_FADE_MS}ms 淡掉锁屏份（桌面份保留 1.0）")
        syncSceneVisibility()
        fadeBothTo(0f, 1f)
    }

    private fun exitMusicYieldInternal() {
        if (runningVariant <= 0) return
        val unlockingToDesktop = sceneMode == 2 ||
            Coexist.isCoverActiveRaw() ||
            (appCtx?.let { readShowingDesktop(it) } == true)
        if (unlockingToDesktop) {
            if (sceneMode != 2) {
                // 音乐 AOD 指纹直解时 Coexist 可能早于 scrim=UNLOCKED 到达：直接贴齐桌面稳态，绝不淡回锁屏份
                transitionTo(2, animate = false, reason = "MC封面撤下·指纹直解")
                return
            }
            val hadYield = musicYielded || musicFadeTick != null
            cancelMusicFade()
            musicYielded = false
            syncSceneVisibility()
            if (hasDedicatedDeskMount()) {
                applyAlphaBoth(currentLockAlpha, 1f)
                if (dirty) {
                    drawMounts(both = false)
                    dirty = false
                }
            } else {
                applyAlphaBoth(1f, 1f)
                drawMounts(both = true)
                dirty = false
            }
            if (hadYield) {
                runCatching { SpatialForegroundHider.refresh() }
                HookRuntime.log("$TAG MC 封面已撤（已在桌面态，桌面份保持 1.0）")
            }
            if (shouldKeepDrawing()) scheduleFrame()
            return
        }
        if (!musicYielded &&
            (musicFadeTargetLock == 1f || (musicFadeTick == null && currentLockAlpha >= 0.999f))
        ) {
            return
        }
        cancelMusicFade()
        musicYielded = false
        HookRuntime.log("$TAG MC 封面已撤 → 锁屏份 ${MUSIC_FADE_MS}ms 淡回 1.0（scene=$sceneMode）")
        syncSceneVisibility()
        dirty = true
        drawMounts(both = !hasDedicatedDeskMount())
        runCatching { SpatialForegroundHider.refresh() }
        fadeBothTo(1f, 1f)
        scheduleFrame()
    }

    private fun cancelMusicFade() {
        musicFadeTick?.let { handler?.removeCallbacks(it) }
        musicFadeTick = null
        musicFadeTargetLock = null
    }

    private fun fadeBothTo(lockTo: Float, deskTo: Float, then: (() -> Unit)? = null) {
        cancelMusicFade()
        val lockFrom = currentLockAlpha
        val deskFrom = currentDeskAlpha
        if (abs(lockFrom - lockTo) < 0.001f && abs(deskFrom - deskTo) < 0.001f) {
            then?.invoke()
            return
        }
        musicFadeTargetLock = lockTo
        val t0 = SystemClock.elapsedRealtime()
        val r = object : Runnable {
            override fun run() {
                if (runningVariant <= 0) {
                    musicFadeTick = null
                    musicFadeTargetLock = null
                    return
                }
                val p = ((SystemClock.elapsedRealtime() - t0).toFloat() / MUSIC_FADE_MS).coerceIn(0f, 1f)
                applyAlphaBoth(
                    lockFrom + (lockTo - lockFrom) * p,
                    deskFrom + (deskTo - deskFrom) * p,
                )
                if (p < 1f) {
                    handler?.postDelayed(this, 16L)
                } else {
                    musicFadeTick = null
                    musicFadeTargetLock = null
                    then?.invoke()
                }
            }
        }
        musicFadeTick = r
        handler?.post(r)
    }

    private fun enterAodInternal(reason: String) {
        aodActive = true
        fgPaused = false
        sceneMode = 0
        unlockLatchUntil = 0L
        enteredAodAtMs = SystemClock.elapsedRealtime()
        val yielding = musicYielded || Coexist.musicCoverOn || Coexist.isCoverActiveRaw()
        if (yielding) {
            // 音乐锁屏让路期间按电源键息屏：严禁抬起锁屏份或绘制息屏动画帧，同时保留桌面层既有桌面帧不覆写
            cancelMusicFade()
            musicYielded = true
            syncSceneVisibility()
            scene?.let { s ->
                s.change(0, animate = false)
                s.advance(System.nanoTime(), continuous = false)
            }
            currentLockAlpha = 0f
            applyAlphaBoth(0f, 1f)
            dirty = false
            HookRuntime.log("$TAG 音乐锁屏让路中静默进入 AOD（$reason，lockAlpha=0，保留桌面帧）")
            return
        }
        val skipIntro = com.frederic22.hyperextreme.hook.screenoff.ScreenOffBridge.shouldSkipDynamicAodIntro()
        syncSceneVisibility()
        scene?.let { s ->
            s.change(0, animate = !skipIntro)
            s.advance(System.nanoTime(), continuous = false)
        }
        applyAlphaBoth(1f, 1f)
        dirty = true
        drawMounts(both = true)
        scheduleFrame()
        HookRuntime.log("$TAG 进入 AOD（$reason${if (skipIntro) "，跳过入场直达稳态" else ""}）")
    }

    private fun transitionTo(next: Int, animate: Boolean, reason: String) {
        if (next == 0) {
            enterAodInternal(reason)
            return
        }
        aodActive = false
        if (next == 1) fgPaused = false
        enteredAodAtMs = 0L
        val changed = next != sceneMode
        sceneMode = next
        unlockLatchUntil = if (next == 2) SystemClock.elapsedRealtime() + UNLOCK_LATCH_MS else 0L
        if (next == 1 && (musicYielded || Coexist.musicCoverOn || Coexist.isCoverActiveRaw())) {
            cancelMusicFade()
            musicYielded = true
            syncSceneVisibility(clearGyroIdle = true)
            scene?.let { s ->
                s.change(1, animate = false)
                s.advance(System.nanoTime(), continuous = false)
            }
            currentLockAlpha = 0f
            applyAlphaBoth(0f, 1f)
            dirty = false
            if (changed) HookRuntime.log("$TAG 音乐锁屏让路中静默切态 → 1（$reason）")
            return
        }
        val fromMusicYield = next == 2 && (musicYielded || Coexist.musicCoverOn || Coexist.isCoverActiveRaw())
        if (fromMusicYield) {
            // 音乐锁屏直接解锁到桌面：立刻解除让路并贴齐桌面稳态出帧，确保系统撤锁屏前桌面层已覆盖默认壁纸
            cancelMusicFade()
            musicYielded = false
            syncSceneVisibility(clearGyroIdle = true)
            scene?.let { s ->
                s.change(2, animate = false)
                s.advance(System.nanoTime(), continuousMode)
            }
            if (hasDedicatedDeskMount()) {
                currentLockAlpha = 0f
                applyAlphaBoth(0f, 1f)
                drawMounts(both = false)
            } else {
                applyAlphaBoth(1f, 1f)
                drawMounts(both = true)
            }
            dirty = false
            runCatching { SpatialForegroundHider.refresh() }
            if (shouldKeepDrawing()) scheduleFrame()
            if (changed) HookRuntime.log("$TAG 音乐锁屏解锁直达桌面 → 2（$reason）")
            return
        }
        // 普通非音乐场景：完整保留双层同步平滑解锁过渡动画
        if (!changed) {
            syncSceneVisibility(clearGyroIdle = true)
            return
        }
        syncSceneVisibility(clearGyroIdle = true)
        scene?.let { s ->
            s.change(next, animate = animate)
            s.advance(System.nanoTime(), continuousMode)
        }
        applyAlphaBoth(1f, 1f)
        dirty = true
        drawMounts(both = true)
        scheduleFrame()
        HookRuntime.log("$TAG 切态 → $next（$reason）")
    }

    private fun computeAodExposure(): Pair<Float, Boolean> {
        val target = aodBrightnessConfig
        if (sceneMode != 0 || target <= 0.01f) return 1f to false
        val elapsed = (SystemClock.elapsedRealtime() - enteredAodAtMs).coerceAtLeast(0L)
        return if (target > 1.001f) {
            if (elapsed < AOD_BOOST_DELAY_MS) {
                1f to true
            } else {
                val t = ((elapsed - AOD_BOOST_DELAY_MS).toFloat() / AOD_RAMP_MS).coerceIn(0f, 1f)
                (1f + (target - 1f) * t) to (t < 1f)
            }
        } else {
            val t = (elapsed.toFloat() / AOD_RAMP_MS).coerceIn(0f, 1f)
            (1f + (target - 1f) * t) to (t < 1f)
        }
    }

    private fun shouldKeepDrawing(): Boolean {
        val s = scene ?: return false
        if (fgPaused && sceneMode == 2 && !aodActive) return false
        val effectiveContinuous = continuousMode && !fgPaused && sceneMode != 0 && !aodActive && screenOn()
        return s.active(effectiveContinuous) || computeAodExposure().second
    }

    // ───────────────────────────── 帧循环 ─────────────────────────────

    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        framePosted = false
        try {
            if (runningVariant <= 0) return@FrameCallback
            val s = scene ?: return@FrameCallback
            if (fgPaused && sceneMode == 2 && !aodActive) return@FrameCallback
            if (musicYielded && sceneMode != 2 && musicFadeTick == null) return@FrameCallback

            val effectiveContinuous = continuousMode && !fgPaused && sceneMode != 0 && !aodActive && screenOn()
            s.advance(frameTimeNanos, effectiveContinuous)

            val (exposure, expRamping) = computeAodExposure()
            val transitioning = s.isTransitioning()
            val active = s.active(effectiveContinuous) || expRamping
            if (dirty || active) {
                val drawBoth = sharedLeash ||
                    sceneMode != 2 ||
                    transitioning ||
                    dirty ||
                    !hasDedicatedDeskMount()
                drawMounts(both = drawBoth, aodExposureFactor = exposure)
                dirty = false
            }
            if (active) {
                scheduleFrame()
            }
        } catch (t: Throwable) {
            HookRuntime.log("$TAG 帧循环异常：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun scheduleFrame() {
        if (framePosted || runningVariant <= 0) return
        if (fgPaused && sceneMode == 2 && !aodActive) return
        val c = choreographer ?: return
        framePosted = true
        c.postFrameCallback(frameCallback)
    }

    private fun hasDedicatedDeskMount(): Boolean = !sharedLeash && mounts.any { !it.locked }

    private fun drawMounts(
        both: Boolean,
        aodExposureFactor: Float = computeAodExposure().first,
    ) {
        val d = display ?: return
        val c = context ?: return
        val s = scene ?: return
        val targets = if (musicYielded && hasDedicatedDeskMount()) {
            // 让路期间严格隔离锁屏份与桌面份：锁屏/AOD 绝不覆写桌面份，桌面态仅画桌面份
            val wantLocked = sceneMode != 2
            mounts.filter { it.locked == wantLocked }.ifEmpty { mounts }
        } else if (both || sharedLeash || mounts.size <= 1) {
            mounts
        } else {
            val wantLocked = sceneMode != 2
            mounts.filter { it.locked == wantLocked }.ifEmpty { mounts }
        }
        val applyExposure = aodExposureFactor > 0.01f && abs(aodExposureFactor - 1f) >= 0.001f
        for (mount in targets) {
            val es = mount.eglSurface ?: continue
            if (!EGL14.eglMakeCurrent(d, es, es, c)) {
                swapErr++
                continue
            }
            s.render()
            if (applyExposure) {
                aodExposure.apply(aodExposureFactor, screenW, screenH)
            }
            if (EGL14.eglSwapBuffers(d, es)) {
                swapCount++
            } else {
                swapErr++
            }
        }
    }

    // ───────────────────────────── 亮灭屏监听 ─────────────────────────────

    private fun watchScreen(ctx: Context) {
        unregisterScreen()
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                handler?.post {
                    if (runningVariant <= 0) return@post
                    when (action) {
                        Intent.ACTION_SCREEN_OFF -> {
                            cancelMountRetry()
                            unlockLatchUntil = 0L
                            if (!aodActive && sceneMode != 0) {
                                enterAodInternal("ACTION_SCREEN_OFF")
                            } else {
                                syncSceneVisibility()
                            }
                        }
                        Intent.ACTION_SCREEN_ON -> {
                            checkLeashFresh("亮屏")
                            syncSceneVisibility(clearGyroIdle = true)
                            if (shouldKeepDrawing()) scheduleFrame()
                        }
                        Intent.ACTION_USER_PRESENT -> {
                            checkLeashFresh("USER_PRESENT")
                            if (sceneMode != 2) {
                                transitionTo(2, animate = true, reason = "USER_PRESENT")
                            } else {
                                unlockLatchUntil = SystemClock.elapsedRealtime() + UNLOCK_LATCH_MS
                                syncSceneVisibility(clearGyroIdle = true)
                                if (shouldKeepDrawing()) scheduleFrame()
                            }
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            ctx.registerReceiver(rx, filter, Context.RECEIVER_EXPORTED)
            screenReceiver = rx
        }
    }

    private fun unregisterScreen() {
        val rx = screenReceiver ?: return
        screenReceiver = null
        runCatching { appCtx?.unregisterReceiver(rx) }
    }

    private fun screenOn(): Boolean = runCatching {
        val ctx = appCtx ?: return@runCatching true
        (ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
    }.getOrDefault(true)

    private fun readShowingDesktop(ctx: Context): Boolean = runCatching {
        val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
        km != null && !km.isKeyguardLocked
    }.getOrDefault(false)

    // ───────────────────────────── Leash 可取消重试挂载 ─────────────────────────────

    private fun cancelMountRetry() {
        mountGeneration++
        mountRetryTask?.let { handler?.removeCallbacks(it) }
        mountRetryTask = null
    }

    private fun cancelBbqRecoveryRetry(resetAttempts: Boolean = true) {
        bbqRecoveryRetryTask?.let { handler?.removeCallbacks(it) }
        bbqRecoveryRetryTask = null
        if (resetAttempts) bbqRecoveryRetryAttempt = 0
    }

    private fun scheduleBbqRecoveryRetry(reason: String) {
        if (runningVariant <= 0 || bbqRecoveryRetryTask != null) return
        val delay = BBQ_RECOVERY_RETRY_DELAYS_MS.getOrNull(bbqRecoveryRetryAttempt)
            ?: if (bbqParentSeenValid) 30_000L else null
        if (delay == null) {
            if (bbqRecoveryRetryAttempt == BBQ_RECOVERY_RETRY_DELAYS_MS.size) {
                HookRuntime.log("$TAG BBQ parent 在 ${BBQ_RECOVERY_RETRY_DELAYS_MS.size} 次恢复检查后仍不可用；等待下次壁纸状态变化")
            }
            return
        }
        val attempt = bbqRecoveryRetryAttempt + 1
        val task = Runnable {
            bbqRecoveryRetryTask = null
            bbqRecoveryRetryAttempt = attempt
            checkLeashFresh("BBQ 恢复重试 $attempt（$reason）")
        }
        bbqRecoveryRetryTask = task
        handler?.postDelayed(task, delay)
    }

    private fun hasMissingBbqParent(signature: String?): Boolean =
        signature?.split('|')?.any { it.contains(":bbq=-") } == true

    private fun attachOrScheduleRetry(initial: Boolean, startedAt: Long?) {
        cancelMountRetry()
        val gen = mountGeneration
        tryAttachStep(gen, attempt = 0, initial = initial, startedAt = startedAt)
    }

    private fun tryAttachStep(gen: Int, attempt: Int, initial: Boolean, startedAt: Long?) {
        if (gen != mountGeneration || runningVariant <= 0) return
        try {
            attachToLeash()
            if (attempt > 0) HookRuntime.log("$TAG 挂载重试成功（第 ${attempt + 1} 次）")
            onAttachedReady(startedAt)
        } catch (e: IllegalStateException) {
            mountAttached = false
            val nextAttempt = attempt + 1
            if (nextAttempt >= MAX_MOUNT_RETRIES) {
                HookRuntime.log("$TAG 挂载重试耗尽（$MAX_MOUNT_RETRIES 次）：${e.message}")
                if (initial) stopInternal("挂载重试耗尽")
                return
            }
            if (nextAttempt == 1 || nextAttempt % 4 == 0) {
                HookRuntime.log("$TAG 壁纸层未就绪（$nextAttempt/$MAX_MOUNT_RETRIES），250ms 后重试：${e.message}")
            }
            val h = handler ?: return
            val task = Runnable {
                mountRetryTask = null
                tryAttachStep(gen, nextAttempt, initial, startedAt)
            }
            mountRetryTask = task
            h.postDelayed(task, MOUNT_RETRY_DELAY_MS)
        } catch (t: Throwable) {
            mountAttached = false
            HookRuntime.log("$TAG 挂载异常：${t.javaClass.simpleName}: ${t.message}")
            if (initial) stopInternal("挂载异常")
        }
    }

    private fun attachToLeash() {
        val ctx = appCtx ?: error("Alive app context 不可用")
        val wmgClass = Class.forName("android.view.WindowManagerGlobal", false, javaClass.classLoader)
        val inst = wmgClass.getMethod("getInstance").invoke(null)
        val gw = wmgClass.getMethod(
            "getWallpaperByShowWhenLocked",
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        val txClass = Class.forName("android.view.SurfaceControl\$Transaction", false, javaClass.classLoader)
        val reparent = txClass.getMethod(
            "reparent", android.view.SurfaceControl::class.java, android.view.SurfaceControl::class.java,
        )
        val show = txClass.getMethod("show", android.view.SurfaceControl::class.java)
        val apply = txClass.getMethod("apply")

        fun leashOf(locked: Boolean): android.view.SurfaceControl? {
            val token = runCatching { gw.invoke(inst, 0, locked) }.getOrNull() ?: return null
            return runCatching {
                token.javaClass.getMethod("getLeash").invoke(token) as? android.view.SurfaceControl
            }.getOrNull()
        }

        fun newTransaction(): Any = txClass.getConstructor().newInstance()
        fun enqueue(tx: Any, mount: Mount, parent: android.view.SurfaceControl): Throwable? =
            runCatching {
                reparent.invoke(tx, mount.sc, parent)
                show.invoke(tx, mount.sc)
            }.exceptionOrNull()

        fun parentSignature(
            mount: Mount,
            bbqParent: android.view.SurfaceControl?,
            wallpaperParent: android.view.SurfaceControl?,
        ): String {
            val which = if (mount.locked) MiuiBbqSurfaceBridge.LOCK_WHICH else MiuiBbqSurfaceBridge.DESKTOP_WHICH
            return "$which:bbq=${bbqParent?.toString()?.substringBefore("/@") ?: "-"}" +
                ":wallpaper=${wallpaperParent?.toString()?.substringBefore("/@") ?: "-"}"
        }

        data class Planned(
            val mount: Mount,
            val wallpaperParent: android.view.SurfaceControl?,
            val signature: String,
            var viaBbq: Boolean,
        )

        val lockLeash = leashOf(true)
        val deskLeash = leashOf(false)
        val ownedParents = ArrayList<android.view.SurfaceControl>(4)
        lockLeash?.let { ownedParents.add(it) }
        if (deskLeash != null && deskLeash !== lockLeash) ownedParents.add(deskLeash)
        val bbqByWhich = HashMap<Int, android.view.SurfaceControl>(2)
        try {
            for (which in intArrayOf(MiuiBbqSurfaceBridge.DESKTOP_WHICH, MiuiBbqSurfaceBridge.LOCK_WHICH)) {
                val parent = runCatching { MiuiBbqSurfaceBridge.getSurfaceControl(ctx, which) }.getOrNull()
                if (parent != null) {
                    bbqParentSeenValid = true
                    ownedParents.add(parent)
                    bbqByWhich[which] = parent
                }
            }

            sharedLeash = deskLeash == null && lockLeash != null &&
                bbqByWhich[MiuiBbqSurfaceBridge.DESKTOP_WHICH] == null
            val tx = newTransaction()
            val planned = ArrayList<Planned>(mounts.size)
            for (m in mounts) {
                val which = if (m.locked) MiuiBbqSurfaceBridge.LOCK_WHICH else MiuiBbqSurfaceBridge.DESKTOP_WHICH
                val wallpaperParent = if (m.locked) lockLeash else deskLeash
                val bbqParent = bbqByWhich[which]
                if (sharedLeash && !m.locked && bbqParent == null) continue
                if (wallpaperParent == null && bbqParent == null) continue

                var viaBbq = bbqParent != null
                var failure = enqueue(tx, m, bbqParent ?: wallpaperParent!!)
                if (failure != null && bbqParent != null && wallpaperParent != null) {
                    HookRuntime.log("$TAG BBQ wrapper 挂载失败（which=$which），回退 wallpaper leash：${failure.message}")
                    viaBbq = false
                    failure = enqueue(tx, m, wallpaperParent)
                }
                if (failure == null) {
                    val actualBbqParent = bbqParent.takeIf { viaBbq }
                    planned.add(Planned(m, wallpaperParent, parentSignature(m, actualBbqParent, wallpaperParent), viaBbq))
                    if (viaBbq) HookRuntime.log("$TAG 使用 MIUI BBQ wallpaper parent（which=$which）")
                } else {
                    HookRuntime.log("$TAG 挂载失败（locked=${m.locked}）：${failure.message}")
                }
            }
            check(planned.isNotEmpty()) { "全部目标挂载失败" }

            try {
                apply.invoke(tx)
            } catch (applyError: Throwable) {
                if (planned.none { it.viaBbq && it.wallpaperParent != null }) {
                    throw IllegalStateException("SurfaceControl Transaction.apply 失败：${applyError.message}", applyError)
                }
                HookRuntime.log("$TAG BBQ Transaction.apply 失败，使用 wallpaper leash 重试：${applyError.message}")
                val fallbackTx = newTransaction()
                val fallback = ArrayList<Planned>(planned.size)
                for (plan in planned) {
                    val parent = plan.wallpaperParent ?: continue
                    val failure = enqueue(fallbackTx, plan.mount, parent)
                    if (failure == null) {
                        fallback.add(
                            plan.copy(
                                signature = parentSignature(plan.mount, null, parent),
                                viaBbq = false,
                            ),
                        )
                    } else {
                        HookRuntime.log("$TAG wallpaper leash 回退挂载失败（locked=${plan.mount.locked}）：${failure.message}")
                    }
                }
                if (fallback.isEmpty()) {
                    throw IllegalStateException("BBQ 挂载及 wallpaper leash 回退均失败", applyError)
                }
                try {
                    apply.invoke(fallbackTx)
                } catch (fallbackError: Throwable) {
                    throw IllegalStateException("wallpaper leash 回退 Transaction.apply 失败：${fallbackError.message}", fallbackError)
                }
                planned.clear()
                planned.addAll(fallback)
            }

            planned.forEach { plan ->
                HookRuntime.log(
                    "$TAG BBQ_DIAG transaction_applied layer=${plan.mount.sc} " +
                        "which=${if (plan.mount.locked) MiuiBbqSurfaceBridge.LOCK_WHICH else MiuiBbqSurfaceBridge.DESKTOP_WHICH} " +
                        "viaBbq=${plan.viaBbq} parents=${plan.signature}",
                )
            }

            val kept = planned.map { it.mount }
            if (kept.size != mounts.size) {
                val drop = mounts.filter { it !in kept }
                destroyDroppedMounts(drop)
                mounts.clear()
                mounts.addAll(kept)
            }
            sharedLeash = mounts.none { !it.locked } && mounts.any { it.locked }
            attachedLeashSig = planned.joinToString("|") { it.signature }
            mountAttached = true
            // Alive 已挂到壁纸层 → 隐藏底层原壁纸，避免最近任务模糊 / 打开 App 过渡取到原图
            setOriginalWallpaperHidden(true)
            if (hasMissingBbqParent(attachedLeashSig)) {
                scheduleBbqRecoveryRetry("挂载当前回退到 wallpaper leash")
            } else {
                cancelBbqRecoveryRetry()
            }
        } finally {
            ownedParents.forEach { runCatching { it.release() } }
        }
    }

    private fun removeSurfaceControl(sc: android.view.SurfaceControl) {
        runCatching {
            val txClass = Class.forName("android.view.SurfaceControl\$Transaction", false, javaClass.classLoader)
            val tx = txClass.getConstructor().newInstance()
            txClass.getMethod("remove", android.view.SurfaceControl::class.java).invoke(tx, sc)
            txClass.getMethod("apply").invoke(tx)
        }
    }

    private fun destroyDroppedMounts(drop: List<Mount>) {
        runCatching {
            val txClass = Class.forName("android.view.SurfaceControl\$Transaction", false, javaClass.classLoader)
            val tx = txClass.getConstructor().newInstance()
            val remove = txClass.getMethod("remove", android.view.SurfaceControl::class.java)
            for (m in drop) {
                runCatching { remove.invoke(tx, m.sc) }
                runCatching { m.surface.release() }
                display?.let { d ->
                    m.eglSurface?.let { es -> runCatching { EGL14.eglDestroySurface(d, es) } }
                }
                m.eglSurface = null
            }
            txClass.getMethod("apply").invoke(tx)
        }
    }

    private fun probeLeashSig(): String? = runCatching {
        val wmg = Class.forName("android.view.WindowManagerGlobal", false, javaClass.classLoader)
        val inst = wmg.getMethod("getInstance").invoke(null)
        val gw = wmg.getMethod(
            "getWallpaperByShowWhenLocked",
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        val ctx = appCtx ?: return null
        fun leashOf(locked: Boolean): android.view.SurfaceControl? {
            val token = gw.invoke(inst, 0, locked) ?: return null
            return token.javaClass.getMethod("getLeash").invoke(token) as? android.view.SurfaceControl
        }
        val lockLeash = leashOf(true)
        val deskLeash = leashOf(false)
        val signatures = try {
            mounts.mapNotNull { mount ->
                val which = if (mount.locked) MiuiBbqSurfaceBridge.LOCK_WHICH else MiuiBbqSurfaceBridge.DESKTOP_WHICH
                val wallpaperParent = if (mount.locked) lockLeash else deskLeash
                val bbqSig = MiuiBbqSurfaceBridge.signature(ctx, which)
                if (bbqSig != null) bbqParentSeenValid = true
                if (wallpaperParent == null && bbqSig == null) return@mapNotNull null
                val wallpaperSig = wallpaperParent?.toString()?.substringBefore("/@") ?: "-"
                "$which:bbq=${bbqSig ?: "-"}:wallpaper=$wallpaperSig"
            }
        } finally {
            runCatching { lockLeash?.release() }
            if (deskLeash != null && deskLeash !== lockLeash) runCatching { deskLeash.release() }
        }
        signatures.takeIf { it.isNotEmpty() }?.joinToString("|")
    }.getOrNull()

    private fun checkLeashFresh(reason: String) {
        if (runningVariant <= 0) return
        val sig = probeLeashSig()
        if (sig == null) {
            scheduleBbqRecoveryRetry(reason)
            return
        }
        if (hasMissingBbqParent(sig)) {
            scheduleBbqRecoveryRetry(reason)
        } else {
            cancelBbqRecoveryRetry()
        }
        val old = attachedLeashSig
        if (old == null) {
            attachedLeashSig = sig
            return
        }
        if (sig == old) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRemountAt < REMOUNT_DEBOUNCE_MS) return
        lastRemountAt = now
        HookRuntime.log("$TAG 壁纸层已变化（$reason）→ 异步重新挂载")
        attachOrScheduleRetry(initial = false, startedAt = null)
    }

    private fun applyInitialAlpha() {
        currentLockAlpha = 1f
        currentDeskAlpha = 1f
        applyAlphaBoth(1f, 1f)
    }

    private fun effectiveAlpha(a: Float, lockGroup: Boolean): Float {
        val clamped = a.coerceIn(0f, 1f)
        if (!lockGroup || !musicYielded) return clamped
        return min(clamped, currentLockAlpha)
    }

    private fun applyAlphaBoth(lockAlpha: Float, deskAlpha: Float) {
        val la = effectiveAlpha(lockAlpha, lockGroup = true)
        val da = effectiveAlpha(deskAlpha, lockGroup = false)
        currentLockAlpha = la
        currentDeskAlpha = da
        if (mounts.isEmpty()) return
        runCatching {
            val txClass = Class.forName("android.view.SurfaceControl\$Transaction", false, javaClass.classLoader)
            val tx = txClass.getConstructor().newInstance()
            val setAlpha = txClass.getMethod(
                "setAlpha", android.view.SurfaceControl::class.java, Float::class.javaPrimitiveType,
            )
            for (m in mounts) {
                val a = if (m.locked) la else da
                runCatching { setAlpha.invoke(tx, m.sc, a) }
            }
            txClass.getMethod("apply").invoke(tx)
        }
    }

    private fun openModuleAssets(ctx: Context): AssetManager? = runCatching {
        val apk = ctx.packageManager.getApplicationInfo(MODULE_PACKAGE, 0).sourceDir
        val am = AssetManager::class.java.getDeclaredConstructor().newInstance()
        val add = AssetManager::class.java.getDeclaredMethod("addAssetPath", String::class.java)
        add.isAccessible = true
        val cookie = add.invoke(am, apk) as Int
        if (cookie != 0) am else null
    }.onFailure {
        HookRuntime.log("$TAG 模块 assets 挂载失败：${it.message}")
    }.getOrNull()

    // ───────────────────────────── 严格资源回收 ─────────────────────────────

    private fun stopInternal(reason: String) {
        val had = runningVariant > 0
        runningVariant = 0
        // 恢复底层原壁纸（Alive 关闭 / 切换时）
        runCatching { setOriginalWallpaperHidden(false) }
        mountAttached = false
        aodActive = false
        musicYielded = false
        fgPaused = false
        aodBrightnessConfig = 0f
        enteredAodAtMs = 0L
        currentLockAlpha = 1f
        currentDeskAlpha = 1f
        unlockLatchUntil = 0L
        attachedLeashSig = null
        framePosted = false
        choreographer?.removeFrameCallback(frameCallback)
        cancelMusicFade()
        cancelMountRetry()
        cancelBbqRecoveryRetry()
        unhookForegroundGate()
        syncGyroSensor(false)
        unregisterScreen()
        runCatching { AliveDynamicFlag.pushRendering(false) }

        val d = display
        val c = context
        val s = scene
        scene = null
        runCatching {
            val es = mounts.firstOrNull()?.eglSurface
            if (d != null && c != null && es != null) {
                EGL14.eglMakeCurrent(d, es, es, c)
            }
            aodExposure.close()
            s?.close()
        }.onFailure {
            HookRuntime.log("$TAG 释放 GL / MediaCodec 场景异常：${it.message}")
        }

        runCatching {
            if (d != null) {
                EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            }
        }

        if (mounts.isNotEmpty()) {
            destroyDroppedMounts(mounts.toList())
            mounts.clear()
        }

        runCatching {
            if (d != null) {
                if (c != null) EGL14.eglDestroyContext(d, c)
                EGL14.eglTerminate(d)
            }
        }
        display = null
        context = null
        eglConfig = null
        sharedLeash = false

        if (had) {
            HookRuntime.log("$TAG 渲染器已停止（$reason，累计提交 $swapCount 帧 / 错误 $swapErr）")
        }
    }
}
