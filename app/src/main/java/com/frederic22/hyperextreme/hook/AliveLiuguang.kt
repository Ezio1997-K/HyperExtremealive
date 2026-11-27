package com.frederic22.hyperextreme.hook

import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import com.frederic22.hyperextreme.data.AliveStore
import com.frederic22.hyperextreme.data.AliveStyleSpec

/**
 * 遮罩类 Alive 样式（留光 / 星月 / 轻启 / 山脉 / 银河）的 AOD 姿态轨道。
 *
 * 通过 [configure] 切换当前样式的 [AliveStyleSpec.MaskConfig]，所有动画曲线与时长
 * 均按该样式配置驱动；其中 `留光`（[AliveStore.STYLE_LIUGUANG]）保持与上游完全一致的
 * 参数与节奏，其余 4 种对齐 OpenAlive `PhotoStyle.java`。
 */
internal object AliveLiuguang {

    // ── 默认常量（留光口径，保留对外兼容） ───────────────────────────────────
    const val SCALE_AOD = 0.70486f
    const val ROT_AOD = -5f
    const val CENTER_Y_AOD = 0.335f
    const val SCALE_FULL = 2.35f
    const val CENTER_Y_FULL = 0.5f

    const val OPEN_TOTAL_MS = 567L
    const val CLOSE_TOTAL_MS = 483L
    const val BLEND_OPEN_MS = 567L
    const val BLEND_EXIT_MS = 567L
    const val EXIT_DELAY_MS = 150L

    private const val PHOTO_ALPHA_MS = 400L
    private val DEFAULT_CURVE: Interpolator = AccelerateDecelerateInterpolator()

    /** 预编译好的单条轨道插值器（切样式时构建一次，帧循环零分配）。 */
    private class CompiledTrack(
        val durationMs: Long,
        val delayMs: Long,
        val curve: Interpolator,
    ) {
        fun sample(elapsedMs: Long): Float {
            if (durationMs <= 0L) return 1f
            val u = ((elapsedMs - delayMs).toFloat() / durationMs).coerceIn(0f, 1f)
            return curve.getInterpolation(u)
        }
    }

    private fun compile(spec: AliveStyleSpec.TrackSpec): CompiledTrack = CompiledTrack(
        durationMs = spec.durationMs,
        delayMs = spec.delayMs,
        curve = if (spec.hasBezier) {
            PathInterpolator(spec.x1, spec.y1, spec.x2, spec.y2)
        } else {
            DEFAULT_CURVE
        },
    )

    private class CompiledSet(val cfg: AliveStyleSpec.MaskConfig) {
        val enterScale = compile(cfg.enterScale)
        val exitScale = compile(cfg.exitScale)
        val enterPosY = compile(cfg.enterPosY)
        val exitPosY = compile(cfg.exitPosY)
        val enterRot = compile(cfg.enterRot)
        val exitRot = compile(cfg.exitRot)
        val enterContent = compile(cfg.enterContent)
        val exitContent = compile(cfg.exitContent)
        val enterBlur = compile(cfg.enterBlur)
        val exitBlur = compile(cfg.exitBlur)
    }

    /** 采样结果。renderer / Overlay 每帧复用实例，不要 new。 */
    class State {
        var scale = SCALE_FULL
        var rot = 0f
        var centerY = CENTER_Y_FULL
        var micros = AliveMaskFrames.END_MICROS
        var frame = AliveMaskFrames.FRAMES - 1
        var content = 1f
        /** 当前帧应施加的 AOD 模糊半径（留光恒 0；星月 22↔0；轻启/山脉/银河 100↔0）。 */
        var blur = 0f
        var photoAlpha = 1f
        var subjectAlpha = 1f
    }

    @Volatile
    private var compiled: CompiledSet = CompiledSet(AliveStyleSpec.maskOf(AliveStore.STYLE_LIUGUANG)!!)

    private val state = State()
    private val settled = State()
    private val lock = Any()

    @Volatile private var running = false
    @Volatile private var entering = true
    private var startAt = 0L
    private var holdAt = 0L
    @Volatile private var deskEntry = false
    private var holdCount = 0
    private const val MAX_HOLD_FRAMES = 180

    private var fromScale = SCALE_FULL
    private var fromRot = 0f
    private var fromY = CENTER_Y_FULL
    private var fromMicros = AliveMaskFrames.END_MICROS
    private var fromContent = 1f
    private var fromBlur = 0f
    private var fromPhotoAlpha = 1f
    private var toPhotoAlpha = 1f

    @Volatile
    private var aspect = 2.225f

    fun setAspect(a: Float) {
        if (a > 0.01f) aspect = a
    }

    /** 切换遮罩样式配置并重置到锁屏稳态。 */
    fun configure(spec: AliveStyleSpec.MaskConfig) {
        val next = CompiledSet(spec)
        synchronized(lock) {
            compiled = next
            running = false
            deskEntry = false
            holdAt = 0L
            holdCount = 0
            applyEnd(false)
            syncSettled()
            syncFrom()
        }
    }

    fun openTotalMs(): Long = compiled.cfg.enterGeomTotalMs
    fun closeTotalMs(): Long = compiled.cfg.exitGeomTotalMs
    fun blendEnterMs(): Long = compiled.cfg.blendEnterMs
    fun blendExitMs(): Long = compiled.cfg.blendExitMs
    fun halfWidthRatio(): Float = compiled.cfg.halfWidthRatio
    fun blurAod(): Float = compiled.cfg.blurAod
    fun hasRear(): Boolean = compiled.cfg.hasRear
    fun isEntering(): Boolean = entering

    init {
        applyEnd(false)
        syncSettled()
    }

    fun isRunning() = running

    fun remainingMs(): Long = synchronized(lock) {
        if (!running) return 0L
        val total = if (entering) compiled.cfg.enterGeomTotalMs else compiled.cfg.exitGeomTotalMs
        val used = (if (holdAt != 0L) holdAt else android.os.SystemClock.elapsedRealtime()) - startAt
        (total - used).coerceAtLeast(0L)
    }

    fun isHolding() = holdAt != 0L && holdCount < MAX_HOLD_FRAMES

    fun start(enter: Boolean, now: Long, delayMs: Long = 0L, fromDesktop: Boolean = false) {
        var pfFrom = 0
        var pfStep = 0
        synchronized(lock) {
            val c = compiled.cfg
            deskEntry = enter && fromDesktop
            fromScale = state.scale
            fromRot = state.rot
            fromY = state.centerY
            fromMicros = state.micros
            fromContent = state.content
            fromBlur = state.blur
            if (enter) {
                state.photoAlpha = 0f
            }
            fromPhotoAlpha = state.photoAlpha
            toPhotoAlpha = if (enter) 1f else 0f
            entering = enter
            startAt = now + delayMs
            holdAt = 0L
            holdCount = 0
            running = true
            pfFrom = if (enter) AliveMaskFrames.lastFrameIndex() else AliveMaskFrames.indexOf(fromMicros)
            pfStep = if (enter) -c.step else c.step
        }
        AliveMaskFrames.prefetch(pfFrom, 8, pfStep)
    }

    fun snapTo(aod: Boolean, desktop: Boolean = false) = synchronized(lock) {
        running = false
        deskEntry = false
        holdAt = 0L
        holdCount = 0
        applyEnd(aod)
        if (desktop) {
            state.photoAlpha = 0f
            state.subjectAlpha = 0f
        }
        syncSettled()
        syncFrom()
    }

    fun reset() = snapTo(false)

    private fun syncFrom() {
        fromScale = state.scale
        fromRot = state.rot
        fromY = state.centerY
        fromMicros = state.micros
        fromContent = state.content
        fromBlur = state.blur
        fromPhotoAlpha = state.photoAlpha
    }

    private fun applyEnd(aod: Boolean) {
        val c = compiled.cfg
        state.scale = if (aod) c.scaleAod else SCALE_FULL
        state.rot = if (aod) c.rotAod else 0f
        state.centerY = if (aod) c.centerYAod else CENTER_Y_FULL
        state.micros = if (aod) 0L else c.endMicros
        state.frame = AliveMaskFrames.indexOf(state.micros)
        state.content = if (aod) c.contentAod else aspect / SCALE_FULL
        state.blur = if (aod) c.blurAod else 0f
        state.photoAlpha = if (aod) 1f else 0f
        state.subjectAlpha = if (aod) 0f else 1f
    }

    private fun elapsed(now: Long): Long =
        (if (holdAt != 0L) holdAt else now) - startAt

    fun hold(now: Long) = synchronized(lock) {
        if (holdAt == 0L) holdAt = now
        holdCount++
    }

    fun settle(now: Long) = synchronized(lock) {
        holdCount = 0
        if (holdAt != 0L) {
            startAt += now - holdAt
            holdAt = 0L
        }
        if (!running) return@synchronized
        val total = if (entering) compiled.cfg.enterGeomTotalMs else compiled.cfg.exitGeomTotalMs
        if (now - startAt >= total) {
            applyEnd(entering)
            if (!entering) state.photoAlpha = toPhotoAlpha
            running = false
            syncSettled()
        }
    }

    fun sample(now: Long): State = sampleInto(now, state, prefetch = true)

    fun sampleInto(now: Long, out: State, prefetch: Boolean = false): State {
        var pfFrame = -1
        var pfStep = 0
        synchronized(lock) {
            if (!running) {
                out.scale = settled.scale
                out.rot = settled.rot
                out.centerY = settled.centerY
                out.micros = settled.micros
                out.frame = settled.frame
                out.content = settled.content
                out.blur = settled.blur
                out.photoAlpha = settled.photoAlpha
                out.subjectAlpha = settled.subjectAlpha
                return out
            }
            val cs = compiled
            val c = cs.cfg
            val t = elapsed(now).coerceAtLeast(0L)

            val ps = (if (entering) cs.enterScale else cs.exitScale).sample(t)
            val py = (if (entering) cs.enterPosY else cs.exitPosY).sample(t)
            val pr = (if (entering) cs.enterRot else cs.exitRot).sample(t)
            val pc = (if (entering) cs.enterContent else cs.exitContent).sample(t)
            val pb = (if (entering) cs.enterBlur else cs.exitBlur).sample(t)
            val pa = DEFAULT_CURVE.getInterpolation((t.toFloat() / PHOTO_ALPHA_MS).coerceIn(0f, 1f))

            val toScale = if (entering) c.scaleAod else SCALE_FULL
            val toY = if (entering) c.centerYAod else CENTER_Y_FULL
            val toRot = if (entering) c.rotAod else 0f
            val toContent = if (entering) c.contentAod else aspect / SCALE_FULL
            val toBlur = if (entering) c.blurAod else 0f

            out.scale = fromScale + (toScale - fromScale) * ps
            out.centerY = fromY + (toY - fromY) * py
            out.rot = fromRot + (toRot - fromRot) * pr
            out.content = fromContent + (toContent - fromContent) * pc
            out.blur = fromBlur + (toBlur - fromBlur) * pb
            out.photoAlpha = fromPhotoAlpha + (toPhotoAlpha - fromPhotoAlpha) * pa
            out.subjectAlpha = if (deskEntry) 0f else (1f - out.photoAlpha).coerceIn(0f, 1f)

            val pm = (t.toFloat() / c.maskDurationMs).coerceIn(0f, 1f)
            val toMicros = if (entering) 0L else c.endMicros
            out.micros = (fromMicros + (toMicros - fromMicros) * pm).toLong()
            out.frame = AliveMaskFrames.indexOf(out.micros)

            if (prefetch) {
                pfFrame = out.frame
                pfStep = if (entering) -c.step else c.step
            }
        }
        if (pfFrame >= 0) AliveMaskFrames.prefetch(pfFrame, 6, pfStep)
        return out
    }

    private fun syncSettled() {
        settled.scale = state.scale
        settled.rot = state.rot
        settled.centerY = state.centerY
        settled.micros = state.micros
        settled.frame = state.frame
        settled.content = state.content
        settled.blur = state.blur
        settled.photoAlpha = state.photoAlpha
        settled.subjectAlpha = state.subjectAlpha
    }

    fun isAodSide(mode: Int): Boolean = running || mode == 0
}
