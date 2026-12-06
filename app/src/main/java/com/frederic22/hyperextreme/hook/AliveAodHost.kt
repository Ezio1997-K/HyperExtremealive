package com.frederic22.hyperextreme.hook

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.View
import com.frederic22.hyperextreme.data.AliveDynamicFlag
import com.frederic22.hyperextreme.data.AliveFlag
import com.frederic22.hyperextreme.data.InfinityFlag
import com.frederic22.hyperextreme.hook.alivedynamic.AliveDynamicRenderer
import com.frederic22.hyperextreme.hook.infinity.InfinityRenderer
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.util.WeakHashMap

/**
 * **让 AOD 透出壁纸**（v1.22.80，2026-11-10）。
 *
 * ## 问题
 *
 * 从**桌面**按电源进 AOD 全黑、只剩时钟；从**锁屏**进 AOD 正常。
 * SurfaceFlinger 里我们的层 `he-alive-lock` 一直 visible、alpha=1、buffer 一直在画 ——
 * 它没被藏起来，是被**盖住**了。
 *
 * ## 根因（`com.miui.aod` 反编译实证）
 *
 * AOD 的画面就是「一块全屏黑底 + 上面的时钟」，时钟是它的子 View，所以在；我们的层在壁纸
 * leash 上，被这块黑底整片盖死。黑底来自三处：
 *
 * ```java
 * // DozeHost.showSecurityIdentityViewAt()
 * boolean z = Utils.isLinkageState(...) && this.mNeedLinkageWallpaperAnim;
 * if (!this.mNeedShowWallpaper && !z) return;      // ★ 早退，跳过下面这行
 * aODViewFindAodView.setBackgroundColor(0);        // 只有走到这里才透明
 *
 * // AODView.makeNormalPanel()
 * if (!Utils.isUsingSuperWallpaperStyle(getContext()) || this.mMode == 1) {
 *     dozeHost.disableShowWallpaper();             // 里面 setBackgroundColor(-16777216)
 *     setBackgroundColor(-16777216);
 * }
 * ```
 *
 * `z` 只在**熄屏那一刻已经站在锁屏上**时才为 true
 * （`DozeServiceHostInjector#updateScreenOffNeedLinkageAnimStateInternal` 要求
 * `mKeyguardShowing && StatusBarState == KEYGUARD`，然后
 * `MiuiDozeService#onDreamingStarted` 把值 `aodView.setTag(...)` 递给 aod 插件）。
 * 从桌面熄屏 `mKeyguardShowing == false` ⇒ `z=false` ⇒ 黑底留下。
 *
 * `mNeedShowWallpaper` 对我们恒为 false（它要求两张壁纸都是 `CATEGORY_SUPER_WALLPAPER`，
 * 我们是静态壁纸）。AOD 窗口本身是**半透明**的（`ro.hardware.fp.fod=true` ⇒
 * `isGxzwSensor()` ⇒ `pixelFormat = -2`），所以只要 View 背景透明，壁纸就一定透得出来。
 *
 * ## 装在哪里（v1.22.80 第一版踩的坑）
 *
 * **AOD 的类不在 `com.miui.aod` 进程里**，而是在 **SystemUI 进程**里由插件 classloader 加载 ——
 * logcat 铁证：`12:28:05.910 27090 27090 D AODView : onAodContentLayoutChange`，
 * 27090 就是 `com.android.systemui`（这也和 `AodClockProbe` 里「宿主 loader 看不见
 * `com.miui.aod.AODView`」的老结论一致）。所以 hook 必须装 SystemUI，且**按类名认人**
 * （拿不到插件 Class）。
 *
 * ## 做法
 *
 * 不碰 `isUsingSuperWallpaperStyle`（那会把 `mMode` 改成 2 = 超壁纸定位，连带改时钟布局，
 * 破坏按 `LinkageClock` 实测对齐的球心），只把**这层黑底**变成透明：
 *
 * | hook | 作用 |
 * | --- | --- |
 * | `View#setBackgroundColor`（只认 AODView 实例） | 五处 `setBackgroundColor(-16777216)` 全部改判成 0 |
 * | `View#setBackgroundResource/setBackground/setBackgroundDrawable` | 布局里若带不透明底也一并掐掉 |
 * | `View#onAttachedToWindow`（复用现成那条，只判 AOD 宿主） | 上屏前兜底置空 + 诊断 |
 *
 * 只在 `AliveFlag.PROP_ACTIVE == 1` 时改行为；Alive 关掉后 AOD 完全恢复系统原样。
 */
internal object AliveAodHost {

    private const val TAG = "ALIVE AOD"

    private const val AOD_PACKAGE = "com.miui.aod."
    private const val AOD_VIEW = "com.miui.aod.AODView"

    /** `0xFF000000` —— 系统给 AOD 涂的那个不透明纯黑。 */
    private const val BLACK = -0x1000000

    /** 属性读取短缓存：运行态直读渲染器 volatile 位，仅在未运行兜底查属性时生效。 */
    private const val CACHE_MS = 250L

    @Volatile private var aliveAt = 0L
    @Volatile private var aliveValue = false

    private val bgLock = Any()
    /** 已挂载的 AOD 宿主集合：仅在离窗时移除，隐藏还原背景时不移除宿主，确保复用实例持续受控。 */
    private val attachedHosts = WeakHashMap<View, Boolean>()
    /** 待恢复的原始背景集合：隐藏/离窗/失权恢复后清空对应条目。 */
    private val savedBackgrounds = WeakHashMap<View, Drawable?>()
    @Volatile private var attachedCount = 0
    @Volatile private var trackedCount = 0
    @Volatile private var coexistListenerInstalled = false
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** 重入守卫：本类主动置透明或还原原背景时放行，避免被自身 hook 拦截或二次记录。 */
    private val inSelfUpdate = ThreadLocal<Boolean>()

    private val logged = java.util.Collections.synchronizedSet(HashSet<String>())

    fun hasTrackedViews(): Boolean = attachedCount > 0 || trackedCount > 0

    /**
     * 在 **SystemUI** 进程里安装（AOD 的类由插件 classloader 加载，见类注释）。
     * 只挂 `android.view.View` 上的方法，靠类名认 AODView，所以不需要插件 loader。
     */
    fun install(module: XposedModule, loader: ClassLoader): Boolean {
        val view = runCatching { Class.forName("android.view.View", false, loader) }.getOrNull()
        if (view == null) {
            HookRuntime.log("$TAG 找不到 android.view.View")
            return false
        }
        var count = 0

        // 1. 背景色：把系统涂的黑改判成透明（五处调用点一次覆盖），同时记录原始黑底供失权/退场后恢复。
        count += hook(module, view, "setBackgroundColor", Int::class.javaPrimitiveType) { chain ->
            if (inSelfUpdate.get() == true) return@hook chain.proceed()
            val target = chain.getThisObject()
            if (!isAodRoot(target)) return@hook chain.proceed()
            val aodView = target as View
            val color = chain.getArgs().firstOrNull() as? Int
            if (!isAlive()) {
                forgetTracked(aodView)
                note("setBackgroundColor(${hex(color)}) 透传（动态壁纸未生效或音乐让路）")
                return@hook chain.proceed()
            }
            if (color != BLACK) return@hook chain.proceed()
            recordOriginalBackground(aodView, ColorDrawable(BLACK))
            note("setBackgroundColor(黑) -> 透明")
            applyTransparent(aodView)
            null
        }

        // 2. 背景 Drawable：布局里若声明了不透明底，记录原 Drawable 后再跳过。
        for (name in listOf("setBackground", "setBackgroundDrawable")) {
            count += hook(module, view, name, Drawable::class.java) { chain ->
                if (inSelfUpdate.get() == true) return@hook chain.proceed()
                val target = chain.getThisObject()
                if (!isAodRoot(target)) return@hook chain.proceed()
                val aodView = target as View
                val drawable = chain.getArgs().firstOrNull() as? Drawable
                if (!isAlive()) {
                    forgetTracked(aodView)
                    return@hook chain.proceed()
                }
                if (isTransparentDrawable(drawable)) return@hook chain.proceed()
                recordOriginalBackground(aodView, drawable)
                note("$name(Drawable) -> 跳过并存档原背景")
                null
            }
        }
        count += hook(module, view, "setBackgroundResource", Int::class.javaPrimitiveType) { chain ->
            if (inSelfUpdate.get() == true) return@hook chain.proceed()
            val target = chain.getThisObject()
            if (!isAodRoot(target)) return@hook chain.proceed()
            val aodView = target as View
            val resId = chain.getArgs().firstOrNull() as? Int ?: 0
            if (!isAlive()) {
                forgetTracked(aodView)
                return@hook chain.proceed()
            }
            if (resId == 0) return@hook chain.proceed()
            val original = runCatching { aodView.context?.getDrawable(resId) }.getOrNull()
            recordOriginalBackground(aodView, original)
            note("setBackgroundResource -> 跳过并存档原背景")
            null
        }

        if (!coexistListenerInstalled) {
            coexistListenerInstalled = true
            Coexist.addListener { onOwnershipChanged() }
        }

        HookRuntime.log("$TAG 已挂 $count 个 hook（SystemUI 进程，动态壁纸生效且非音乐让路时才接管并可还原）")
        return count > 0
    }

    /**
     * 音乐封面所有权变化时（`Coexist.musicCoverOn`）在主线程主动通知当前已挂载宿主：
     * - 失权时立刻安全交还原始背景；
     * - 重获所有权且宿主可见时重新置为新的透明 `ColorDrawable`。
     */
    private fun onOwnershipChanged() {
        if (!hasTrackedViews()) return
        mainHandler.post {
            val hosts: List<View> = synchronized(bgLock) { attachedHosts.keys.toList() }
            if (hosts.isEmpty()) return@post
            val alive = isAlive()
            for (v in hosts) {
                if (!alive) {
                    restoreOriginalBackground(v, "音乐封面让路交还")
                } else if (v.isAttachedToWindow && v.visibility == View.VISIBLE) {
                    val currentBg = v.background
                    if (!isTransparentDrawable(currentBg)) {
                        recordOriginalBackground(v, currentBg)
                    }
                    applyTransparent(v)
                }
            }
        }
    }

    /**
     * AOD 宿主 View 入窗 —— 由 `HookEntry` 里那条 `View#onAttachedToWindow` 探针分支调用
     * （那里已经用 `AodClockProbe.isCandidate` 认出 AOD 宿主了）。
     *
     * 生效时先存档原始背景再置透明；若已失权（关闭动态壁纸或音乐让路），则立即还原原背景。
     */
    fun onAodViewAttached(view: View) {
        if (!isAodRoot(view)) return
        registerAttachedHost(view)
        val alive = isAlive()
        note(
            "AODView 入窗：class=${view.javaClass.name} bg=${describe(view.background)} " +
                "visibility=${view.visibility} alive=$alive",
        )
        if (alive) {
            val currentBg = view.background
            if (!isTransparentDrawable(currentBg)) {
                recordOriginalBackground(view, currentBg)
            }
            applyTransparent(view)
        } else {
            restoreOriginalBackground(view, "入窗失权")
        }
    }

    /**
     * AOD 宿主 View 可见性变化 —— 由 `HookEntry` 里共享的 `View#onVisibilityChanged` 路由调用。
     * 仅在宿主隐藏（`visibility != View.VISIBLE`）后才恢复原背景（保留宿主挂载登记），避免唤醒过渡期提前写黑引发黑闪；
     * 宿主重新变为可见时，按最新所有权决定保持原背景还是置透明。
     */
    fun onAodViewVisibilityChanged(view: View?, visibility: Int) {
        if (view == null || !hasTrackedViews() || !isAodRoot(view)) return
        if (visibility != View.VISIBLE) {
            if (!isAlive()) {
                restoreOriginalBackground(view, "隐藏失权")
            }
        } else {
            if (isAlive()) {
                val currentBg = view.background
                if (!isTransparentDrawable(currentBg)) {
                    recordOriginalBackground(view, currentBg)
                }
                applyTransparent(view)
            } else {
                restoreOriginalBackground(view, "可见失权")
            }
        }
    }

    /**
     * AOD 宿主 View 离窗 —— 由 `HookEntry` 里共享的 `View#onDetachedFromWindow` 路由调用。
     * 宿主已经脱离窗口，安全还原原始背景并移除宿主登记（零黑闪风险）；下次入窗若仍拥有控制权会重新置透明。
     */
    fun onAodViewDetached(view: View?) {
        if (view == null || !hasTrackedViews() || !isAodRoot(view)) return
        unregisterAttachedHost(view)
        restoreOriginalBackground(view, "离窗安全还原")
    }

    private fun isTransparentDrawable(bg: Drawable?): Boolean =
        bg == null || (bg is ColorDrawable && bg.color == 0)

    private fun registerAttachedHost(view: View) {
        synchronized(bgLock) {
            attachedHosts[view] = true
            attachedCount = attachedHosts.size
        }
    }

    private fun unregisterAttachedHost(view: View) {
        synchronized(bgLock) {
            if (attachedHosts.remove(view) != null) {
                attachedCount = attachedHosts.size
            }
        }
    }

    private fun recordOriginalBackground(view: View, original: Drawable?) {
        synchronized(bgLock) {
            attachedHosts[view] = true
            attachedCount = attachedHosts.size
            savedBackgrounds[view] = original
            trackedCount = savedBackgrounds.size
        }
    }

    private fun forgetTracked(view: View) {
        synchronized(bgLock) {
            if (savedBackgrounds.containsKey(view)) {
                savedBackgrounds.remove(view)
                trackedCount = savedBackgrounds.size
            }
        }
    }

    /** 用全新透明 `ColorDrawable` 替换背景，绝不调用 `setBackgroundColor(0)` 原地污染存档的 `ColorDrawable`。 */
    private fun applyTransparent(view: View) {
        inSelfUpdate.set(true)
        try {
            view.background = ColorDrawable(Color.TRANSPARENT)
        } finally {
            inSelfUpdate.remove()
        }
    }

    private fun restoreOriginalBackground(view: View, reason: String) {
        var found = false
        var original: Drawable? = null
        synchronized(bgLock) {
            if (savedBackgrounds.containsKey(view)) {
                found = true
                original = savedBackgrounds.remove(view)
                trackedCount = savedBackgrounds.size
            }
        }
        if (!found) return
        inSelfUpdate.set(true)
        try {
            runCatching { view.background = original }
            note("AODView 还原原背景（$reason，bg=${describe(original)}）")
        } finally {
            inSelfUpdate.remove()
        }
    }

    private fun isAodRoot(target: Any?): Boolean {
        if (target !is View) return false
        var cls: Class<*>? = target.javaClass
        // 先做包名短路：SystemUI 里绝大多数 View 连第一关都过不了。
        if (cls?.name?.startsWith(AOD_PACKAGE) != true) return false
        var depth = 0
        while (cls != null && depth < 6) {
            if (cls.name == AOD_VIEW) return true
            cls = cls.superclass
            depth++
        }
        return false
    }

    private fun isAlive(): Boolean {
        // 音乐封面全屏让路期间立即交还 AOD 宿主背景控制权，避免透底
        if (Coexist.musicCoverOn || Coexist.isCoverActiveRaw()) return false
        // 优先直读动态壁纸渲染器实际运行态（零属性缓存延迟）
        if (AliveRenderer.isRunning() ||
            InfinityRenderer.isRunning() ||
            AliveDynamicRenderer.isRunning()
        ) {
            return true
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - aliveAt < CACHE_MS) return aliveValue
        aliveValue = HookRuntime.systemProperty(AliveFlag.PROP_ACTIVE) == "1" ||
            HookRuntime.systemProperty(InfinityFlag.PROP_ACTIVE) == "1" ||
            HookRuntime.systemProperty(AliveDynamicFlag.PROP_ACTIVE) == "1"
        aliveAt = now
        return aliveValue
    }

    private fun describe(bg: Drawable?): String = when (bg) {
        null -> "null"
        is ColorDrawable -> "ColorDrawable(${hex(bg.color)})"
        else -> bg.javaClass.name
    }

    private fun hex(color: Int?): String =
        color?.let { "#%08X".format(it) } ?: "null"

    /** 同一个动作只打一条，免得每次进 AOD 刷屏。 */
    private fun note(message: String) {
        if (logged.add(message)) HookRuntime.log("$TAG $message")
    }

    private fun hook(
        module: XposedModule,
        owner: Class<*>,
        name: String,
        vararg params: Class<*>?,
        handler: (XposedInterface.Chain) -> Any?,
    ): Int = runCatching {
        val method = owner.getDeclaredMethod(name, *params)
        method.isAccessible = true
        module.hook(method).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? = handler(chain)
        })
        1
    }.getOrElse {
        HookRuntime.log("$TAG 挂 $name 失败：${it.message}")
        0
    }
}
