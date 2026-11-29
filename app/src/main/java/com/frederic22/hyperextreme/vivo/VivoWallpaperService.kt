package com.frederic22.hyperextreme.vivo

import android.app.KeyguardManager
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
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.Choreographer
import android.view.Display
import android.view.SurfaceHolder
import java.util.concurrent.TimeUnit

/**
 * 独立 `:vivo_wallpaper` 进程的动态壁纸服务（Stage 2A：闪卡壁纸全量 5 款；Stage 2B 复用接入液态壁纸）。
 *
 * 严格遵循独立进程与零污染原则：
 * - 运行在 `android:process=":vivo_wallpaper"`，不注入 SystemUI、不碰现有 3 条壁纸链；
 * - 不可见时绝不 `eglSwapBuffers`，并自动注销陀螺仪监听；
 * - 接收 SystemUI 侧 `Coexist` 音乐锁屏广播（[VivoPresetStore.ACTION_VIVO_COEXIST]），
 *   音乐锁屏激活期间暂停传感器与动画，退出或解锁立即恢复。
 */
class VivoWallpaperService : WallpaperService() {

    override fun onCreate() {
        super.onCreate()
        // 提前在后台线程准备隔离运行时，缩短首帧启动时间
        VivoEngineRuntime.prepare(this)
    }

    override fun onCreateEngine(): Engine = VivoFlashEngine()

    private inner class VivoFlashEngine : Engine(), DisplayManager.DisplayListener {

        private val tag = "VIVO_WP"
        private val thread = HandlerThread("he-vivo-wp").apply { start() }
        private var gl: Handler? = Handler(thread.looper)
        private var choreographer: Choreographer? = null

        private var display: EGLDisplay? = null
        private var context: EGLContext? = null
        private var config: EGLConfig? = null
        private var eglSurface: EGLSurface? = null

        private var scene: VivoFlashScene? = null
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

        private val powerManager by lazy { getSystemService(PowerManager::class.java) }
        private val keyguardManager by lazy { getSystemService(KeyguardManager::class.java) }
        private val displayManager by lazy { getSystemService(DisplayManager::class.java) }

        private val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                gl?.post {
                    if (destroyed) return@post
                    when (action) {
                        VivoPresetStore.ACTION_VIVO_RELOAD -> {
                            reloadConfigIfNeeded(force = true)
                        }
                        VivoPresetStore.ACTION_VIVO_COEXIST -> {
                            val on = intent.getBooleanExtra(VivoPresetStore.EXTRA_MUSIC_COVER, false)
                            if (musicCoverActive != on) {
                                musicCoverActive = on
                                scene?.setMusicYielded(on)
                                if (!on && visible) {
                                    dirty = true
                                    scheduleFrame()
                                }
                            }
                        }
                        Intent.ACTION_SCREEN_OFF -> updateMode(0, animate = true)
                        Intent.ACTION_USER_PRESENT -> updateMode(2, animate = true)
                        Intent.ACTION_SCREEN_ON -> {
                            val next = if (keyguardManager?.isKeyguardLocked == true) 1 else 2
                            updateMode(next, animate = true)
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
            if (sc.shouldKeepAnimating() || dirty) {
                scheduleFrame()
            }
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            currentMode = inferMode()
            val filter = IntentFilter().apply {
                addAction(VivoPresetStore.ACTION_VIVO_RELOAD)
                addAction(VivoPresetStore.ACTION_VIVO_COEXIST)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            runCatching {
                registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            }
            runCatching {
                displayManager?.registerDisplayListener(this, gl)
            }
            gl?.post { choreographer = Choreographer.getInstance() }
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            gl?.post {
                if (destroyed) return@post
                initEglIfNeeded()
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
                initEglIfNeeded()
                if (eglSurface == null || sizeChanged) {
                    createWindowSurface(holder)
                }
                surfaceReady = eglSurface != null && width > 0 && height > 0
                if (surfaceReady) {
                    reloadConfigIfNeeded(force = sizeChanged || scene == null)
                    dirty = true
                    if (visible) scheduleFrame()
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
            gl?.post {
                surfaceReady = false
                cancelFrame()
                scene?.setVisible(false)
                destroyWindowSurface()
            }
            super.onSurfaceDestroyed(holder)
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            gl?.post {
                if (destroyed) return@post
                this.visible = visible
                if (visible) {
                    val nextMode = inferMode()
                    if (nextMode != currentMode) {
                        currentMode = nextMode
                        scene?.setMode(nextMode, false)
                    }
                    reloadConfigIfNeeded(force = false)
                    scene?.setVisible(true)
                    dirty = true
                    if (surfaceReady) scheduleFrame()
                } else {
                    cancelFrame()
                    scene?.setVisible(false)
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
                gl?.post { if (!destroyed) updateMode(0, animate = true) }
            } else if ("android.wallpaper.wakingup" == action) {
                gl?.post {
                    if (!destroyed) {
                        val next = if (keyguardManager?.isKeyguardLocked == true) 1 else 2
                        updateMode(next, animate = true)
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
                    updateMode(0, animate = animationDuration > 0L)
                } else if (powerManager?.isInteractive == true) {
                    val next = if (keyguardManager?.isKeyguardLocked == true) 1 else 2
                    updateMode(next, animate = animationDuration > 0L)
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
                if (next != currentMode) {
                    updateMode(next, animate = true)
                }
            }
        }

        override fun onDestroy() {
            runCatching { unregisterReceiver(receiver) }
            runCatching { displayManager?.unregisterDisplayListener(this) }
            val done = java.util.concurrent.CountDownLatch(1)
            gl?.post {
                destroyed = true
                visible = false
                surfaceReady = false
                cancelFrame()
                closeScene()
                destroyEgl()
                done.countDown()
            }
            runCatching { done.await(3, TimeUnit.SECONDS) }
            gl = null
            thread.quitSafely()
            super.onDestroy()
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
                // 音乐锁屏让路期间进入 AOD / 锁屏：静默同步状态、停止挂帧，避免干扰系统原生息屏压暗
                cancelFrame()
                scene?.setMode(nextMode, false)
                return
            }
            scene?.setMode(nextMode, animate)
            if (visible && surfaceReady) {
                dirty = true
                scheduleFrame()
            }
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
                    existing.updateTuning(next)
                    activeTarget = next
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
                val created = VivoFlashScene(
                    this@VivoWallpaperService,
                    runtime,
                    next,
                    screenW,
                    screenH,
                    currentMode,
                ) {
                    gl?.post {
                        if (!destroyed && visible && surfaceReady) {
                            dirty = true
                            scheduleFrame()
                        }
                    }
                }
                scene = created
                activeTarget = next
                created.setMusicYielded(musicCoverActive)
                created.setVisible(visible)
                dirty = true
                if (visible) scheduleFrame()
            }.onFailure {
                Log.e(tag, "Failed to initialize VivoFlashScene", it)
            }
        }

        private fun closeScene() {
            scene?.let { runCatching { it.close() } }
            scene = null
        }

        private fun initEglIfNeeded() {
            if (display != null && context != null && config != null) return
            val d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(d != null && d != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
            val ver = IntArray(2)
            check(EGL14.eglInitialize(d, ver, 0, ver, 1)) { "eglInitialize failed" }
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
            check(EGL14.eglChooseConfig(d, attrs, 0, configs, 0, 1, num, 0) && num[0] > 0) {
                "eglChooseConfig failed"
            }
            val cfg = configs[0]!!
            val ctx = EGL14.eglCreateContext(
                d,
                cfg,
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE),
                0,
            )
            check(ctx != null && ctx != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
            display = d
            config = cfg
            context = ctx
        }

        private fun createWindowSurface(holder: SurfaceHolder) {
            destroyWindowSurface()
            val d = display ?: return
            val cfg = config ?: return
            val c = context ?: return
            val es = VivoColorSpace.window(d, cfg, holder.surface)
            if (es != null && es != EGL14.EGL_NO_SURFACE) {
                eglSurface = es
                EGL14.eglMakeCurrent(d, es, es, c)
            }
        }

        private fun destroyWindowSurface() {
            val d = display ?: return
            EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            eglSurface?.let { EGL14.eglDestroySurface(d, it) }
            eglSurface = null
        }

        private fun destroyEgl() {
            destroyWindowSurface()
            val d = display
            context?.let { c -> if (d != null) EGL14.eglDestroyContext(d, c) }
            if (d != null) EGL14.eglTerminate(d)
            context = null
            config = null
            display = null
        }

        private fun scheduleFrame() {
            if (framePosted || destroyed || !visible || !surfaceReady) return
            val ch = choreographer ?: return
            framePosted = true
            ch.postFrameCallback(frameCallback)
        }

        private fun cancelFrame() {
            if (!framePosted) return
            framePosted = false
            choreographer?.removeFrameCallback(frameCallback)
        }
    }
}
