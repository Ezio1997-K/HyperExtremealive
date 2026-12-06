package com.frederic22.hyperextreme.vivo

import android.app.KeyguardManager
import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.Process
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.Choreographer
import android.view.Display
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.ViewConfiguration
import com.frederic22.hyperextreme.data.AodState
import com.frederic22.hyperextreme.hook.screenoff.PowerKeyBridgeProtocol
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.hypot

/**
 * 独立 `:vivo_wallpaper` 进程的动态壁纸服务（闪卡壁纸 5 款 + 液态壁纸 4 款共用承载）。
 *
 * 稳定性与隔离保证：
 * - 运行在 `android:process=":vivo_wallpaper"`，不注入 SystemUI、不碰现有 3 条壁纸链；
 * - 严格按 `WallpaperService.Engine#getWallpaperFlags()`（API 34+）区分锁屏/桌面双 Engine 归属，
 *   仅由实际承载锁屏的非预览 Engine 发布选区、景深与 AOD 激活态，杜绝双 Engine 互覆；
 * - 所有对外状态广播携带可单调推进的跨进程代际（[advanceGeneration] / [currentGeneration]）与单调序号，并受签名权限 [VivoPresetStore.PERM_VIVO_BRIDGE] 保护；
 * - `onDestroy()` / `onSurfaceDestroyed()` 单向先在主线程停控与注销传感器，再在 GL 线程屏障释放场景与 EGL，彻底消除死锁与无 context 删 GL 资源；
 * - EGL 初始化失败回滚并配对 `eglTerminate()`，绝不以 `check()` 崩溃壁纸进程。
 */
class VivoWallpaperService : WallpaperService() {

    companion object {
        private val sharedGeneration = AtomicLong(System.currentTimeMillis())
        private val activeNonPreviewEngines = AtomicInteger(0)
        private val sharedTouchMapRevision = AtomicLong(0L)
        private val sharedSnapshotSeq = AtomicLong(0L)
        private val sharedDesktopTapSeq = AtomicLong(0L)

        private fun currentGeneration(hint: Long = 0L): Long {
            if (hint <= 0L) return sharedGeneration.get()
            return sharedGeneration.updateAndGet { prev -> maxOf(prev, hint) }
        }

        /** 模块内部（App → `:vivo_wallpaper`）控制广播的发送方权限。 */
        internal fun resolveModuleSenderPermission(): String = VivoPresetStore.PERM_VIVO_BRIDGE

        /** 息屏指纹直解桌面防抖窗口：过滤 AOD → HOME 瞬态 16~50ms `isKeyguardLocked=true` 竞态。 */
        internal const val LOCK_WAKE_CONFIRM_MS = 90L

        /** 隐藏桌面引擎预刷纹理确认窗口：晚于锁屏确认，确保锁屏已真实进入锁屏态并发布有效快照。 */
        internal const val DESKTOP_PREARM_CONFIRM_MS = 140L

        /** 灭屏途中系统仍报 STATE_ON 时，阻止 `onDisplayChanged` 把模式从 0 反向弹回 1/2。 */
        internal fun shouldBlockDisplayBounceWhileSleeping(
            sleeping: Boolean,
            currentMode: Int,
            nextMode: Int,
        ): Boolean = sleeping && currentMode == 0 && nextMode != 0

        /** 仅锁屏纹理从息屏（mode=0）唤醒进入锁屏（mode=1）时走短防抖确认，避免指纹直解闪现纹理。 */
        internal fun shouldDeferLockOnlyWakeFromSleep(
            currentMode: Int,
            nextMode: Int,
            texStyle: Int,
            texScope: Int,
        ): Boolean = currentMode == 0 &&
            nextMode == 1 &&
            texStyle > VivoFlashSpec.TEX_STYLE_NONE &&
            texScope == VivoFlashSpec.TEX_SCOPE_LOCK

        /**
         * `com.android.systemui` → `:vivo_wallpaper` 反向回执/同步广播的发送方权限：
         * 绝不使用 `PERM_VIVO_BRIDGE`（非 `UID 1000` 机型上 SystemUI 不持有该权限），
         * 改用 SystemUI 必定持有的系统权限 `android.permission.STATUS_BAR_SERVICE`。
         */
        internal fun resolveSystemUiSenderPermission(): String = PowerKeyBridgeProtocol.PERM_SYSTEM_UI_BRIDGE

        internal fun isTrustedModuleBridgeSender(
            sentFromUid: Int,
            myUid: Int,
            sentFromPackage: String?,
            modulePackage: String,
        ): Boolean = sentFromUid == myUid || sentFromPackage == modulePackage

        internal fun isTrustedSystemUiBridgeSender(
            sentFromUid: Int,
            sentFromPackage: String?,
            intentSender: String?,
        ): Boolean = sentFromUid == PowerKeyBridgeProtocol.SYSTEM_UID ||
            sentFromUid == 0 ||
            sentFromPackage == PowerKeyBridgeProtocol.SYSTEM_UI_PACKAGE ||
            intentSender == PowerKeyBridgeProtocol.SYSTEM_UI_PACKAGE

        private fun advanceGeneration(hint: Long = 0L): Long {
            val floor = maxOf(hint, System.currentTimeMillis())
            return sharedGeneration.updateAndGet { prev ->
                if (floor > prev) floor else prev + 1L
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        VivoEngineRuntime.prepare(this)
    }

    override fun onCreateEngine(): Engine = VivoEngine()

    private inner class VivoEngine : Engine(), DisplayManager.DisplayListener {

        private val tag = "VIVO_WP"
        private val thread = HandlerThread("he-vivo-wp").apply { start() }
        private var gl: Handler? = Handler(thread.looper)
        private var choreographer: Choreographer? = null

        private var display: EGLDisplay? = null
        private var context: EGLContext? = null
        private var config: EGLConfig? = null
        private var eglSurface: EGLSurface? = null

        @Volatile private var sceneRef: VivoScene? = null
        private var scene: VivoScene? = null
        private var activeTarget: VivoServiceTarget? = null
        private var loadedStamp = Long.MIN_VALUE

        private var screenW = 0
        private var screenH = 0
        private var surfaceReady = false
        private var visible = false
        private var destroyed = false
        private var framePosted = false
        private var dirty = true
        private var currentMode = 2
        private var musicCoverActive = false
        private var sleeping = false
        private var systemFullAodScaling = false
        private var pendingLockWakeConfirm: Runnable? = null
        private var pendingDesktopPreArmConfirm: Runnable? = null
        @Volatile private var seenLockscreenVisibility = false

        private var desktopDownX = 0f
        private var desktopDownY = 0f
        private var desktopDownTime = 0L
        private var desktopDragCancelled = false
        private val desktopTouchSlop by lazy {
            ViewConfiguration.get(this@VivoWallpaperService).scaledTouchSlop.toFloat()
        }

        private var lastDepthAnimating: Boolean? = null
        private val depthSettleCheck = Runnable {
            if (!destroyed) syncDepthAnimatingState(force = false)
        }

        private val powerManager by lazy { getSystemService(PowerManager::class.java) }
        private val keyguardManager by lazy { getSystemService(KeyguardManager::class.java) }
        private val displayManager by lazy { getSystemService(DisplayManager::class.java) }

        /** 模块内部控制广播接收器（`ACTION_VIVO_RELOAD`，发送方持有 `PERM_VIVO_BRIDGE`）。 */
        private val moduleControlReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                if (!isTrustedModuleSender(this)) return
                gl?.post {
                    if (destroyed) return@post
                    if (action == VivoPresetStore.ACTION_VIVO_RELOAD) {
                        reloadConfigIfNeeded(force = true)
                    }
                }
            }
        }

        /**
         * SystemUI → `:vivo_wallpaper` 反向回执/同步广播接收器：
         * 独立以 `STATUS_BAR_SERVICE` 注册（不要求 SystemUI 持有模块自定义 `PERM_VIVO_BRIDGE`），
         * 确保 SystemUI 跑在非 `UID 1000`（如 `UID 10231`）时回执不被 AMS 拦截。
         */
        private val systemUiBridgeReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                if (!isTrustedSystemUiSender(this, intent)) return
                gl?.post {
                    if (destroyed) return@post
                    when (action) {
                        VivoPresetStore.ACTION_VIVO_COEXIST -> {
                            val on = intent.getBooleanExtra(VivoPresetStore.EXTRA_MUSIC_COVER, false)
                            if (musicCoverActive != on) {
                                musicCoverActive = on
                                scene?.setMusicYielded(on)
                                syncDepthAnimatingState(force = false)
                                if (on && currentMode != 2) {
                                    cancelFrame()
                                } else if (!on && visible) {
                                    dirty = true
                                    scheduleFrame()
                                }
                            }
                        }
                        VivoPresetStore.ACTION_VIVO_LIQUID_TAP -> {
                            if (!isLockscreenEngine()) return@post
                            if (!visible || musicCoverActive) return@post
                            if (currentMode == 0 && powerManager?.isInteractive == true) {
                                updateMode(inferMode(), animate = false)
                            }
                            if (currentMode == 0) return@post
                            val x = intent.getFloatExtra(VivoPresetStore.EXTRA_TAP_X, -1f)
                            val y = intent.getFloatExtra(VivoPresetStore.EXTRA_TAP_Y, -1f)
                            val rev = intent.getLongExtra(VivoPresetStore.EXTRA_TAP_REVISION, -1L)
                            val latestRev = sharedTouchMapRevision.get()
                            if (x in 0f..1f && y in 0f..1f && (rev < 0L || latestRev <= 0L || rev == latestRev)) {
                                val sc = scene ?: return@post
                                sc.onTouch(MotionEvent.ACTION_DOWN, x, y)
                                sc.onTouch(MotionEvent.ACTION_UP, x, y)
                                syncDepthAnimatingState(force = true)
                                dirty = true
                                if (surfaceReady) scheduleFrame()
                            }
                        }
                        VivoPresetStore.ACTION_VIVO_SYNC_REQUEST -> {
                            if (isLockscreenEngine()) {
                                val curTarget = activeTarget
                                val curScene = scene
                                if (curTarget != null && curScene != null) {
                                    publishLockscreenSnapshots(curScene, curTarget)
                                } else {
                                    publishDisabledSnapshots()
                                }
                            }
                        }
                    }
                }
            }
        }

        /** 系统生命周期广播接收器（不附带自定义签名权限）。 */
        private val systemReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                gl?.post {
                    if (destroyed) return@post
                    when (action) {
                        Intent.ACTION_SCREEN_OFF -> {
                            sleeping = true
                            cancelWakeConfirms()
                            refreshSystemFullAodScaling()
                            updateMode(0, animate = true)
                            if (!isLockscreenEngine() && isDesktopEngine() && !visible) {
                                renderHiddenUnlockPreArm(arm = false)
                            }
                        }
                        Intent.ACTION_USER_PRESENT -> {
                            sleeping = false
                            cancelWakeConfirms()
                            updateMode(2, animate = true)
                        }
                        Intent.ACTION_SCREEN_ON -> {
                            sleeping = false
                            cancelWakeConfirms()
                            refreshSystemFullAodScaling()
                            handleWakeTransition(animate = true, allowDesktopPreArm = true)
                        }
                    }
                }
            }
        }

        private val frameCallback = Choreographer.FrameCallback { frameTimeNanos ->
            framePosted = false
            if (destroyed || !visible || !surfaceReady) return@FrameCallback
            val d = display ?: return@FrameCallback
            val es = eglSurface ?: return@FrameCallback
            val c = context ?: return@FrameCallback
            val sc = scene ?: return@FrameCallback
            if (!EGL14.eglMakeCurrent(d, es, es, c)) return@FrameCallback
            runCatching {
                sc.drawAt(frameTimeNanos)
                EGL14.eglSwapBuffers(d, es)
                dirty = false
            }.onFailure {
                Log.w(tag, "Vivo render frame error", it)
            }
            syncDepthAnimatingState(force = false)
            if (sc.shouldKeepAnimating() || dirty) {
                scheduleFrame()
            }
        }

        private fun isTrustedModuleSender(receiver: BroadcastReceiver): Boolean {
            if (Build.VERSION.SDK_INT < 34) return true
            val uid = runCatching { receiver.sentFromUid }.getOrDefault(-1)
            val pkg = runCatching { receiver.sentFromPackage }.getOrNull()
            return isTrustedModuleBridgeSender(uid, Process.myUid(), pkg, packageName)
        }

        private fun isTrustedSystemUiSender(receiver: BroadcastReceiver, intent: Intent?): Boolean {
            if (Build.VERSION.SDK_INT < 34) return true
            val uid = runCatching { receiver.sentFromUid }.getOrDefault(-1)
            val pkg = runCatching { receiver.sentFromPackage }.getOrNull()
            val intentSender = intent?.let {
                runCatching { Intent::class.java.getMethod("getSender").invoke(it) as? String }.getOrNull()
            }
            return isTrustedSystemUiBridgeSender(uid, pkg, intentSender)
        }

        private fun isLockscreenEngine(): Boolean {
            if (isPreview) return false
            if (Build.VERSION.SDK_INT >= 34) {
                val flags = runCatching { wallpaperFlags }.getOrDefault(0)
                if (flags != 0) {
                    return (flags and WallpaperManager.FLAG_LOCK) != 0
                }
            }
            return seenLockscreenVisibility || activeNonPreviewEngines.get() <= 1
        }

        private fun isDesktopEngine(): Boolean {
            if (isPreview) return false
            if (Build.VERSION.SDK_INT >= 34) {
                val flags = runCatching { wallpaperFlags }.getOrDefault(0)
                if (flags != 0) {
                    return (flags and WallpaperManager.FLAG_SYSTEM) != 0
                }
            }
            return true
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            if (!isPreview) {
                activeNonPreviewEngines.incrementAndGet()
                advanceGeneration()
            }
            setTouchEventsEnabled(true)
            currentMode = inferMode()
            val moduleControlFilter = IntentFilter(VivoPresetStore.ACTION_VIVO_RELOAD)
            val systemUiFilter = IntentFilter().apply {
                addAction(VivoPresetStore.ACTION_VIVO_COEXIST)
                addAction(VivoPresetStore.ACTION_VIVO_LIQUID_TAP)
                addAction(VivoPresetStore.ACTION_VIVO_SYNC_REQUEST)
            }
            val sysFilter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            runCatching {
                registerReceiver(
                    moduleControlReceiver,
                    moduleControlFilter,
                    resolveModuleSenderPermission(),
                    null,
                    Context.RECEIVER_EXPORTED,
                )
            }.onFailure { Log.e(tag, "Failed to register moduleControlReceiver", it) }
            runCatching {
                registerReceiver(
                    systemUiBridgeReceiver,
                    systemUiFilter,
                    resolveSystemUiSenderPermission(),
                    null,
                    Context.RECEIVER_EXPORTED,
                )
            }.onFailure { Log.e(tag, "Failed to register systemUiBridgeReceiver", it) }
            runCatching {
                registerReceiver(systemReceiver, sysFilter, Context.RECEIVER_EXPORTED)
            }.onFailure { Log.e(tag, "Failed to register systemReceiver", it) }
            runCatching {
                displayManager?.registerDisplayListener(this, gl)
            }
            gl?.post {
                choreographer = Choreographer.getInstance()
                if (!isPreview) {
                    VivoPresetStore.requestSystemUiCoexistState(this@VivoWallpaperService)
                }
            }
        }

        override fun onTouchEvent(event: MotionEvent?) {
            val e = event ?: return
            val action = e.actionMasked
            if (action != MotionEvent.ACTION_DOWN &&
                action != MotionEvent.ACTION_MOVE &&
                action != MotionEvent.ACTION_UP &&
                action != MotionEvent.ACTION_CANCEL
            ) return
            // 主线程仅拷贝原始坐标与时间戳，在 GL 线程使用当前成对 screenW/screenH 归一化
            val rawX = e.x
            val rawY = e.y
            val downTime = e.downTime
            val eventTime = e.eventTime
            gl?.post {
                if (destroyed || !visible || currentMode == 0 || (musicCoverActive && currentMode != 2)) return@post
                val w = screenW
                val h = screenH
                if (w <= 0 || h <= 0) return@post
                val sc = scene ?: return@post
                val tgt = activeTarget
                // 「仅锁屏」静态桌面分支不响应桌面点击，跳过无意义的 dirty / scheduleFrame 空重绘
                if (currentMode == 2 && tgt?.applyScope == VivoFlashSpec.APPLY_SCOPE_LOCK_ONLY) {
                    return@post
                }
                val nx = (rawX / w.toFloat()).coerceIn(0f, 1f)
                val ny = (rawY / h.toFloat()).coerceIn(0f, 1f)
                if (isDesktopEngine() &&
                    currentMode == 2 &&
                    tgt?.family == VivoFlashSpec.FAMILY_LIQUID &&
                    tgt.applyScope != VivoFlashSpec.APPLY_SCOPE_LOCK_ONLY
                ) {
                    when (action) {
                        MotionEvent.ACTION_DOWN -> {
                            desktopDownX = rawX
                            desktopDownY = rawY
                            desktopDownTime = downTime
                            desktopDragCancelled = false
                            val hit = sc.hitLiquidRegion(nx, ny)
                            VivoPresetStore.notifySystemUiDesktopTap(
                                ctx = this@VivoWallpaperService,
                                suppress = hit,
                                downTime = downTime,
                                eventTime = eventTime,
                                tapSeq = sharedDesktopTapSeq.incrementAndGet(),
                                processGen = currentGeneration(tgt.targetGen),
                                seq = sharedSnapshotSeq.incrementAndGet(),
                            )
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (!desktopDragCancelled && hypot(rawX - desktopDownX, rawY - desktopDownY) > desktopTouchSlop) {
                                desktopDragCancelled = true
                                VivoPresetStore.notifySystemUiDesktopTap(
                                    ctx = this@VivoWallpaperService,
                                    suppress = false,
                                    downTime = desktopDownTime,
                                    eventTime = eventTime,
                                    tapSeq = sharedDesktopTapSeq.incrementAndGet(),
                                    processGen = currentGeneration(tgt.targetGen),
                                    seq = sharedSnapshotSeq.incrementAndGet(),
                                )
                            }
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            desktopDragCancelled = true
                            VivoPresetStore.notifySystemUiDesktopTap(
                                ctx = this@VivoWallpaperService,
                                suppress = false,
                                downTime = desktopDownTime,
                                eventTime = eventTime,
                                tapSeq = sharedDesktopTapSeq.incrementAndGet(),
                                processGen = currentGeneration(tgt.targetGen),
                                seq = sharedSnapshotSeq.incrementAndGet(),
                            )
                        }
                    }
                }
                sc.onTouch(action, nx, ny)
                syncDepthAnimatingState(force = false)
                if (surfaceReady) {
                    dirty = true
                    scheduleFrame()
                }
            }
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            gl?.post {
                if (destroyed) return@post
                if (!initEglIfNeeded()) {
                    surfaceReady = false
                    cancelFrame()
                    return@post
                }
                createWindowSurface(holder)
            }
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            gl?.post {
                if (destroyed) return@post
                val sizeChanged = width != screenW || height != screenH
                screenW = width
                screenH = height
                if (!initEglIfNeeded()) {
                    surfaceReady = false
                    cancelFrame()
                    return@post
                }
                if (eglSurface == null || sizeChanged) {
                    if (sizeChanged && scene != null && eglSurface != null) {
                        val d = display
                        val es = eglSurface
                        val c = context
                        if (d != null && es != null && c != null && EGL14.eglMakeCurrent(d, es, es, c)) {
                            closeScene()
                        }
                    }
                    createWindowSurface(holder)
                }
                surfaceReady = eglSurface != null && width > 0 && height > 0
                if (surfaceReady) {
                    reloadConfigIfNeeded(force = sizeChanged || scene == null)
                    dirty = true
                    if (visible) scheduleFrame()
                } else {
                    cancelFrame()
                }
            }
        }

        override fun onSurfaceRedrawNeeded(holder: SurfaceHolder) {
            super.onSurfaceRedrawNeeded(holder)
            gl?.post {
                if (destroyed || !surfaceReady) return@post
                dirty = true
                if (visible) scheduleFrame()
            }
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            // 先在主线程单向停止控制器与传感器，再在 GL 线程屏障内释放场景与销毁 Surface（无死锁、无游离 GL 删资源）
            sceneRef?.prepareStopOnMain()
            val barrier = CountDownLatch(1)
            val posted = gl?.post {
                surfaceReady = false
                cancelFrame()
                cancelWakeConfirms()
                gl?.removeCallbacks(depthSettleCheck)
                val d = display
                val es = eglSurface
                val c = context
                if (d != null && es != null && c != null && EGL14.eglMakeCurrent(d, es, es, c)) {
                    closeScene()
                } else {
                    scene = null
                    sceneRef = null
                }
                destroyWindowSurface()
                barrier.countDown()
            } == true
            if (posted) {
                runCatching { barrier.await(2, TimeUnit.SECONDS) }
            }
            super.onSurfaceDestroyed(holder)
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            if (visible && !isPreview && keyguardManager?.isKeyguardLocked == true) {
                seenLockscreenVisibility = true
            }
            gl?.post {
                if (destroyed) return@post
                this.visible = visible
                if (visible) {
                    if (!isLockscreenEngine() && isDesktopEngine()) {
                        cancelWakeConfirms()
                    }
                    refreshSystemFullAodScaling(syncTouchAndDepth = true)
                    val nextMode = inferMode()
                    val tgt = activeTarget
                    if (!shouldBlockDisplayBounceWhileSleeping(sleeping, currentMode, nextMode) && nextMode != currentMode) {
                        if (tgt != null &&
                            isLockscreenEngine() &&
                            shouldDeferLockOnlyWakeFromSleep(currentMode, nextMode, tgt.texStyle, tgt.texScope)
                        ) {
                            scheduleLockWakeConfirm(animate = true)
                        } else {
                            currentMode = nextMode
                            scene?.setMode(nextMode, false)
                        }
                    }
                    reloadConfigIfNeeded(force = false)
                    scene?.setVisible(true)
                    syncDepthAnimatingState(force = true)
                    dirty = true
                    if (surfaceReady && !(musicCoverActive && currentMode != 2)) scheduleFrame()
                } else {
                    if (isLockscreenEngine()) {
                        cancelWakeConfirms()
                    }
                    cancelFrame()
                    scene?.setVisible(false)
                    syncDepthAnimatingState(force = false)
                }
            }
        }

        override fun onCommand(
            action: String?,
            x: Int,
            y: Int,
            z: Int,
            extras: Bundle?,
            resultRequested: Boolean,
        ): Bundle? {
            if ("android.wallpaper.goingtosleep" == action) {
                gl?.post {
                    if (!destroyed) {
                        sleeping = true
                        cancelWakeConfirms()
                        refreshSystemFullAodScaling()
                        updateMode(0, animate = true)
                    }
                }
            } else if ("android.wallpaper.wakingup" == action) {
                gl?.post {
                    if (!destroyed) {
                        sleeping = false
                        cancelWakeConfirms()
                        refreshSystemFullAodScaling()
                        handleWakeTransition(animate = true, allowDesktopPreArm = false)
                    }
                }
            }
            return super.onCommand(action, x, y, z, extras, resultRequested)
        }

        @Suppress("unused")
        fun onAmbientModeChanged(inAmbientMode: Boolean, animationDuration: Long) {
            gl?.post {
                if (destroyed) return@post
                if (inAmbientMode) {
                    sleeping = true
                    cancelWakeConfirms()
                    refreshSystemFullAodScaling()
                    updateMode(0, animate = animationDuration > 0L)
                } else if (powerManager?.isInteractive == true) {
                    sleeping = false
                    cancelWakeConfirms()
                    refreshSystemFullAodScaling()
                    handleWakeTransition(animate = animationDuration > 0L, allowDesktopPreArm = false)
                }
            }
        }

        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            gl?.post {
                if (destroyed) return@post
                val next = inferMode()
                if (shouldBlockDisplayBounceWhileSleeping(sleeping, currentMode, next)) {
                    return@post
                }
                val tgt = activeTarget
                if (tgt != null && shouldDeferLockOnlyWakeFromSleep(currentMode, next, tgt.texStyle, tgt.texScope)) {
                    if (isLockscreenEngine()) {
                        scheduleLockWakeConfirm(animate = true)
                    }
                    return@post
                }
                if (next != currentMode) {
                    updateMode(next, animate = true)
                }
            }
        }

        override fun onDestroy() {
            runCatching { unregisterReceiver(moduleControlReceiver) }
            runCatching { unregisterReceiver(systemUiBridgeReceiver) }
            runCatching { unregisterReceiver(systemReceiver) }
            runCatching { displayManager?.unregisterDisplayListener(this) }
            // 单向销毁协议：先在主线程停控并注销传感器，再阻塞等 GL 线程释放场景与 EGL，彻底消除 AB-BA 死锁
            sceneRef?.prepareStopOnMain()
            val wasLockOwner = isLockscreenEngine()
            val done = CountDownLatch(1)
            val posted = gl?.post {
                destroyed = true
                visible = false
                surfaceReady = false
                cancelFrame()
                cancelWakeConfirms()
                gl?.removeCallbacks(depthSettleCheck)
                if (!isPreview) {
                    val remaining = activeNonPreviewEngines.decrementAndGet().coerceAtLeast(0)
                    if (remaining == 0) activeNonPreviewEngines.set(0)
                    if (wasLockOwner || remaining == 0) {
                        sharedTouchMapRevision.set(0L)
                        publishDisabledSnapshots()
                    }
                }
                val d = display
                val es = eglSurface
                val c = context
                if (d != null && es != null && c != null && EGL14.eglMakeCurrent(d, es, es, c)) {
                    closeScene()
                } else {
                    scene = null
                    sceneRef = null
                }
                destroyEgl()
                done.countDown()
            } == true
            if (posted) {
                runCatching { done.await(3, TimeUnit.SECONDS) }
            }
            gl = null
            thread.quitSafely()
            super.onDestroy()
        }

        private fun cancelWakeConfirms() {
            pendingLockWakeConfirm?.let { gl?.removeCallbacks(it) }
            pendingLockWakeConfirm = null
            pendingDesktopPreArmConfirm?.let { gl?.removeCallbacks(it) }
            pendingDesktopPreArmConfirm = null
        }

        private fun refreshSystemFullAodScaling(syncTouchAndDepth: Boolean = false) {
            val fullAod = AodState.enabled(this@VivoWallpaperService) &&
                AodState.fullScreen(this@VivoWallpaperService)
            val changed = fullAod != systemFullAodScaling
            systemFullAodScaling = fullAod
            scene?.setSystemFullAodScaling(fullAod)
            if (changed && syncTouchAndDepth && isLockscreenEngine()) {
                val curTarget = activeTarget
                val curScene = scene
                if (curTarget != null && curScene != null) {
                    publishLockscreenSnapshots(curScene, curTarget)
                }
            }
        }

        private fun handleWakeTransition(animate: Boolean, allowDesktopPreArm: Boolean) {
            val locked = keyguardManager?.isKeyguardLocked == true
            val next = if (locked) 1 else 2
            val tgt = activeTarget
            if (tgt != null && shouldDeferLockOnlyWakeFromSleep(currentMode, next, tgt.texStyle, tgt.texScope)) {
                if (isLockscreenEngine()) {
                    scheduleLockWakeConfirm(animate)
                } else if (allowDesktopPreArm && isDesktopEngine() && !visible) {
                    scheduleDesktopPreArmConfirm()
                }
                return
            }
            updateMode(next, animate = animate)
            if (allowDesktopPreArm && next == 1 && !isLockscreenEngine() && isDesktopEngine() && !visible) {
                scheduleDesktopPreArmConfirm()
            }
        }

        private fun scheduleLockWakeConfirm(animate: Boolean) {
            pendingLockWakeConfirm?.let { gl?.removeCallbacks(it) }
            val task = Runnable {
                pendingLockWakeConfirm = null
                if (destroyed || sleeping || powerManager?.isInteractive != true) return@Runnable
                val next = if (keyguardManager?.isKeyguardLocked == true) 1 else 2
                updateMode(next, animate = animate && next == 1)
            }
            pendingLockWakeConfirm = task
            gl?.postDelayed(task, LOCK_WAKE_CONFIRM_MS)
        }

        private fun scheduleDesktopPreArmConfirm() {
            if (isLockscreenEngine() || !isDesktopEngine() || visible) return
            pendingDesktopPreArmConfirm?.let { gl?.removeCallbacks(it) }
            val task = Runnable {
                pendingDesktopPreArmConfirm = null
                if (destroyed || visible || sleeping || powerManager?.isInteractive != true) return@Runnable
                if (keyguardManager?.isKeyguardLocked == true) {
                    renderHiddenUnlockPreArm(arm = true)
                }
            }
            pendingDesktopPreArmConfirm = task
            gl?.postDelayed(task, DESKTOP_PREARM_CONFIRM_MS)
        }

        private fun inferMode(): Int {
            val dState = runCatching {
                displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.state
            }.getOrNull() ?: Display.STATE_ON
            val interactive = powerManager?.isInteractive ?: true
            return when {
                !interactive ||
                    dState == Display.STATE_OFF ||
                    dState == Display.STATE_DOZE ||
                    dState == Display.STATE_DOZE_SUSPEND -> 0
                keyguardManager?.isKeyguardLocked == true -> 1
                else -> 2
            }
        }

        private fun updateMode(nextMode: Int, animate: Boolean) {
            if (currentMode == nextMode) return
            currentMode = nextMode
            if (musicCoverActive && nextMode != 2) {
                cancelFrame()
                scene?.setMode(nextMode, false)
                syncDepthAnimatingState(force = false)
                return
            }
            scene?.setMode(nextMode, animate)
            syncDepthAnimatingState(force = nextMode == 1)
            if (visible && surfaceReady) {
                dirty = true
                scheduleFrame()
            }
        }

        private fun renderHiddenUnlockPreArm(arm: Boolean) {
            if (destroyed || visible || !surfaceReady) return
            val tgt = activeTarget ?: return
            if (tgt.texStyle <= VivoFlashSpec.TEX_STYLE_NONE || tgt.texScope != VivoFlashSpec.TEX_SCOPE_LOCK) return
            val d = display ?: return
            val es = eglSurface ?: return
            val c = context ?: return
            val sc = scene ?: return
            if (!EGL14.eglMakeCurrent(d, es, es, c)) return
            runCatching {
                val now = System.nanoTime()
                val drew = if (arm) {
                    sc.preArmUnlockDissolve(now)
                } else {
                    sc.clearUnlockDissolvePreArm(now)
                }
                if (drew) {
                    EGL14.eglSwapBuffers(d, es)
                }
            }.onFailure {
                Log.w(tag, "Vivo hidden unlock pre-arm failed (arm=$arm)", it)
            }
        }

        private fun publishLockscreenSnapshots(created: VivoScene, target: VivoServiceTarget) {
            if (!isLockscreenEngine()) return
            val gen = advanceGeneration(target.targetGen)
            val aodSeq = sharedSnapshotSeq.incrementAndGet()
            VivoPresetStore.notifySystemUiAodConfig(
                ctx = this@VivoWallpaperService,
                active = true,
                aodBrightness = target.aodBrightness,
                processGen = gen,
                seq = aodSeq,
            )
            val rev = sharedTouchMapRevision.incrementAndGet()
            val map = if (target.family == VivoFlashSpec.FAMILY_LIQUID) {
                runCatching { created.buildTouchMap() }.getOrNull()
            } else {
                null
            }
            VivoPresetStore.notifySystemUiTouchMap(
                ctx = this@VivoWallpaperService,
                map = map,
                revision = rev,
                processGen = gen,
                seq = sharedSnapshotSeq.incrementAndGet(),
            )
            publishDepthState(target, created.isLiquidAnimating())
        }

        private fun publishDisabledSnapshots() {
            if (isPreview) return
            val gen = advanceGeneration()
            VivoPresetStore.notifySystemUiAodConfig(
                ctx = this@VivoWallpaperService,
                active = false,
                aodBrightness = 0f,
                processGen = gen,
                seq = sharedSnapshotSeq.incrementAndGet(),
            )
            VivoPresetStore.notifySystemUiTouchMap(
                ctx = this@VivoWallpaperService,
                map = null,
                revision = sharedTouchMapRevision.incrementAndGet(),
                processGen = gen,
                seq = sharedSnapshotSeq.incrementAndGet(),
            )
            VivoPresetStore.notifySystemUiDesktopTap(
                ctx = this@VivoWallpaperService,
                suppress = false,
                downTime = 0L,
                eventTime = 0L,
                tapSeq = sharedDesktopTapSeq.incrementAndGet(),
                processGen = gen,
                seq = sharedSnapshotSeq.incrementAndGet(),
            )
            VivoPresetStore.notifySystemUiLiquidDepth(
                ctx = this@VivoWallpaperService,
                active = false,
                processGen = gen,
                seq = sharedSnapshotSeq.incrementAndGet(),
            )
        }

        private fun publishDepthState(target: VivoServiceTarget?, animating: Boolean) {
            if (!isLockscreenEngine()) return
            val gen = currentGeneration(target?.targetGen ?: 0L)
            val depthFile = target?.depthSubjectPath?.takeIf { it.isNotEmpty() }?.let { File(it) }
            val active = target != null &&
                target.family == VivoFlashSpec.FAMILY_LIQUID &&
                target.depthEnabled &&
                depthFile != null &&
                depthFile.isFile &&
                depthFile.length() > 0L
            lastDepthAnimating = animating
            val seq = sharedSnapshotSeq.incrementAndGet()
            if (!active) {
                VivoPresetStore.notifySystemUiLiquidDepth(
                    ctx = this@VivoWallpaperService,
                    active = false,
                    processGen = gen,
                    seq = seq,
                )
                return
            }
            val t = target
            val stamp = depthFile.lastModified() xor t.stamp
            VivoPresetStore.notifySystemUiLiquidDepth(
                ctx = this@VivoWallpaperService,
                active = true,
                presetId = t.presetId,
                stamp = stamp,
                area = t.area,
                cropX = t.cropX,
                cropY = t.cropY,
                cropZoom = t.cropZoom,
                wallpaperZoom = t.wallpaperZoom && !systemFullAodScaling,
                animating = animating,
                processGen = gen,
                seq = seq,
            )
            gl?.removeCallbacks(depthSettleCheck)
            if (animating) {
                gl?.postDelayed(depthSettleCheck, 5150L)
            }
        }

        private fun syncDepthAnimatingState(force: Boolean) {
            if (!isLockscreenEngine()) return
            val t = activeTarget ?: return
            if (t.family != VivoFlashSpec.FAMILY_LIQUID || !t.depthEnabled || t.depthSubjectPath.isEmpty()) return
            val animating = scene?.isLiquidAnimating() == true
            if (!force && lastDepthAnimating == animating) return
            publishDepthState(t, animating)
        }

        private fun reloadConfigIfNeeded(force: Boolean) {
            if (!surfaceReady || screenW <= 0 || screenH <= 0) return
            val stamp = VivoPresetStore.targetStamp(this@VivoWallpaperService)
            if (!force && stamp == loadedStamp && scene != null) return
            val next = VivoPresetStore.readServiceTarget(this@VivoWallpaperService) ?: VivoServiceTarget()
            loadedStamp = stamp

            val cur = activeTarget
            val existing = scene
            if (!force && existing != null && cur != null && cur.sameScene(next)) {
                runCatching {
                    val touchMapDirty = next.family == VivoFlashSpec.FAMILY_LIQUID &&
                        (!cur.sameCrop(next) || cur.wallpaperZoom != next.wallpaperZoom)
                    val depthDirty = next.family == VivoFlashSpec.FAMILY_LIQUID &&
                        (cur.depthSubjectPath != next.depthSubjectPath ||
                            cur.depthEnabled != next.depthEnabled ||
                            !cur.sameCrop(next) ||
                            cur.wallpaperZoom != next.wallpaperZoom ||
                            cur.area != next.area)
                    val aodBrightDirty = kotlin.math.abs(cur.aodBrightness - next.aodBrightness) > 0.005f
                    existing.updateTuning(next)
                    activeTarget = next
                    advanceGeneration(next.targetGen)
                    if (isLockscreenEngine()) {
                        if (touchMapDirty) {
                            publishLockscreenSnapshots(existing, next)
                        } else {
                            if (aodBrightDirty) {
                                VivoPresetStore.notifySystemUiAodConfig(
                                    ctx = this@VivoWallpaperService,
                                    active = true,
                                    aodBrightness = next.aodBrightness,
                                    processGen = currentGeneration(next.targetGen),
                                    seq = sharedSnapshotSeq.incrementAndGet(),
                                )
                            }
                            if (depthDirty) {
                                publishDepthState(next, existing.isLiquidAnimating())
                            }
                        }
                    }
                    dirty = true
                    if (visible) scheduleFrame()
                }.onFailure {
                    Log.w(tag, "Live tuning update failed, rebuilding scene", it)
                    rebuildScene(next)
                }
                return
            }
            rebuildScene(next)
        }

        private fun rebuildScene(next: VivoServiceTarget) {
            val d = display ?: return
            val es = eglSurface ?: return
            val c = context ?: return
            if (!EGL14.eglMakeCurrent(d, es, es, c)) return
            closeScene()
            runCatching {
                val runtime = VivoEngineRuntime.prepare(this@VivoWallpaperService).get(20, TimeUnit.SECONDS)
                val onInvalidate = Runnable {
                    gl?.post {
                        if (!destroyed && visible && surfaceReady) {
                            dirty = true
                            scheduleFrame()
                        }
                    }
                }
                val lockEngine = isLockscreenEngine()
                val pureDesktopStatic = !lockEngine &&
                    isDesktopEngine() &&
                    next.applyScope == VivoFlashSpec.APPLY_SCOPE_LOCK_ONLY
                val created: VivoScene = when {
                    pureDesktopStatic -> VivoGlassDesktopScene(
                        runtime, next, screenW, screenH, currentMode, onInvalidate,
                    )
                    next.family == VivoFlashSpec.FAMILY_LIQUID -> VivoLiquidScene(
                        runtime, next, screenW, screenH, currentMode, lockEngine, onInvalidate,
                    )
                    else -> VivoFlashScene(
                        this@VivoWallpaperService, runtime, next, screenW, screenH, currentMode, lockEngine, onInvalidate,
                    )
                }
                scene = created
                sceneRef = created
                activeTarget = next
                systemFullAodScaling = AodState.enabled(this@VivoWallpaperService) &&
                    AodState.fullScreen(this@VivoWallpaperService)
                created.setSystemFullAodScaling(systemFullAodScaling)
                created.setMusicYielded(musicCoverActive)
                created.setVisible(visible)
                if (isLockscreenEngine()) {
                    publishLockscreenSnapshots(created, next)
                }
                dirty = true
                if (visible && !(musicCoverActive && currentMode != 2)) scheduleFrame()
            }.onFailure {
                Log.e(tag, "Failed to initialize Vivo scene family=${next.family}", it)
                scene = null
                sceneRef = null
                activeTarget = null
                cancelFrame()
                if (isLockscreenEngine()) {
                    publishDisabledSnapshots()
                }
            }
        }

        private fun closeScene() {
            scene?.let { runCatching { it.close() } }
            scene = null
            sceneRef = null
        }

        private fun initEglIfNeeded(): Boolean {
            if (display != null && context != null && config != null) return true
            var d: EGLDisplay? = null
            var initialized = false
            var ctx: EGLContext? = null
            try {
                d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                if (d == null || d == EGL14.EGL_NO_DISPLAY) {
                    Log.e(tag, "eglGetDisplay failed")
                    return false
                }
                val ver = IntArray(2)
                if (!EGL14.eglInitialize(d, ver, 0, ver, 1)) {
                    Log.e(tag, "eglInitialize failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
                    return false
                }
                initialized = true
                val attrs = intArrayOf(
                    EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_DEPTH_SIZE, 16,
                    EGL14.EGL_NONE,
                )
                val configs = arrayOfNulls<EGLConfig>(1)
                val num = IntArray(1)
                if (!EGL14.eglChooseConfig(d, attrs, 0, configs, 0, 1, num, 0) || num[0] <= 0 || configs[0] == null) {
                    Log.e(tag, "eglChooseConfig failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
                    EGL14.eglTerminate(d)
                    return false
                }
                val cfg = configs[0]!!
                ctx = EGL14.eglCreateContext(
                    d,
                    cfg,
                    EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE),
                    0,
                )
                if (ctx == null || ctx == EGL14.EGL_NO_CONTEXT) {
                    Log.e(tag, "eglCreateContext failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
                    EGL14.eglTerminate(d)
                    return false
                }
                display = d
                config = cfg
                context = ctx
                return true
            } catch (t: Throwable) {
                Log.e(tag, "EGL initialization error", t)
                if (d != null && d != EGL14.EGL_NO_DISPLAY) {
                    if (ctx != null && ctx != EGL14.EGL_NO_CONTEXT) {
                        runCatching { EGL14.eglDestroyContext(d, ctx) }
                    }
                    if (initialized) {
                        runCatching { EGL14.eglTerminate(d) }
                    }
                }
                display = null
                config = null
                context = null
                return false
            }
        }

        private fun createWindowSurface(holder: SurfaceHolder) {
            destroyWindowSurface()
            val d = display ?: return
            val cfg = config ?: return
            val surface = holder.surface
            if (surface == null || !surface.isValid) return
            val es = EGL14.eglCreateWindowSurface(
                d,
                cfg,
                surface,
                intArrayOf(EGL14.EGL_NONE),
                0,
            )
            if (es == null || es == EGL14.EGL_NO_SURFACE) return
            eglSurface = es
        }

        private fun destroyWindowSurface() {
            val d = display
            val es = eglSurface
            if (d != null) {
                EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (es != null && es != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(d, es)
                }
            }
            eglSurface = null
        }

        private fun destroyEgl() {
            destroyWindowSurface()
            val d = display
            val c = context
            if (d != null) {
                if (c != null && c != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(d, c)
                }
                EGL14.eglTerminate(d)
            }
            display = null
            context = null
            config = null
        }

        private fun scheduleFrame() {
            if (framePosted || destroyed || !visible || !surfaceReady) return
            val ch = choreographer ?: return
            framePosted = true
            ch.postFrameCallback(frameCallback)
        }

        private fun cancelFrame() {
            if (!framePosted) return
            choreographer?.removeFrameCallback(frameCallback)
            framePosted = false
        }
    }
}
