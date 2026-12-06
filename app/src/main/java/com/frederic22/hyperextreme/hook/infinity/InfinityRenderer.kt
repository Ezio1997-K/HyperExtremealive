package com.frederic22.hyperextreme.hook.infinity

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
import android.hardware.display.DisplayManager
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
import android.view.Display
import android.view.Surface
import com.frederic22.hyperextreme.BuildConfig
import com.frederic22.hyperextreme.data.InfinityFlag
import com.frederic22.hyperextreme.data.InfinityStyleSpec
import com.frederic22.hyperextreme.data.MaskPrefs
import com.frederic22.hyperextreme.hook.Coexist
import com.frederic22.hyperextreme.hook.ForegroundGate
import com.frederic22.hyperextreme.hook.HookRuntime
import com.frederic22.hyperextreme.hook.KeyguardContentGate
import com.frederic22.hyperextreme.hook.SpatialForegroundHider

/**
 * Infinity 壁纸独立 SystemUI GLES30 渲染器（阶段 1C：支持 801 / 807 / 814 三款代表壁纸）。
 *
 * 与 [com.frederic22.hyperextreme.hook.AliveRenderer] **完全隔离**（独立线程、独立 EGL3 上下文、
 * 独立 SurfaceControl 与状态机），确保 6 种 Alive 照片壁纸零回归。
 *
 * 稳定性与转场保障：
 * 1. `handler` 声明 `@Volatile`，保障跨线程回调可见性；
 * 2. 创建 `Surface` 后立即登记 `Mount` 再填充 `eglSurface`，失败时无 `SurfaceControl`/`Surface` 泄漏；
 * 3. 壁纸 leash 挂载重试改用可取消的 `postDelayed`，灭屏与停止任务优先执行并取消剩余重试；
 * 4. 陀螺仪注销仅在 `unregisterListener` 成功后清位，异常时保留标志并做有界重试；
 * 5. `LOCK → HOME` / `AOD → HOME` 转场全过程双份（锁屏 + 桌面）同画，配合解锁锁存窗口挡住过期
 *    `scrim=KEYGUARD` 回弹，确保解锁过渡平滑无硬切；收敛后桌面稳态仅画桌面份，静止时停笔。
 */
internal object InfinityRenderer {

    private const val TAG = "INFINITY"
    private const val MODULE_PACKAGE = BuildConfig.APPLICATION_ID
    private const val INPUT_POLL_MS = 33L
    private const val REMOUNT_DEBOUNCE_MS = 500L
    private const val MOUNT_RETRY_DELAY_MS = 250L
    private const val MAX_MOUNT_RETRIES = 24
    private const val MAX_GYRO_UNREG_RETRIES = 5
    private const val GYRO_UNREG_RETRY_MS = 200L
    private const val MAX_RESIZE_RETRIES = 4
    private const val RESIZE_RETRY_DELAY_MS = 250L
    private const val UNLOCK_LATCH_MS = 800L
    private const val MUSIC_FADE_MS = 150L
    private const val AOD_BOOST_DELAY_MS = 550L
    private const val AOD_RAMP_MS = 650L

    private class Mount(
        val locked: Boolean,
        val sc: android.view.SurfaceControl,
        var surface: Surface,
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
    private var pendingDisplayResize = false
    private var resizeRetryTask: Runnable? = null
    private var resizeRetryAttempts = 0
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

    private var display: EGLDisplay? = null
    private var context: EGLContext? = null
    private var eglConfig: EGLConfig? = null

    private var scene: InfinityGlScene? = null
    private var motion: InfinityMotion? = null
    private val aodExposure = InfinityAodExposure()

    /** 当前场景态：0 = AOD，1 = 锁屏，2 = 桌面。 */
    private var sceneMode = 1
    private var unlockLatchUntil = 0L
    private var enteredAodAtMs = 0L
    private var darkMode = false
    private var gestureEnabled = true
    private var gyroEnabled = true
    private var starCount = MaskPrefs.INFINITY_STAR_DEFAULT
    private var s8Enhanced = true

    /** 锁屏 / 桌面两份 Surface 的实际 alpha（与 AliveRenderer 同构，供 MC 150ms 平滑淡出/淡入与门控使用）。 */
    private var currentLockAlpha = 1f
    private var currentDeskAlpha = 1f
    private var musicFadeTick: Runnable? = null
    private var musicFadeTargetLock: Float? = null

    private var dirty = true
    private var framePosted = false
    private var swapCount = 0
    private var swapErr = 0

    private var lastOffsetSeq = -1
    private var lastTouchSeq = -1
    private var inputPollTask: Runnable? = null

    private var sensorManager: SensorManager? = null
    private var gyroRegistered = false
    private var gyroUnregRetryTask: Runnable? = null
    private var gyroUnregAttempts = 0
    private var screenReceiver: BroadcastReceiver? = null
    private var displayManager: DisplayManager? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var musicListenerInstalled = false

    fun isRunning(): Boolean = runningVariant > 0

    fun isMountAttached(): Boolean = mountAttached

    fun isMusicYielded(): Boolean = musicYielded

    /** 仅当 Infinity 正在运行且开启了自定义息屏亮度（> 0）时返回 true，供 SystemUI 侧 AOD 遮罩钩子严格门控。 */
    fun hasCustomAodBrightness(): Boolean = runningVariant > 0 && aodBrightnessConfig > 0.01f

    fun start(
        ctx: Context,
        variant: Int,
        dark: Boolean,
        gesture: Boolean,
        gyro: Boolean,
        aodBrightness: Float = 0f,
        starCount: Int = MaskPrefs.INFINITY_STAR_DEFAULT,
        s8Enhanced: Boolean = true,
    ) {
        if (!InfinityStyleSpec.supports(variant)) {
            HookRuntime.log("$TAG 不支持的样式编号：$variant")
            return
        }
        val h = ensureHandler()
        h.post {
            if (runningVariant == variant && scene != null) {
                applyOptionsInternal(dark, gesture, gyro, aodBrightness, starCount, s8Enhanced)
                return@post
            }
            if (runningVariant > 0 || scene != null || display != null || mounts.isNotEmpty()) {
                stopInternal("切换样式 $runningVariant → $variant")
            }
            runCatching {
                startInternal(ctx, variant, dark, gesture, gyro, aodBrightness, starCount, s8Enhanced)
            }.onFailure {
                HookRuntime.log("$TAG 启动失败（variant=$variant）：${it.javaClass.simpleName}: ${it.message}")
                stopInternal("启动失败")
            }
        }
    }

    fun applyOptions(
        dark: Boolean,
        gesture: Boolean,
        gyro: Boolean,
        aodBrightness: Float = 0f,
        starCount: Int = MaskPrefs.INFINITY_STAR_DEFAULT,
        s8Enhanced: Boolean = true,
    ) {
        handler?.post {
            if (runningVariant <= 0) return@post
            applyOptionsInternal(dark, gesture, gyro, aodBrightness, starCount, s8Enhanced)
        }
    }

    fun stop() {
        handler?.post { stopInternal("外部关闭") }
    }

    @Synchronized
    private fun ensureHandler(): Handler {
        handler?.let { return it }
        val t = HandlerThread("he-infinity-gl").apply { start() }
        thread = t
        return Handler(t.looper).also { handler = it }
    }

    private fun startInternal(
        ctx: Context,
        variant: Int,
        dark: Boolean,
        gesture: Boolean,
        gyro: Boolean,
        aodBrightness: Float,
        starCount: Int,
        s8Enhanced: Boolean,
    ) {
        val t0 = SystemClock.elapsedRealtime()
        appCtx = ctx.applicationContext ?: ctx
        choreographer = runCatching { Choreographer.getInstance() }.getOrNull()

        val dm = Resources.getSystem().displayMetrics
        screenW = dm.widthPixels.coerceAtLeast(1)
        screenH = dm.heightPixels.coerceAtLeast(1)

        darkMode = dark
        gestureEnabled = gesture
        gyroEnabled = gyro
        this.starCount = MaskPrefs.normalizeInfinityStarCount(starCount)
        this.s8Enhanced = s8Enhanced
        aodBrightnessConfig = if (aodBrightness > 0.01f) aodBrightness else 0f
        mountAttached = false
        aodActive = false
        musicYielded = false
        fgPaused = ForegroundGate.zone == ForegroundGate.APP
        pendingDisplayResize = false
        cancelMusicFade()
        currentLockAlpha = 1f
        currentDeskAlpha = 1f
        unlockLatchUntil = 0L
        enteredAodAtMs = 0L
        swapCount = 0
        swapErr = 0

        val assets = openModuleAssets(appCtx!!)
            ?: error("无法加载模块 APK assets（$MODULE_PACKAGE）")

        // 一、创建 EGL (OpenGL ES 3.0)
        initEgl()

        // 二、创建锁屏 / 桌面两份 SurfaceControl 与 EGLSurface（先登记 Mount，防中途异常泄漏）
        for (locked in booleanArrayOf(true, false)) {
            val name = if (locked) "he-infinity-lock" else "he-infinity-desk"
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

        // 三、初始化三态动画与 GLES30 场景
        val desktop = readShowingDesktop(appCtx!!)
        sceneMode = if (desktop) 2 else 1
        val m = InfinityMotion.create(variant, sceneMode)
        m.configureInput(gestureEnabled, gyroEnabled)
        m.advance(System.nanoTime())
        motion = m
        scene = InfinityGlScene.create(assets, variant, screenW, screenH)
        runningVariant = variant
        syncInputBaseline()

        // 四、先绘制首帧（无 buffer 不显示）
        drawMounts(both = true)

        // 五、注册广播、显示尺寸变化与音乐共存监听（挂载若需重试，灭屏与关闭仍可第一时间打断）
        watchScreen(appCtx!!)
        watchDisplay(appCtx!!)
        hookForegroundGate()
        if (!musicListenerInstalled) {
            musicListenerInstalled = true
            Coexist.addListener { handler?.post { onMusicChanged() } }
        }

        // 六、挂到壁纸 leash（可取消的异步重试，绝不在 GL 线程 sleep）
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
        updateGyro()
        updateInputPoll()
        InfinityFlag.pushRendering(true)
        runCatching { SpatialForegroundHider.refresh() }
        dirty = false
        if (!(musicYielded && sceneMode != 2)) {
            drawMounts(both = !hasDedicatedDeskMount() || !musicYielded)
            if (motion?.active() == true || computeAodExposure().second) scheduleFrame()
        }

        if (startedAt != null) {
            HookRuntime.log(
                "$TAG 渲染器已启动：variant=$runningVariant scene=$sceneMode dark=$darkMode " +
                    "gesture=$gestureEnabled gyro=$gyroEnabled aodBright=${"%.2f".format(aodBrightnessConfig)} " +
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
            EGL14.EGL_NONE,
        )
        val cfg2 = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        val chosen = (EGL14.eglChooseConfig(d, cfg3, 0, configs, 0, 1, num, 0) && num[0] > 0) ||
            (EGL14.eglChooseConfig(d, cfg2, 0, configs, 0, 1, num, 0) && num[0] > 0)
        check(chosen && configs[0] != null) { "eglChooseConfig (ES3) 失败" }
        eglConfig = configs[0]

        val ctx = EGL14.eglCreateContext(
            d, eglConfig, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0,
        )
        check(ctx != null && ctx != EGL14.EGL_NO_CONTEXT) { "eglCreateContext (ES3) 失败" }
        context = ctx
    }

    private fun applyOptionsInternal(
        dark: Boolean,
        gesture: Boolean,
        gyro: Boolean,
        aodBrightness: Float,
        nextStarCountRaw: Int,
        nextS8Enhanced: Boolean,
    ) {
        val nextBright = if (aodBrightness > 0.01f) aodBrightness else 0f
        val nextStars = MaskPrefs.normalizeInfinityStarCount(nextStarCountRaw)
        val changed = dark != darkMode ||
            gesture != gestureEnabled ||
            gyro != gyroEnabled ||
            nextStars != starCount ||
            nextS8Enhanced != s8Enhanced ||
            kotlin.math.abs(nextBright - aodBrightnessConfig) > 0.005f
        darkMode = dark
        gestureEnabled = gesture
        gyroEnabled = gyro
        starCount = nextStars
        s8Enhanced = nextS8Enhanced
        aodBrightnessConfig = nextBright
        if (sceneMode == 0 && nextBright > 0.01f && enteredAodAtMs == 0L) {
            enteredAodAtMs = SystemClock.elapsedRealtime() - AOD_BOOST_DELAY_MS - AOD_RAMP_MS
        }
        motion?.configureInput(gestureEnabled, gyroEnabled)
        updateGyro()
        updateInputPoll()
        if (changed) {
            dirty = true
            drawMounts(both = true)
            scheduleFrame()
            HookRuntime.log(
                "$TAG 实时更新参数：dark=$dark gesture=$gesture gyro=$gyro aodBright=${"%.2f".format(nextBright)} stars=$nextStars s8Enh=$nextS8Enhanced",
            )
        }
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
                    // 先立即出桌面帧覆盖底层默认壁纸，再做 leash 新鲜度校验，避免 binder 往返拖慢解锁首帧
                    transitionTo(2, animate = true, reason = "scrim=$state")
                    checkLeashFresh("解锁")
                }
                state.contains("KEYGUARD") -> {
                    if (!screenOn()) return@post
                    // 解锁刚触发时 StatusBarState 尚未切离 KEYGUARD，短锁存窗口内忽略过期 KEYGUARD 防止回弹掐断解锁动画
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
                updateGyro()
                updateInputPoll()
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
                // 已在解锁转场途中：刷新锁存窗口，避免随后到来的瞬态 KEYGUARD 打断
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
                updateGyro()
                updateInputPoll()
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
        // 按目标方向去重：已在淡出或已收敛到 0 才跳过；若正处于反向淡入则取消旧淡变并从当前 alpha 淡出
        if (musicYielded &&
            (musicFadeTargetLock == 0f || (musicFadeTick == null && currentLockAlpha <= 0.001f))
        ) {
            return
        }
        cancelMusicFade()
        musicYielded = true
        HookRuntime.log(
            "$TAG MC 全屏封面 → ${MUSIC_FADE_MS}ms 淡掉锁屏份（渲染器不停，桌面份保留 1.0）",
        )
        updateGyro()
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
            // 已解锁到桌面：立即可靠收口让路态、确保桌面层 1.0 就绪；双层挂载时不再对锁屏份做 150ms 淡回避免盖住退场动画
            val hadYield = musicYielded || musicFadeTick != null
            cancelMusicFade()
            musicYielded = false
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
            updateGyro()
            updateInputPoll()
            if (hadYield) {
                runCatching { SpatialForegroundHider.refresh() }
                HookRuntime.log("$TAG MC 封面已撤（已在桌面态，桌面份保持 1.0）")
            }
            if (motion?.active() == true) scheduleFrame()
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
        dirty = true
        drawMounts(both = !hasDedicatedDeskMount())
        updateGyro()
        updateInputPoll()
        runCatching { SpatialForegroundHider.refresh() }
        fadeBothTo(1f, 1f)
        scheduleFrame()
    }

    private fun cancelMusicFade() {
        musicFadeTick?.let { handler?.removeCallbacks(it) }
        musicFadeTick = null
        musicFadeTargetLock = null
    }

    /** 150ms 内把锁屏 / 桌面两份 alpha 线性渐变到目标值（起点取实际当前值，中途反向不跳变）。 */
    private fun fadeBothTo(lockTo: Float, deskTo: Float, then: (() -> Unit)? = null) {
        cancelMusicFade()
        val lockFrom = currentLockAlpha
        val deskFrom = currentDeskAlpha
        if (kotlin.math.abs(lockFrom - lockTo) < 0.001f &&
            kotlin.math.abs(deskFrom - deskTo) < 0.001f
        ) {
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
                val p = ((SystemClock.elapsedRealtime() - t0).toFloat() / MUSIC_FADE_MS)
                    .coerceIn(0f, 1f)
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
        unregisterGyro()
        stopInputPoll()
        val yielding = musicYielded || Coexist.musicCoverOn || Coexist.isCoverActiveRaw()
        if (yielding) {
            // 音乐锁屏让路期间按电源键息屏：严禁抬起锁屏份或绘制息屏动画帧，同时保留桌面层既有桌面帧不覆写
            cancelMusicFade()
            musicYielded = true
            motion?.let { m ->
                m.change(0, animate = false)
                m.advance(System.nanoTime())
            }
            currentLockAlpha = 0f
            applyAlphaBoth(0f, 1f)
            dirty = false
            HookRuntime.log("$TAG 音乐锁屏让路中静默进入 AOD（$reason，lockAlpha=0，保留桌面帧）")
            return
        }
        val skipIntro = com.frederic22.hyperextreme.hook.screenoff.ScreenOffBridge.shouldSkipDynamicAodIntro()
        motion?.let { m ->
            m.change(0, animate = !skipIntro)
            m.advance(System.nanoTime())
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
        if (next == 2) {
            unlockLatchUntil = SystemClock.elapsedRealtime() + UNLOCK_LATCH_MS
        } else {
            unlockLatchUntil = 0L
        }
        if (next == 1 && (musicYielded || Coexist.musicCoverOn || Coexist.isCoverActiveRaw())) {
            // 音乐锁屏亮屏回到锁屏态：保持锁屏份透明，不绘制锁屏帧也不覆写桌面份
            cancelMusicFade()
            musicYielded = true
            motion?.let { m ->
                m.change(1, animate = false)
                m.advance(System.nanoTime())
            }
            currentLockAlpha = 0f
            applyAlphaBoth(0f, 1f)
            updateGyro()
            updateInputPoll()
            dirty = false
            if (changed) HookRuntime.log("$TAG 音乐锁屏让路中静默切态 → 1（$reason）")
            return
        }
        val fromMusicYield = next == 2 && (musicYielded || Coexist.musicCoverOn || Coexist.isCoverActiveRaw())
        if (fromMusicYield) {
            // 音乐锁屏直接解锁到桌面：立刻解除让路并贴齐桌面稳态出帧，确保系统撤锁屏前桌面层已覆盖默认壁纸
            cancelMusicFade()
            musicYielded = false
            motion?.let { m ->
                m.change(2, animate = false)
                m.advance(System.nanoTime())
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
            updateGyro()
            updateInputPoll()
            runCatching { SpatialForegroundHider.refresh() }
            if (motion?.active() == true) scheduleFrame()
            if (changed) HookRuntime.log("$TAG 音乐锁屏解锁直达桌面 → 2（$reason）")
            return
        }
        // 普通非音乐场景：完整保留双层同步平滑解锁过渡动画
        if (!changed) {
            updateGyro()
            updateInputPoll()
            return
        }
        motion?.let { m ->
            m.change(next, animate = animate)
            m.advance(System.nanoTime())
        }
        applyAlphaBoth(1f, 1f)
        updateGyro()
        updateInputPoll()
        dirty = true
        drawMounts(both = true)
        scheduleFrame()
        HookRuntime.log("$TAG 切态 → $next（$reason）")
    }

    /**
     * 计算当前帧的 AOD 曝光倍率与是否处于渐进爬坡期：
     * * 亮屏 / 锁屏 / 桌面态（`sceneMode != 0`）或未开启自定义亮度时，首帧立即返回 `(1.0f, false)`；
     * * 进 AOD 提亮（`> 1.0`）：延迟 550ms 后 650ms 线性爬坡至目标值，避免息屏瞬间过曝闪烁；
     * * 进 AOD 压暗（`< 1.0`）：立即 650ms 线性平滑收敛。
     */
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

    // ───────────────────────────── 帧循环 ─────────────────────────────

    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        framePosted = false
        try {
            if (runningVariant <= 0) return@FrameCallback
            val m = motion ?: return@FrameCallback
            if (fgPaused && sceneMode == 2 && !aodActive) return@FrameCallback
            if (musicYielded && sceneMode != 2 && musicFadeTick == null) return@FrameCallback

            if (sceneMode == 2 && gestureEnabled && !aodActive) {
                consumeInputProps(frameTimeNanos)
            }
            m.advance(frameTimeNanos)

            val (exposure, expRamping) = computeAodExposure()
            val transitioning = m.isTransitioning()
            val active = m.active() || expRamping
            if (dirty || active) {
                // 关键修复：三态转场（含 LOCK → HOME / AOD → HOME）期间两份 Surface 必须同步出帧，
                // 避免锁屏 leash 在退场窗口内冻结在旧帧导致无解锁动画或交接硬切；
                // 转场收敛后的桌面稳态滑动/陀螺仪仅画桌面份，省 50% GPU。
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
        val sc = scene ?: return
        val m = motion ?: return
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
        val applyExposure = aodExposureFactor > 0.01f &&
            kotlin.math.abs(aodExposureFactor - 1f) >= 0.001f
        for (mount in targets) {
            val es = mount.eglSurface ?: continue
            if (!EGL14.eglMakeCurrent(d, es, es, c)) {
                swapErr++
                continue
            }
            sc.render(m, darkMode, starCount, s8Enhanced)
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

    // ───────────────────────────── 桌面输入桥消费 ─────────────────────────────

    private fun syncInputBaseline() {
        lastOffsetSeq = parseSeq(HookRuntime.systemProperty(InfinityFlag.PROP_OFFSET))
        lastTouchSeq = parseSeq(HookRuntime.systemProperty(InfinityFlag.PROP_TOUCH))
    }

    private fun parseSeq(raw: String): Int =
        raw.trim().substringBefore(',').toIntOrNull() ?: -1

    private fun consumeInputProps(nowNanos: Long): Boolean {
        val m = motion ?: return false
        var consumed = false

        val offRaw = HookRuntime.systemProperty(InfinityFlag.PROP_OFFSET).trim()
        if (offRaw.isNotEmpty()) {
            val parts = offRaw.split(',')
            if (parts.size >= 5) {
                val id = parts[0].toIntOrNull()
                if (id != null && id != lastOffsetSeq) {
                    lastOffsetSeq = id
                    val x = parts[1].toFloatOrNull()
                    val y = parts[2].toFloatOrNull()
                    val xStep = parts[3].toFloatOrNull()
                    val yStep = parts[4].toFloatOrNull()
                    if (x != null && y != null && xStep != null && yStep != null) {
                        val cx = InfinityLauncherOffset.centered(x, xStep)
                        val cy = InfinityLauncherOffset.centered(y, yStep)
                        m.follow(cx, cy, nowNanos)
                        consumed = true
                    }
                }
            }
        }

        val touchRaw = HookRuntime.systemProperty(InfinityFlag.PROP_TOUCH).trim()
        if (touchRaw.isNotEmpty()) {
            val parts = touchRaw.split(',')
            if (parts.size >= 8) {
                val id = parts[0].toIntOrNull()
                if (id != null && id != lastTouchSeq) {
                    lastTouchSeq = id
                    val gid = parts[1].toIntOrNull() ?: 0
                    val act = parts[2].toIntOrNull()
                    val dx = parts[3].toFloatOrNull()
                    val dy = parts[4].toFloatOrNull()
                    val x = parts[5].toFloatOrNull()
                    val y = parts[6].toFloatOrNull()
                    val pressed = parts[7] == "1"
                    if (act != null && dx != null && dy != null && x != null && y != null) {
                        m.touchSnapshot(gid, act, dx, dy, x, y, pressed, nowNanos)
                        consumed = true
                    }
                }
            } else if (parts.size >= 4) {
                val id = parts[0].toIntOrNull()
                if (id != null && id != lastTouchSeq) {
                    lastTouchSeq = id
                    val act = parts[1].toIntOrNull()
                    val x = parts[2].toFloatOrNull()
                    val y = parts[3].toFloatOrNull()
                    if (act != null && x != null && y != null) {
                        m.touch(act, x, y, nowNanos)
                        consumed = true
                    }
                }
            }
        }
        return consumed
    }

    private fun hasPendingInputProps(): Boolean {
        val offSeq = parseSeq(HookRuntime.systemProperty(InfinityFlag.PROP_OFFSET))
        if (offSeq >= 0 && offSeq != lastOffsetSeq) return true
        val touchSeq = parseSeq(HookRuntime.systemProperty(InfinityFlag.PROP_TOUCH))
        return touchSeq >= 0 && touchSeq != lastTouchSeq
    }

    private fun updateInputPoll() {
        val shouldPoll = runningVariant > 0 && !fgPaused && gestureEnabled && sceneMode == 2 && !aodActive && screenOn()
        if (!shouldPoll) {
            stopInputPoll()
            return
        }
        if (inputPollTask != null) return
        val h = handler ?: return
        val task = object : Runnable {
            override fun run() {
                if (runningVariant <= 0 || fgPaused || !gestureEnabled || sceneMode != 2 || aodActive || !screenOn()) {
                    inputPollTask = null
                    return
                }
                // 仅检测是否有新属性并唤醒帧循环，时间推进统一由 Choreographer 的 frameTimeNanos 驱动
                if (!framePosted && hasPendingInputProps()) {
                    scheduleFrame()
                }
                h.postDelayed(this, INPUT_POLL_MS)
            }
        }
        inputPollTask = task
        h.postDelayed(task, INPUT_POLL_MS)
    }

    private fun stopInputPoll() {
        inputPollTask?.let { handler?.removeCallbacks(it) }
        inputPollTask = null
    }

    // ───────────────────────────── 前台三态闸门 ─────────────────────────────

    private fun hookForegroundGate() {
        if (fgListener != null) return
        val listener: (Int) -> Unit = { _ ->
            handler?.post { onForegroundZone(ForegroundGate.zone) }
        }
        fgListener = listener
        ForegroundGate.addListener(listener)
        // 注册后立刻在 GL Handler 上按最新分区对账一次，避免启动与注册窗口漏掉切态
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
            cancelResizeRetry()
            unregisterGyro()
            stopInputPoll()
            if (sceneMode == 2 && !aodActive) {
                framePosted = false
                choreographer?.removeFrameCallback(frameCallback)
            }
            HookRuntime.log("$TAG 前台切入应用 → 暂停陀螺仪、输入轮询与后台排帧")
        } else {
            HookRuntime.log("$TAG 前台回到桌面/锁屏（zone=$zone）→ 恢复交互")
            if (pendingDisplayResize) {
                if (checkDisplaySizeChanged()) {
                    pendingDisplayResize = false
                }
            }
            syncInputBaseline()
            updateGyro()
            updateInputPoll()
            if (motion?.active() == true || dirty) scheduleFrame()
        }
    }

    // ───────────────────────────── 陀螺仪（严格启停与有界注销重试）─────────────────────────────

    private val gyroListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (runningVariant <= 0 || fgPaused || !gyroEnabled || aodActive || sceneMode == 0) return
            val m = motion ?: return
            val vals = event.values
            if (vals.size < 2) return
            val landscape = screenW > screenH
            m.gyroscope(vals[0], vals[1], event.timestamp, landscape)
            if (m.active()) scheduleFrame()
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private fun updateGyro() {
        val want = runningVariant > 0 &&
            !(fgPaused && sceneMode == 2 && !aodActive) &&
            gyroEnabled &&
            !aodActive &&
            sceneMode != 0 &&
            screenOn() &&
            !(musicYielded && sceneMode != 2)
        if (want) registerGyro() else unregisterGyro()
    }

    private fun registerGyro() {
        cancelGyroUnregRetry()
        if (gyroRegistered) return
        val ctx = appCtx ?: return
        val h = handler ?: return
        runCatching {
            val sm = sensorManager
                ?: (ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager)?.also { sensorManager = it }
                ?: return
            val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return
            if (sm.registerListener(gyroListener, gyro, SensorManager.SENSOR_DELAY_UI, h)) {
                gyroRegistered = true
                gyroUnregAttempts = 0
            }
        }.onFailure {
            HookRuntime.log("$TAG 注册陀螺仪失败：${it.message}")
        }
    }

    private fun unregisterGyro() {
        cancelGyroUnregRetry()
        if (!gyroRegistered) return
        val sm = sensorManager
        if (sm == null) {
            gyroRegistered = false
            gyroUnregAttempts = 0
            return
        }
        runCatching {
            sm.unregisterListener(gyroListener)
        }.onSuccess {
            gyroRegistered = false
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
                    unregisterGyro()
                }
                gyroUnregRetryTask = task
                h.postDelayed(task, GYRO_UNREG_RETRY_MS)
            }
        }
    }

    private fun cancelGyroUnregRetry() {
        gyroUnregRetryTask?.let { handler?.removeCallbacks(it) }
        gyroUnregRetryTask = null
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
                            // 灭屏优先取消挂起的挂载重试，立即注销传感器与输入轮询（不调 motion.pause，保持实机息屏时间轴连续）
                            cancelMountRetry()
                            unlockLatchUntil = 0L
                            unregisterGyro()
                            stopInputPoll()
                            if (!aodActive && sceneMode != 0) {
                                enterAodInternal("ACTION_SCREEN_OFF")
                            }
                        }
                        Intent.ACTION_SCREEN_ON -> {
                            checkDisplaySizeChanged()
                            checkLeashFresh("亮屏")
                            updateGyro()
                            updateInputPoll()
                        }
                        Intent.ACTION_USER_PRESENT -> {
                            checkLeashFresh("USER_PRESENT")
                            if (sceneMode != 2) {
                                transitionTo(2, animate = true, reason = "USER_PRESENT")
                            } else {
                                unlockLatchUntil = SystemClock.elapsedRealtime() + UNLOCK_LATCH_MS
                                updateGyro()
                                updateInputPoll()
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

    // ───────────────────────────── 显示尺寸动态适配 ─────────────────────────────

    private fun watchDisplay(ctx: Context) {
        unregisterDisplay()
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        val h = handler ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY && runningVariant > 0) {
                    if (fgPaused && sceneMode == 2 && !aodActive) {
                        pendingDisplayResize = true
                    } else {
                        checkDisplaySizeChanged()
                    }
                }
            }
        }
        runCatching {
            dm.registerDisplayListener(listener, h)
            displayManager = dm
            displayListener = listener
        }
    }

    private fun unregisterDisplay() {
        val l = displayListener ?: return
        displayListener = null
        runCatching { displayManager?.unregisterDisplayListener(l) }
        displayManager = null
    }

    private fun cancelResizeRetry() {
        resizeRetryTask?.let { handler?.removeCallbacks(it) }
        resizeRetryTask = null
        resizeRetryAttempts = 0
    }

    private fun scheduleResizeRetry() {
        if (runningVariant <= 0 || (fgPaused && sceneMode == 2 && !aodActive)) return
        if (resizeRetryAttempts >= MAX_RESIZE_RETRIES) {
            HookRuntime.log("$TAG 显示尺寸重建重试耗尽（$MAX_RESIZE_RETRIES 次），保留待同步标志")
            return
        }
        val h = handler ?: return
        resizeRetryTask?.let { h.removeCallbacks(it) }
        resizeRetryAttempts++
        val task = Runnable {
            resizeRetryTask = null
            if (runningVariant <= 0) return@Runnable
            if (checkDisplaySizeChanged()) {
                pendingDisplayResize = false
            }
        }
        resizeRetryTask = task
        h.postDelayed(task, RESIZE_RETRY_DELAY_MS)
    }

    private fun checkDisplaySizeChanged(): Boolean {
        if (runningVariant <= 0) return false
        if (fgPaused && sceneMode == 2 && !aodActive) {
            pendingDisplayResize = true
            return false
        }
        val metrics = Resources.getSystem().displayMetrics
        val w = metrics.widthPixels.coerceAtLeast(1)
        val h = metrics.heightPixels.coerceAtLeast(1)
        if (w != screenW || h != screenH) {
            val ok = resizeInternal(w, h)
            if (ok) {
                cancelResizeRetry()
                pendingDisplayResize = false
            } else {
                pendingDisplayResize = true
                scheduleResizeRetry()
            }
            return ok
        }
        cancelResizeRetry()
        return true
    }

    private fun resizeInternal(newW: Int, newH: Int): Boolean {
        val d = display ?: return false
        val c = context ?: return false
        val cfg = eglConfig ?: return false
        val ctx = appCtx ?: return false
        if (mounts.isEmpty() || runningVariant <= 0) return false
        val assets = openModuleAssets(ctx) ?: return false

        val oldW = screenW
        val oldH = screenH
        val stagedSurfaces = ArrayList<Pair<Surface, EGLSurface>>(mounts.size)
        return runCatching {
            val txClass = Class.forName("android.view.SurfaceControl\$Transaction", false, javaClass.classLoader)
            val tx = txClass.getConstructor().newInstance()
            val setBufSize = txClass.getMethod(
                "setBufferSize",
                android.view.SurfaceControl::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            for (m in mounts) {
                setBufSize.invoke(tx, m.sc, newW, newH)
            }
            txClass.getMethod("apply").invoke(tx)

            EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            // 先销毁旧窗口面后再批量创建新面；若中途任一失败则立刻清理本轮已创建的新资源
            for (m in mounts) {
                m.eglSurface?.let { es -> runCatching { EGL14.eglDestroySurface(d, es) } }
                m.eglSurface = null
                runCatching { m.surface.release() }
            }
            for (m in mounts) {
                val newSurf = Surface(m.sc)
                val newEs = EGL14.eglCreateWindowSurface(
                    d, cfg, newSurf, intArrayOf(EGL14.EGL_NONE), 0,
                )
                if (newEs == null || newEs == EGL14.EGL_NO_SURFACE) {
                    runCatching { newSurf.release() }
                    error("resize eglCreateWindowSurface 失败")
                }
                stagedSurfaces.add(newSurf to newEs)
            }
            for (i in mounts.indices) {
                mounts[i].surface = stagedSurfaces[i].first
                mounts[i].eglSurface = stagedSurfaces[i].second
            }
            val firstEs = mounts[0].eglSurface!!
            check(EGL14.eglMakeCurrent(d, firstEs, firstEs, c)) { "resize eglMakeCurrent 失败" }

            val newScene = InfinityGlScene.create(assets, runningVariant, newW, newH)
            scene?.close()
            scene = newScene
            screenW = newW
            screenH = newH
            if (aodBrightnessConfig > 0.01f) {
                aodExposure.ensureResources(newW, newH)
            } else {
                aodExposure.onResize(newW, newH)
            }
            dirty = true
            drawMounts(both = true)
            scheduleFrame()
            HookRuntime.log("$TAG 显示尺寸变化 → 重建窗口缓冲、场景与曝光管线 ${newW}×${newH}")
            true
        }.onFailure { err ->
            // 部分失败时回收本轮尚未提交或已失配的新资源，保留待同步标志交由有界重试恢复
            runCatching {
                EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            }
            for ((surf, es) in stagedSurfaces) {
                runCatching { EGL14.eglDestroySurface(d, es) }
                runCatching { surf.release() }
            }
            for (m in mounts) {
                m.eglSurface = null
            }
            screenW = oldW
            screenH = oldH
            HookRuntime.log("$TAG 显示尺寸重建失败（${newW}×${newH}）：${err.message}")
        }.getOrDefault(false)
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
                if (initial) {
                    stopInternal("挂载重试耗尽")
                }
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
        val wmgClass = Class.forName("android.view.WindowManagerGlobal", false, javaClass.classLoader)
        val inst = wmgClass.getMethod("getInstance").invoke(null)
        val gw = wmgClass.getMethod(
            "getWallpaperByShowWhenLocked",
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        val txClass = Class.forName("android.view.SurfaceControl\$Transaction", false, javaClass.classLoader)
        val tx = txClass.getConstructor().newInstance()
        val reparent = txClass.getMethod(
            "reparent", android.view.SurfaceControl::class.java, android.view.SurfaceControl::class.java,
        )
        val show = txClass.getMethod("show", android.view.SurfaceControl::class.java)

        fun leashOf(locked: Boolean): Any? {
            val token = runCatching { gw.invoke(inst, 0, locked) }.getOrNull() ?: return null
            return runCatching { token.javaClass.getMethod("getLeash").invoke(token) }.getOrNull()
        }

        val lockLeash = leashOf(true)
        val deskLeash = leashOf(false)
        sharedLeash = deskLeash == null && lockLeash != null

        val kept = ArrayList<Mount>(mounts.size)
        for (m in mounts) {
            if (sharedLeash && !m.locked) continue
            val leash = (if (m.locked) lockLeash else deskLeash) ?: lockLeash ?: continue
            runCatching {
                reparent.invoke(tx, m.sc, leash)
                show.invoke(tx, m.sc)
                kept.add(m)
            }.onFailure {
                HookRuntime.log("$TAG 挂载失败（locked=${m.locked}）：${it.message}")
            }
        }
        check(kept.isNotEmpty()) { "全部目标挂载失败" }
        try {
            txClass.getMethod("apply").invoke(tx)
        } catch (t: Throwable) {
            throw IllegalStateException("SurfaceControl Transaction.apply 失败：${t.message}", t)
        }

        if (kept.size != mounts.size) {
            val drop = mounts.filter { it !in kept }
            destroyDroppedMounts(drop)
            mounts.clear()
            mounts.addAll(kept)
        }
        attachedLeashSig = (lockLeash ?: deskLeash)?.toString()?.substringBefore("/@")
        mountAttached = true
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
        val token = gw.invoke(inst, 0, true) ?: gw.invoke(inst, 0, false) ?: return null
        token.javaClass.getMethod("getLeash").invoke(token)?.toString()?.substringBefore("/@")
    }.getOrNull()

    private fun checkLeashFresh(reason: String) {
        if (runningVariant <= 0) return
        val sig = probeLeashSig() ?: return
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

    /**
     * MC 让路统一门控（与 AliveRenderer 同构）：
     * 让路期间任何转场（进 AOD / 出 AOD / resetAlpha）都不得将锁屏份抬回高于当前让路 alpha；
     * 只拦抬升不拦下降，保证 150ms 淡出过渡顺滑。
     */
    private fun effectiveAlpha(a: Float, lockGroup: Boolean): Float {
        val clamped = a.coerceIn(0f, 1f)
        if (!lockGroup || !musicYielded) return clamped
        return kotlin.math.min(clamped, currentLockAlpha)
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
        mountAttached = false
        aodActive = false
        musicYielded = false
        fgPaused = false
        pendingDisplayResize = false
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
        cancelResizeRetry()
        unhookForegroundGate()
        stopInputPoll()
        unregisterGyro()
        unregisterDisplay()
        unregisterScreen()
        runCatching { InfinityFlag.pushRendering(false) }

        val d = display
        val c = context
        val s = scene
        scene = null
        motion = null
        runCatching {
            val es = mounts.firstOrNull()?.eglSurface
            if (d != null && c != null && es != null) {
                EGL14.eglMakeCurrent(d, es, es, c)
            }
            aodExposure.close()
            s?.close()
        }.onFailure {
            HookRuntime.log("$TAG 释放 GL 场景异常：${it.message}")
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
