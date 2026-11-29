package com.frederic22.hyperextreme.hook.vivo

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.view.ViewGroup
import com.frederic22.hyperextreme.BuildConfig
import com.frederic22.hyperextreme.data.MaskProvider
import com.frederic22.hyperextreme.hook.Coexist
import com.frederic22.hyperextreme.hook.HookRuntime
import com.frederic22.hyperextreme.hook.KeyguardContentGate
import com.frederic22.hyperextreme.vivo.VivoLiquidSpec
import com.frederic22.hyperextreme.vivo.VivoPhotoViewport
import com.frederic22.hyperextreme.vivo.VivoPresetStore
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 液态壁纸独立锁屏景深前景层（仅服务 `VIVO_LIQUID`，零改动现有 Alive / Infinity / Alive 动态 3 条链）：
 *
 * - 未开启液态锁屏景深时，Hook 首行即放行，不触碰 `keyguard_foreground_layer` 与 `deducted_image_view`；
 * - 区分加载中 key 与已成功加载 key：仅在新图解码成功后替换主体，解码失败时完整还原系统主体、清旧图并允许重试；
 * - 独立记录接管 `host`、原父容器与索引，切换 `host` 或停用前均完整恢复原系统景深视图；
 * - 音乐让路仅隐藏自建视图，不强行修改原本隐藏的前景层可见性；
 * - 按效果范围自动切换显隐策略：
 *   - 「仅背景」(`AREA_BACKGROUND`)：主体未形变，锁屏前景层常驻显示；
 *   - 会形变主体的模式（整图 / 仅主体 / 涂抹）：播放液态动画时快速淡出（60ms <= 80ms），静止后平滑恢复（240ms）；
 * - 相同目标 alpha 的渐变动画进行中直接返回，绝不截断正在进行的淡入淡出。
 */
internal object VivoLiquidDepthOverlay {

    private const val MODULE_PACKAGE = BuildConfig.APPLICATION_ID
    private const val CLS_PANEL = "com.android.keyguard.panel.KeyguardPanelViewController"
    private const val METHOD_UPDATE = "updateKeyguardElementsVisibility"
    private const val FIELD_FOREGROUND = "keyguardForegroundLayer"
    private const val SYSTEMUI_PKG = "com.android.systemui"
    private const val ID_DEDUCTED = "deducted_image_view"

    private const val FADE_OUT_MS = 60L
    private const val FADE_IN_MS = 240L

    private data class DepthState(
        val active: Boolean = false,
        val presetId: String = "",
        val stamp: Long = 0L,
        val area: Int = VivoLiquidSpec.AREA_SUBJECT,
        val cropX: Float = 0.5f,
        val cropY: Float = 0.5f,
        val cropZoom: Float = 1f,
        val wallpaperZoom: Boolean = true,
        val animating: Boolean = false,
        val processGen: Long = Long.MIN_VALUE,
        val seq: Long = Long.MIN_VALUE,
    ) {
        val cacheKey: String get() = "$presetId:$stamp"
    }

    private val installed = AtomicBoolean(false)
    private val receiverRegistered = AtomicBoolean(false)
    private val stateLock = Any()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile private var state = DepthState()
    @Volatile private var lastController: Any? = null
    @Volatile private var screenInteractive = true

    private var deductedId = 0
    private var attachedHost: ViewGroup? = null
    private var hostForcedVisible = false
    private var hostOriginalVisibility = View.VISIBLE
    private var subjectView: LiquidSubjectView? = null
    private var loadingKey = ""
    private var loadedKey = ""
    private var subjectBitmap: Bitmap? = null

    private var targetAlpha = 0f
    private var fadeRunning = false
    private var fadeTarget = 0f

    private var systemSubject: View? = null
    private var systemSubjectParent: ViewGroup? = null
    private var systemSubjectIndex = 0
    private var systemSubjectVisibility = View.VISIBLE

    private fun isTrustedModuleSender(rx: BroadcastReceiver): Boolean {
        if (Build.VERSION.SDK_INT < 34) return true
        val pkg = runCatching { rx.sentFromPackage }.getOrNull()
        return pkg == MODULE_PACKAGE
    }

    private fun ensureReceiverRegistered() {
        if (receiverRegistered.get()) return
        val ctx = HookRuntime.appContext() ?: return
        if (!receiverRegistered.compareAndSet(false, true)) return
        runCatching {
            screenInteractive = isScreenInteractive(ctx)
            // 自定义控制广播（受签名权限保护）与系统亮灭屏广播严格分开注册
            val controlRx = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (!isTrustedModuleSender(this)) return
                    if (intent?.action != VivoPresetStore.ACTION_VIVO_LIQUID_DEPTH_STATE) return
                    val gen = intent.getLongExtra(VivoPresetStore.EXTRA_PROCESS_GEN, 0L)
                    val seq = intent.getLongExtra(VivoPresetStore.EXTRA_SNAPSHOT_SEQ, 0L)
                    val accepted = synchronized(stateLock) {
                        val cur = state
                        if (gen < cur.processGen || (gen == cur.processGen && seq < cur.seq)) {
                            return@synchronized false
                        }
                        val active = intent.getBooleanExtra(VivoPresetStore.EXTRA_DEPTH_ACTIVE, false)
                        state = if (active) {
                            DepthState(
                                active = true,
                                presetId = intent.getStringExtra(VivoPresetStore.EXTRA_DEPTH_PRESET_ID).orEmpty(),
                                stamp = intent.getLongExtra(VivoPresetStore.EXTRA_DEPTH_STAMP, 0L),
                                area = intent.getIntExtra(VivoPresetStore.EXTRA_DEPTH_AREA, VivoLiquidSpec.AREA_SUBJECT),
                                cropX = intent.getFloatExtra(VivoPresetStore.EXTRA_DEPTH_CROP_X, 0.5f),
                                cropY = intent.getFloatExtra(VivoPresetStore.EXTRA_DEPTH_CROP_Y, 0.5f),
                                cropZoom = intent.getFloatExtra(VivoPresetStore.EXTRA_DEPTH_CROP_ZOOM, 1f),
                                wallpaperZoom = intent.getBooleanExtra(VivoPresetStore.EXTRA_DEPTH_WALLPAPER_ZOOM, true),
                                animating = intent.getBooleanExtra(VivoPresetStore.EXTRA_DEPTH_ANIMATING, false),
                                processGen = gen,
                                seq = seq,
                            )
                        } else {
                            DepthState(active = false, processGen = gen, seq = seq)
                        }
                        true
                    }
                    if (accepted) {
                        mainHandler.post { applyStateOnMain() }
                    }
                }
            }
            val systemRx = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    when (intent?.action) {
                        Intent.ACTION_SCREEN_OFF -> {
                            screenInteractive = false
                            if (state.active) {
                                mainHandler.post { applyVisibilityAlpha(animate = false) }
                            }
                        }
                        Intent.ACTION_SCREEN_ON -> {
                            screenInteractive = true
                            if (state.active) {
                                mainHandler.post {
                                    applyStateOnMain()
                                    applyVisibilityAlpha(animate = false)
                                }
                            }
                        }
                    }
                }
            }
            ctx.registerReceiver(
                controlRx,
                IntentFilter(VivoPresetStore.ACTION_VIVO_LIQUID_DEPTH_STATE),
                VivoPresetStore.PERM_VIVO_BRIDGE,
                null,
                Context.RECEIVER_EXPORTED,
            )
            val sysFilter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            ctx.registerReceiver(systemRx, sysFilter, Context.RECEIVER_EXPORTED)

            runCatching {
                VivoPresetStore.sendBridgeBroadcast(
                    ctx,
                    Intent(VivoPresetStore.ACTION_VIVO_SYNC_REQUEST)
                        .setPackage(MODULE_PACKAGE)
                        .addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
                )
            }
        }.onFailure {
            receiverRegistered.set(false)
            HookRuntime.log("VIVO_LIQUID_DEPTH 注册广播失败：${it.message}")
        }
    }

    fun onApplicationReady() {
        ensureReceiverRegistered()
    }

    fun install(module: XposedModule, loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        ensureReceiverRegistered()

        Coexist.addListener {
            if (!state.active) return@addListener
            mainHandler.post { applyStateOnMain() }
        }
        KeyguardContentGate.addListener { _, now ->
            if (!state.active) return@addListener
            mainHandler.post {
                subjectView?.invalidate()
                if (now == KeyguardContentGate.STATE_KEYGUARD || now == KeyguardContentGate.STATE_SHADE_LOCKED) {
                    applyStateOnMain()
                    mainHandler.postDelayed({ if (state.active) applyStateOnMain() }, 180L)
                } else {
                    applyVisibilityAlpha(animate = false)
                }
            }
        }

        runCatching {
            val cls = Class.forName(CLS_PANEL, false, loader)
            val method = cls.declaredMethods.firstOrNull {
                it.name == METHOD_UPDATE && it.parameterCount == 0
            }
            if (method == null) {
                HookRuntime.log("VIVO_LIQUID_DEPTH 未找到 $METHOD_UPDATE()，跳过")
                return
            }
            method.isAccessible = true
            module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    ensureReceiverRegistered()
                    val cur = state
                    if (!cur.active) {
                        if (subjectView != null || systemSubject != null) {
                            mainHandler.post { disableOnMain() }
                        }
                        return result
                    }
                    lastController = chain.thisObject
                    runCatching { handleOnMainOrPost(chain.thisObject) }
                    return result
                }
            })
            HookRuntime.log("VIVO_LIQUID_DEPTH 液态独立锁屏景深层已安装")
        }.onFailure {
            HookRuntime.log("VIVO_LIQUID_DEPTH 安装跳过：${it.message}")
        }
    }

    private fun handleOnMainOrPost(controller: Any?) {
        if (controller == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            handleControllerOnMain(controller)
        } else {
            mainHandler.post { handleControllerOnMain(controller) }
        }
    }

    private fun applyStateOnMain() {
        val cur = state
        if (!cur.active) {
            disableOnMain()
            return
        }
        val ctrl = lastController
        if (ctrl != null) {
            handleControllerOnMain(ctrl)
        } else {
            applyVisibilityAlpha(animate = true)
        }
    }

    private fun handleControllerOnMain(controller: Any) {
        val cur = state
        if (!cur.active) {
            disableOnMain()
            return
        }
        val layer = readForegroundLayer(controller) ?: return
        if (Coexist.musicCoverOn || Coexist.isCoverActiveRaw()) {
            // 音乐让路仅隐藏自建视图，若此前为第三方动态壁纸临时显示过前景层则恢复其原可见性
            hideSelfForMusicCoverOnMain()
            restoreHostVisibilityIfForced()
            return
        }
        val ctx = HookRuntime.appContext()
        val allowHostVisible = KeyguardContentGate.contentAllowed() &&
            screenInteractive &&
            (ctx == null || isScreenInteractive(ctx))
        if (!allowHostVisible) {
            applyVisibilityAlpha(animate = false)
            restoreHostVisibilityIfForced()
            return
        }
        if (attachedHost != null && attachedHost !== layer) {
            // 更换 host 前先完整恢复旧 host 的原始可见性与系统景深视图
            restoreHostVisibilityIfForced()
            detachSubjectView()
            restoreSystemSubject()
        }
        // HyperOS 在第三方 LiveWallpaper 下默认将 keyguardForegroundLayer 置为 INVISIBLE/GONE，
        // 仅在锁屏可见且非音乐让路且景深激活时记录原可见性并置 VISIBLE，停用/换宿主/让路时还原
        if (layer.visibility != View.VISIBLE) {
            if (!hostForcedVisible || attachedHost !== layer) {
                hostOriginalVisibility = layer.visibility
                hostForcedVisible = true
            }
            attachedHost = layer
            layer.visibility = View.VISIBLE
        }
        requestBitmapIfNeeded(layer, cur)
        if (loadedKey == cur.cacheKey && subjectBitmap != null && subjectBitmap?.isRecycled == false) {
            detachSystemSubject(layer)
            attachOrUpdateSubjectView(layer, cur)
            applyVisibilityAlpha(animate = true)
        }
    }

    private fun restoreHostVisibilityIfForced() {
        val host = attachedHost
        if (hostForcedVisible && host != null) {
            runCatching { host.visibility = hostOriginalVisibility }
        }
        hostForcedVisible = false
    }

    private fun hideSelfForMusicCoverOnMain() {
        val v = subjectView ?: return
        cancelFadeOnMain(v)
        targetAlpha = 0f
        v.alpha = 0f
        v.visibility = View.INVISIBLE
    }

    private fun requestBitmapIfNeeded(host: ViewGroup, cur: DepthState) {
        val key = cur.cacheKey
        if (cur.presetId.isEmpty()) return
        if (key == loadedKey && subjectBitmap?.isRecycled == false) return
        if (key == loadingKey) return
        loadingKey = key
        val appCtx = host.context.applicationContext ?: host.context
        val presetId = cur.presetId
        Thread {
            val bmp = loadDepthBitmap(appCtx, presetId)
            mainHandler.post {
                if (loadingKey == key) loadingKey = ""
                if (state.cacheKey != key || !state.active) {
                    bmp?.recycle()
                    return@post
                }
                if (bmp == null) {
                    HookRuntime.log("VIVO_LIQUID_DEPTH 读取前景主体失败（preset=$presetId），恢复系统主体")
                    loadedKey = ""
                    clearBitmapAndRestoreSystemOnMain()
                    return@post
                }
                val old = subjectBitmap
                subjectBitmap = bmp
                loadedKey = key
                val ctrl = lastController
                if (ctrl != null) {
                    handleControllerOnMain(ctrl)
                } else {
                    subjectView?.setSubjectBitmap(bmp)
                    applyVisibilityAlpha(animate = false)
                }
                if (old != null && old !== bmp && !old.isRecycled) {
                    old.recycle()
                }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun attachOrUpdateSubjectView(host: ViewGroup, cur: DepthState) {
        var v = subjectView
        if (v == null || v.parent !== host) {
            detachSubjectView()
            v = LiquidSubjectView(host.context)
            runCatching {
                host.addView(
                    v,
                    0,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }.onFailure {
                HookRuntime.log("VIVO_LIQUID_DEPTH 插入前景层失败：${it.message}")
                return
            }
            attachedHost = host
            subjectView = v
            targetAlpha = computeDesiredAlpha(cur)
            v.alpha = targetAlpha
            v.visibility = if (targetAlpha <= 0.005f) View.INVISIBLE else View.VISIBLE
        }
        subjectBitmap?.let { if (!it.isRecycled) v.setSubjectBitmap(it) }
        v.updateTransform(cur.cropX, cur.cropY, cur.cropZoom, cur.wallpaperZoom)
    }

    private fun computeDesiredAlpha(cur: DepthState): Float {
        if (!cur.active) return 0f
        if (Coexist.musicCoverOn || Coexist.isCoverActiveRaw()) return 0f
        if (!KeyguardContentGate.contentAllowed()) return 0f
        val ctx = HookRuntime.appContext()
        if (!screenInteractive || (ctx != null && !isScreenInteractive(ctx))) return 0f
        return if (cur.area == VivoLiquidSpec.AREA_BACKGROUND) {
            1f
        } else {
            if (cur.animating) 0f else 1f
        }
    }

    private fun cancelFadeOnMain(v: View) {
        v.animate().setListener(null).cancel()
        fadeRunning = false
    }

    private fun applyVisibilityAlpha(animate: Boolean) {
        val v = subjectView ?: return
        val desired = computeDesiredAlpha(state)
        // 目标 alpha 相同且渐变动画正在进行中：直接返回，绝不截断正在执行的淡入淡出
        if (animate && fadeRunning && abs(desired - fadeTarget) < 0.01f) {
            return
        }
        val alreadyAtTarget = !fadeRunning &&
            abs(v.alpha - desired) < 0.01f &&
            ((desired <= 0.005f && v.visibility != View.VISIBLE) || (desired > 0.005f && v.visibility == View.VISIBLE))
        if (alreadyAtTarget) {
            targetAlpha = desired
            return
        }
        targetAlpha = desired
        if (!animate) {
            cancelFadeOnMain(v)
            v.alpha = desired
            v.visibility = if (desired <= 0.005f) View.INVISIBLE else View.VISIBLE
            v.invalidate()
            return
        }
        cancelFadeOnMain(v)
        fadeRunning = true
        fadeTarget = desired
        if (desired > 0.5f) {
            v.visibility = View.VISIBLE
            v.animate()
                .alpha(1f)
                .setDuration(FADE_IN_MS)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        fadeRunning = false
                        if (targetAlpha <= 0.005f) v.visibility = View.INVISIBLE
                    }

                    override fun onAnimationCancel(animation: Animator) {
                        fadeRunning = false
                    }
                })
                .start()
        } else {
            v.animate()
                .alpha(0f)
                .setDuration(FADE_OUT_MS)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        fadeRunning = false
                        if (targetAlpha <= 0.005f) v.visibility = View.INVISIBLE
                    }

                    override fun onAnimationCancel(animation: Animator) {
                        fadeRunning = false
                    }
                })
                .start()
        }
    }

    private fun clearBitmapAndRestoreSystemOnMain() {
        detachSubjectView()
        restoreSystemSubject()
        targetAlpha = 0f
        val old = subjectBitmap
        subjectBitmap = null
        if (old != null && !old.isRecycled) old.recycle()
    }

    private fun disableOnMain() {
        loadingKey = ""
        loadedKey = ""
        clearBitmapAndRestoreSystemOnMain()
    }

    private fun detachSubjectView() {
        restoreHostVisibilityIfForced()
        val v = subjectView
        subjectView = null
        attachedHost = null
        fadeRunning = false
        if (v == null) return
        runCatching {
            v.animate().setListener(null).cancel()
            (v.parent as? ViewGroup)?.removeView(v)
        }
    }

    private fun resolveDeductedId(ctx: Context) {
        if (deductedId != 0) return
        runCatching {
            deductedId = ctx.resources.getIdentifier(ID_DEDUCTED, "id", SYSTEMUI_PKG)
        }
    }

    private fun detachSystemSubject(host: ViewGroup) {
        val held = systemSubject
        if (held != null) {
            if (systemSubjectParent === host || host.rootView === systemSubjectParent?.rootView) {
                return
            }
            restoreSystemSubject()
        }
        resolveDeductedId(host.context)
        if (deductedId == 0) return
        val v = host.rootView.findViewById<View>(deductedId) ?: return
        val parent = v.parent as? ViewGroup ?: return
        val idx = parent.indexOfChild(v)
        systemSubjectVisibility = v.visibility
        runCatching {
            parent.removeView(v)
            systemSubject = v
            systemSubjectParent = parent
            systemSubjectIndex = idx
        }
    }

    private fun restoreSystemSubject() {
        val v = systemSubject ?: return
        val p = systemSubjectParent
        val idx = systemSubjectIndex
        val vis = systemSubjectVisibility
        systemSubject = null
        systemSubjectParent = null
        systemSubjectIndex = 0
        if (p == null) return
        runCatching {
            if (v.parent == null) {
                p.addView(v, idx.coerceIn(0, p.childCount))
            }
            v.visibility = vis
        }
    }

    private fun readForegroundLayer(controller: Any): ViewGroup? = runCatching {
        controller.javaClass.getDeclaredField(FIELD_FOREGROUND)
            .apply { isAccessible = true }
            .get(controller) as? ViewGroup
    }.getOrNull()

    private fun loadDepthBitmap(ctx: Context, presetId: String): Bitmap? = runCatching {
        val uri = Uri.parse("content://${MaskProvider.AUTHORITY}/${MaskProvider.VIVO_LIQUID_SEGMENT}/$presetId/depth")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val dm = ctx.resources.displayMetrics
        val cap = maxOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(1080)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= cap && bounds.outHeight / (sample * 2) >= cap) {
            sample *= 2
        }
        ctx.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(
                it,
                null,
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                },
            )
        }
    }.onFailure {
        HookRuntime.log("VIVO_LIQUID_DEPTH 读图异常：${it.message}")
    }.getOrNull()

    private fun isScreenInteractive(ctx: Context): Boolean = runCatching {
        ctx.getSystemService(PowerManager::class.java)?.isInteractive != false
    }.getOrDefault(true)

    /** 液态锁屏前景主体视图：与 `VivoPhotoViewport` 取景和 `VivoWallpaperZoom` 绕 (50%, 40%) 精确对齐。 */
    private class LiquidSubjectView(ctx: Context) : View(ctx) {

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val srcRect = Rect()
        private val dstRect = Rect()
        private var bmp: Bitmap? = null
        private var cropX = 0.5f
        private var cropY = 0.5f
        private var cropZoom = 1f
        private var wallpaperZoom = true

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            pivotX = w * 0.5f
            pivotY = h * 0.4f
            applyScale()
        }

        fun setSubjectBitmap(bitmap: Bitmap) {
            if (bmp === bitmap) return
            bmp = bitmap
            invalidate()
        }

        fun updateTransform(cx: Float, cy: Float, zoom: Float, wpZoom: Boolean) {
            if (abs(cropX - cx) < 0.0001f &&
                abs(cropY - cy) < 0.0001f &&
                abs(cropZoom - zoom) < 0.0001f &&
                wallpaperZoom == wpZoom
            ) return
            cropX = cx
            cropY = cy
            cropZoom = zoom
            wallpaperZoom = wpZoom
            applyScale()
            invalidate()
        }

        private fun applyScale() {
            val s = if (wallpaperZoom) 1.05f else 1f
            if (scaleX != s) scaleX = s
            if (scaleY != s) scaleY = s
        }

        override fun onDraw(canvas: Canvas) {
            if (!KeyguardContentGate.allowDraw(this)) return
            if (alpha <= 0.004f) return
            val b = bmp ?: return
            if (b.isRecycled) return
            val vw = width
            val vh = height
            if (vw <= 0 || vh <= 0) return

            val vp = VivoPhotoViewport()
            vp.dimensions(b.width, b.height, vw, vh)
            vp.restore(cropX, cropY, cropZoom)
            val l = (vp.left() * b.width).roundToInt().coerceIn(0, b.width - 1)
            val t = (vp.top() * b.height).roundToInt().coerceIn(0, b.height - 1)
            val r = ((vp.left() + vp.width()) * b.width).roundToInt().coerceIn(l + 1, b.width)
            val bt = ((vp.top() + vp.height()) * b.height).roundToInt().coerceIn(t + 1, b.height)
            srcRect.set(l, t, r, bt)
            dstRect.set(0, 0, vw, vh)
            canvas.drawBitmap(b, srcRect, dstRect, paint)
        }
    }
}
