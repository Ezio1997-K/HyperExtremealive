package com.frederic22.hyperextreme.hook.infinity

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.withSign

/** 小米桌面默认步长为 -1；0 表示该轴不滚动。 */
internal object InfinityLauncherOffset {
    fun centered(offset: Float, step: Float): Float {
        if (!offset.isFinite() || !step.isFinite() || step == 0f) return 0f
        if (step < 0f && step != -1f) return 0f
        return offset.coerceIn(0f, 1f) - 0.5f
    }
}

/** 裁剪空间双层视差变换（背景轻微平移+倾斜+过扫描防黑边，前景星空/多面体更大幅移动）。 */
internal object InfinityParallax {
    fun background(matrix: FloatArray, motion: InfinityMotion) {
        val x = motion.desktopX()
        val y = motion.desktopY()
        val angle = Math.toRadians((x * 1.5f).toDouble())
        val scale = 1f + 0.09f * max(abs(x), abs(y))
        val cosine = (cos(angle) * scale).toFloat()
        val sine = (sin(angle) * scale).toFloat()
        val dx = x * 0.055f
        val dy = y * 0.035f + x * 0.02f
        var column = 0
        while (column < 16) {
            val a = matrix[column]
            val b = matrix[column + 1]
            val w = matrix[column + 3]
            matrix[column] = cosine * a - sine * b + dx * w
            matrix[column + 1] = sine * a + cosine * b + dy * w
            column += 4
        }
    }

    fun foreground(matrix: FloatArray, motion: InfinityMotion) {
        val dx = motion.desktopX() * 0.1f
        val dy = motion.desktopY() * 0.06f
        var column = 0
        while (column < 16) {
            val w = matrix[column + 3]
            matrix[column] += dx * w
            matrix[column + 1] += dy * w
            column += 4
        }
    }
}

/** 桌面页面视差 + 实时跟手拖动 + 松手指数阻尼回弹。 */
internal class InfinityDesktopFollow(private var home: Boolean) {
    private var dragging = false
    private var activeGestureId = 0
    private var pageMovedX = false
    private var pageMovedY = false
    private var anchorPending = false
    private var pageX = 0f
    private var pageY = 0f
    private var anchorX = 0f
    private var anchorY = 0f
    private var downX = 0f
    private var downY = 0f
    private var dragX = 0f
    private var dragY = 0f
    private var x = 0f
    private var y = 0f
    private var last = -1L

    fun scene(value: Boolean, animate: Boolean) {
        home = value
        cancel()
        pageX = 0f
        pageY = 0f
        anchorPending = true
        if (!animate) {
            x = targetX()
            y = targetY()
        }
    }

    fun page(horizontal: Float, vertical: Float, time: Long) {
        if (!home || !horizontal.isFinite() || !vertical.isFinite()) return
        advance(time)
        if (anchorPending) {
            anchorX = horizontal
            anchorY = vertical
            anchorPending = false
            pageX = 0f
            pageY = 0f
            return
        }
        val nextX = clamp(-(horizontal - anchorX) * 2f)
        val nextY = clamp(-(vertical - anchorY) * 2f)
        if (dragging) {
            pageMovedX = pageMovedX || abs(nextX - pageX) > 0.0001f
            pageMovedY = pageMovedY || abs(nextY - pageY) > 0.0001f
        }
        pageX = nextX
        pageY = nextY
    }

    fun touch(action: Int, px: Float, py: Float, time: Long) {
        if (!home) return
        advance(time)
        if (!px.isFinite() || !py.isFinite()) {
            cancel()
            return
        }
        when (action) {
            0 -> {
                downX = px; downY = py
                dragX = 0f; dragY = 0f
                pageMovedX = false; pageMovedY = false
                dragging = true
            }
            2 -> if (dragging) {
                dragX = clamp((px - downX) * 2f)
                dragY = clamp((py - downY) * 2f)
            }
            1, 3, 5, 6 -> cancel()
        }
    }

    fun touchSnapshot(
        gestureId: Int,
        action: Int,
        anchorDownX: Float,
        anchorDownY: Float,
        px: Float,
        py: Float,
        pressed: Boolean,
        time: Long,
    ) {
        if (!home) return
        advance(time)
        if (!px.isFinite() || !py.isFinite() || !anchorDownX.isFinite() || !anchorDownY.isFinite()) {
            cancel()
            return
        }
        if (!pressed || action == 1 || action == 3 || action == 5 || action == 6) {
            cancel()
            return
        }
        // 若接收端漏读了 ACTION_DOWN，收到带 pressed=true 的快照时立即用 downX/downY 恢复拖动锚点
        if (!dragging || (gestureId > 0 && gestureId != activeGestureId) || action == 0) {
            activeGestureId = gestureId
            downX = anchorDownX
            downY = anchorDownY
            pageMovedX = false
            pageMovedY = false
            dragging = true
        }
        dragX = clamp((px - downX) * 2f)
        dragY = clamp((py - downY) * 2f)
    }

    fun cancel() {
        dragging = false
        activeGestureId = 0
        dragX = 0f
        dragY = 0f
        pageMovedX = false
        pageMovedY = false
    }

    fun reset() {
        cancel()
        pageX = 0f
        pageY = 0f
    }

    private fun targetX(): Float = if (home) clamp(pageX + if (dragging && !pageMovedX) dragX else 0f) else 0f
    private fun targetY(): Float = if (home) clamp(pageY + if (dragging && !pageMovedY) dragY else 0f) else 0f

    fun advance(time: Long) {
        if (time < last) return
        if (last >= 0L) {
            val seconds = (time - last) / 1_000_000_000.0
            val blend = 1f - exp(-seconds * if (dragging) 22.0 else 12.0).toFloat()
            x = approach(x, targetX(), blend)
            y = approach(y, targetY(), blend)
        }
        last = time
    }

    fun x(): Float = x
    fun y(): Float = y
    fun active(): Boolean = dragging || x != targetX() || y != targetY()

    private fun approach(value: Float, target: Float, blend: Float): Float {
        val next = value + (target - value) * blend
        return if (abs(target - next) < 0.0001f) target else next
    }

    private fun clamp(value: Float): Float = value.coerceIn(-1f, 1f)
}

/** S8 / N8 三态事件时间驱动动画核心（scene: 0=AOD, 1=LOCK, 2=HOME）。 */
internal open class InfinityMotion(variant: Int, initial: Int) {

    val theme: Int = variant - 801
    val values = FloatArray(6)
    val reveal: FloatArray
    val shift: FloatArray

    private val from = FloatArray(6)
    private val target = FloatArray(6)
    private val direction: Float
    private val entranceShift: Float

    private var last = -1L
    private var start = -1L
    private var gyroTime = -1L
    private var gyroMovement = -1L
    private var scene = initial
    private var previousScene = initial
    private var angle = 0f
    private var fromAngle = 0f
    private var targetAngle = 0f
    private var gyro = 0f
    private var gyroTarget = 0f
    private var tilt = 0f
    private var enterFrom = 1f
    private var enterTarget = 1f
    private var enter = 1f
    private var homeToAod = false
    private var running = false
    private var downX = 0f
    private var downTime = -1L
    private var touchGestureId = 0
    private val desktop = InfinityDesktopFollow(initial == 2)
    private var gestureEnabled = true
    private var gyroEnabled = true

    init {
        require(InfinityThemeCatalog.supports(variant)) { "Infinity variant: $variant" }
        require(initial in 0..2) { "Infinity scene: $initial" }
        reveal = FloatArray(InfinityThemeCatalog.LAYERS[theme])
        shift = FloatArray(reveal.size)
        direction = if (theme == 3 || theme == 5) -1f else 1f
        entranceShift = if (theme == 1) 0.1f else 0.3f
        settle(initial)
    }

    fun configureInput(gesture: Boolean, gyroOn: Boolean) {
        gestureEnabled = gesture
        gyroEnabled = gyroOn
        if (!gesture) {
            cancelTouch()
            desktop.reset()
        }
        if (!gyroOn) {
            gyroTime = -1L
            tilt = 0f
            gyroTarget = 0f
        }
    }

    fun gestureEnabled(): Boolean = gestureEnabled

    private fun targets(next: Int) {
        target[LOCK] = if (next == 1) 1f else 0f
        target[HOME] = if (next == 2) 1f else 0f
        target[AOD] = if (next == 0) 1f else 0f
        target[STAR] = if (next == 2) 0.5f else 0.8f
        target[PLUS] = if (next == 2) 0f else 1f
        target[EXIT] = if (next == 1) 0f else 1f
    }

    private fun settle(next: Int) {
        targets(next)
        System.arraycopy(target, 0, values, 0, values.size)
        enter = 1f; enterFrom = 1f; enterTarget = 1f
        homeToAod = false
        reveal.fill(1f)
        shift.fill(0f)
        running = false
    }

    open fun change(next: Int, animate: Boolean) {
        if (next !in 0..2) return
        if (!animate) {
            cancelTouch()
            desktop.scene(next == 2, false)
            previousScene = scene
            scene = next
            settle(next)
            return
        }
        if (next == scene) return
        cancelTouch()
        desktop.scene(next == 2, true)
        val transientLockFromAod = scene == 1 && next == 2 && previousScene == 0 && running &&
            (start < 0L || last < 0L || (last - start) < 350_000_000L)
        System.arraycopy(values, 0, from, 0, values.size)
        targets(next)
        if (transientLockFromAod) {
            from[LOCK] = 0f; values[LOCK] = 0f
            from[EXIT] = 1f; values[EXIT] = 1f
            reveal.fill(1f)
            enter = 1f; enterFrom = 1f
        }
        homeToAod = scene == 2 && next == 0
        if (next == 1 && values[EXIT] > 0.999f) {
            reveal.fill(0f)
            enter = 0f
            // S8 星云（801–806）AOD → 锁屏入场由 reveal 链式展开驱动；清零 EXIT 起点，
            // 避免 exit*exitX 与 reveal 位移反向拉扯导致轻微回弹（LOCK → HOME / LOCK → AOD 离场散开保留）。
            if (scene == 0 && theme <= 5) {
                from[EXIT] = 0f
                values[EXIT] = 0f
            }
        }
        enterFrom = enter
        enterTarget = 1f
        fromAngle = angle
        targetAngle = angle + (if (homeToAod) 22f else 10f) * direction
        // 统一在下一帧 advance(frameTimeNanos) 锚定起点，避免 System.nanoTime 与 vsync 时钟偏差
        start = -1L
        previousScene = scene
        scene = next
        running = true
        if (next == 0) {
            gyroTime = -1L
            gyroTarget = 0f
            tilt = 0f
        }
    }

    open fun advance(time: Long) {
        val now = if (last >= 0L && time < last) last else time
        desktop.advance(now)
        val dt = if (last < 0L) 0.0 else (now - last) / 1_000_000_000.0
        if (start < 0L) start = now
        val elapsed = max(0.0, (now - start) / 1_000_000.0)
        if (running) {
            for (i in values.indices) {
                var duration = when {
                    i <= AOD -> if (i == AOD) 617f else 600f
                    i == EXIT -> 750f
                    else -> 1000f
                }
                if (homeToAod && i <= AOD) duration = 1200f
                val t = curve((elapsed / duration).toFloat(), (homeToAod && i <= AOD) || i == EXIT || i == AOD)
                values[i] = from[i] + (target[i] - from[i]) * t
            }
            angle = fromAngle + (targetAngle - fromAngle) *
                curve((elapsed / if (homeToAod) 1600f else 2000f).toFloat(), false)
            enter = enterFrom + (enterTarget - enterFrom) * curve((elapsed / 650f).toFloat(), true)
        }
        if (dt > 0.0) {
            val step = min(dt, 0.05).toFloat()
            gyro += (gyroTarget - gyro) * (1f - exp((-step * 8f).toDouble()).toFloat())
            val wanted = (tilt * 1.3f).coerceIn(-0.1f, 0.1f)
            val revealFollow = (1.0 - 0.8.pow((step * 60f).toDouble())).toFloat()
            val shiftFollow = (1.0 - 0.91.pow((step * 60f).toDouble())).toFloat()
            if (reveal.isNotEmpty()) {
                when {
                    theme <= 1 -> {
                        chain(0, reveal.size / 2, 1, wanted, revealFollow, shiftFollow)
                        chain(reveal.size - 1, reveal.size / 2 - 1, -1, wanted, revealFollow, shiftFollow)
                    }
                    theme == 3 -> chain(reveal.size - 1, -1, -1, wanted, revealFollow, shiftFollow)
                    else -> chain(0, reveal.size, 1, wanted, revealFollow, shiftFollow)
                }
            }
            if (dt > 2.5) {
                reveal.fill(enter)
                shift.fill(wanted)
                gyro = gyroTarget
            }
        }
        if (running && elapsed >= 2500.0) {
            running = false
            System.arraycopy(target, 0, values, 0, 6)
            reveal.fill(enterTarget)
            angle = targetAngle
            if (scene == 0) {
                gyro = 0f
                gyroTarget = 0f
                tilt = 0f
            }
        }
        last = now
    }

    private fun chain(begin: Int, end: Int, step: Int, wanted: Float, revealFollow: Float, shiftFollow: Float) {
        var i = begin
        while (i != end) {
            val r = if (i == begin) enter else reveal[i - step]
            val s = if (i == begin) wanted else shift[i - step]
            reveal[i] += (r - reveal[i]) * revealFollow
            shift[i] += (s - shift[i]) * shiftFollow
            if (abs(r - reveal[i]) < 0.001f) reveal[i] = r
            if (abs(s - shift[i]) < 0.0001f) shift[i] = s
            i += step
        }
    }

    fun gyroscope(x: Float, y: Float, time: Long, landscape: Boolean = false, sensitivity: Int = 0) {
        if (!gyroEnabled || scene == 0 || !x.isFinite() || !y.isFinite() || time <= gyroTime) return
        val axis = if (landscape) x else y
        if (gyroMovement < 0L || abs(axis) > 0.05f) gyroMovement = time
        if (gyroTime >= 0L) {
            val dt = (time - gyroTime) / 1_000_000_000.0
            if (dt > 0.0 && dt < 0.25) {
                val gain = 2.0.pow(sensitivity.coerceIn(-50, 50) / 50.0).toFloat()
                tilt = if (scene == 1 && time - gyroMovement > 5_000_000_000L) {
                    0f
                } else {
                    (tilt + (axis * dt).toFloat() * gain).coerceIn(-1f, 1f)
                }
                gyroTarget = tilt * if (scene == 1) 18f else 40f
            }
        }
        gyroTime = time
    }

    fun desktopX(): Float = desktop.x()
    fun desktopY(): Float = desktop.y()
    fun desktopRotation(): Float = desktopX() * 12f
    fun rotation(): Float = gyro - angle + desktopRotation()
    fun starAlpha(): Float = values[STAR] * aodStarGain()
    fun aodStarGain(): Float = 1f + 0.6f * values[AOD]
    protected fun interaction(): Float = gyro
    fun layerShift(i: Int): Float = shift[i] + (1f - reveal[i]) * direction * entranceShift

    fun follow(x: Float, y: Float, time: Long) {
        if (gestureEnabled) desktop.page(x, y, time)
    }

    open fun swipe(distance: Float) {
        if (!gestureEnabled || scene == 0 || !distance.isFinite() || abs(distance) < 0.04f) return
        System.arraycopy(values, 0, from, 0, 6)
        targets(scene)
        fromAngle = angle
        targetAngle = angle + 10f.withSign(distance)
        enterFrom = enter
        homeToAod = false
        start = last
        running = true
    }

    fun touch(action: Int, x: Float, y: Float, time: Long) {
        if (!gestureEnabled || scene == 0) return
        if (!x.isFinite() || !y.isFinite()) {
            cancelTouch()
            return
        }
        if (action == 0) {
            downX = x
            downTime = time
        } else if (downTime < 0L) {
            return
        }
        if (scene == 2) {
            desktop.touch(action, x, y, time)
        } else if (action == 1 && time >= downTime && time - downTime < 500_000_000L) {
            swipe(downX - x)
        }
        if (action == 1 || action == 3 || action == 5 || action == 6) cancelTouch()
    }

    fun touchSnapshot(
        gestureId: Int,
        action: Int,
        anchorDownX: Float,
        anchorDownY: Float,
        x: Float,
        y: Float,
        pressed: Boolean,
        time: Long,
    ) {
        if (!gestureEnabled || scene == 0) return
        if (!x.isFinite() || !y.isFinite() || !anchorDownX.isFinite() || !anchorDownY.isFinite()) {
            cancelTouch()
            return
        }
        if (pressed) {
            if (downTime < 0L || (gestureId > 0 && gestureId != touchGestureId) || action == 0) {
                touchGestureId = gestureId
                downX = anchorDownX
                downTime = time
            }
        }
        if (scene == 2) {
            desktop.touchSnapshot(gestureId, action, anchorDownX, anchorDownY, x, y, pressed, time)
        } else if (!pressed && action == 1 && (downTime < 0L || (time >= downTime && time - downTime < 500_000_000L))) {
            swipe(anchorDownX - x)
        }
        if (!pressed || action == 1 || action == 3 || action == 5 || action == 6) {
            cancelTouch()
        }
    }

    fun cancelTouch() {
        downTime = -1L
        touchGestureId = 0
        desktop.cancel()
    }

    open fun pause() {
        cancelTouch()
        last = -1L
        gyroTime = -1L
    }

    /** 是否处于三态转场（AOD / 锁屏 / 桌面之间），用于驱动双份 Surface 同步绘制。 */
    open fun isTransitioning(): Boolean = running

    open fun active(): Boolean {
        if (running || desktop.active() || abs(gyroTarget - gyro) > 0.005f) return true
        val wanted = (tilt * 1.3f).coerceIn(-0.1f, 0.1f)
        for (s in shift) if (abs(s - wanted) > 0.0001f) return true
        return false
    }

    companion object {
        const val LOCK = 0
        const val HOME = 1
        const val AOD = 2
        const val STAR = 3
        const val PLUS = 4
        const val EXIT = 5

        fun create(variant: Int, scene: Int): InfinityMotion =
            if (variant >= 811) InfinityGeometryMotion(variant, scene) else InfinityMotion(variant, scene)

        fun curve(x: Float, layers: Boolean): Float {
            if (x <= 0f) return 0f
            if (x >= 1f) return 1f
            val x1 = if (layers) 0.17f else 0.33f
            val x2 = if (layers) 0.67f else 0.1f
            val y1 = if (layers) 0.17f else 0f
            var low = 0f
            var high = 1f
            repeat(16) {
                val t = (low + high) * 0.5f
                val u = 1f - t
                val at = 3f * u * u * t * x1 + 3f * u * t * t * x2 + t * t * t
                if (at < x) low = t else high = t
            }
            val t = (low + high) * 0.5f
            val u = 1f - t
            return 3f * u * u * t * y1 + 3f * u * t * t + t * t * t
        }
    }
}

/** Infinity 1.0 几何多面体三态轨道（mode 1 星空线框 / mode 2 多面体面片 / mode 3 渐变）。 */
internal class InfinityGeometryMotion(variant: Int, initial: Int) : InfinityMotion(variant, initial) {

    val geometry = FloatArray(9)
    val groups = FloatArray(5) { 1f }
    private val fromGroups = FloatArray(5) { 1f }
    private val fromGeometry = FloatArray(9)
    private val targetGeometry = FloatArray(9)
    private val starProfile = (variant - 811) % 2 == 0
    private var mode = modeOf(initial)
    private var start = -1L
    private var elapsed = 0f
    private var moving = false
    private var scene = initial
    private var previousScene = initial
    private var gestureAngle = 0f
    private var gestureFrom = 0f
    private var gestureTarget = 0f
    private var gestureStart = -1L
    private var last = -1L
    private var gesturing = false

    init {
        targets(mode)
        System.arraycopy(targetGeometry, 0, geometry, 0, geometry.size)
    }

    private fun modeOf(s: Int): Int =
        if (s == 0) 1 else if (starProfile) (if (s == 1) 1 else 2) else (if (s == 1) 2 else 3)

    private fun targets(next: Int) {
        targetGeometry.fill(0f)
        targetGeometry[SCALE] = when (next) { 1 -> 1f; 2 -> 1.1f; else -> 1.5f }
        targetGeometry[ROTATE] = when (next) { 1 -> 35f; 2 -> 0f; else -> -20f }
        targetGeometry[LOCK_BG] = if (next == 2) 1f else 0f
        targetGeometry[HOME_BG] = if (next == 3) 1f else 0f
        targetGeometry[FACES] = if (next == 2) 0.5f else 0f
        targetGeometry[DOTS] = if (next == 1) 1f else 0f
        targetGeometry[LINES] = if (next == 1) 0.8f else 0f
        targetGeometry[STARS] = if (next == 1) 1f else 0f
        targetGeometry[BRIGHT] = when (next) { 1 -> 0.4f; 2 -> 0.5f; else -> 0.6f }
    }

    override fun change(next: Int, animate: Boolean) {
        if (animate && next == scene) return
        val displayedRotation = geometry[ROTATE] + rotationY() - desktopRotation()
        val transientLockFromAod = animate && scene == 1 && next == 2 && previousScene == 0 && moving && elapsed < 350f
        val prev = scene
        super.change(next, animate)
        previousScene = prev
        scene = next
        if (next == 0) {
            gestureAngle = 0f
            gesturing = false
        }
        val destination = modeOf(next)
        if (animate && destination == mode && next != 0) return
        mode = destination
        targets(mode)
        val visibleStars = geometry[DOTS] > 0f || geometry[STARS] > 0f || geometry[LINES] > 0f
        for (i in groups.indices) fromGroups[i] = if (visibleStars) groups[i] else 0f
        System.arraycopy(geometry, 0, fromGeometry, 0, geometry.size)
        if (transientLockFromAod) {
            fromGeometry[LOCK_BG] = 0f; geometry[LOCK_BG] = 0f
            fromGeometry[FACES] = 0f; geometry[FACES] = 0f
        }
        if (next == 0) {
            fromGeometry[ROTATE] = displayedRotation
            if (animate) geometry[ROTATE] = displayedRotation
        }
        moving = animate
        start = -1L
        elapsed = 0f
        if (!animate) {
            System.arraycopy(targetGeometry, 0, geometry, 0, geometry.size)
            groups.fill(1f)
        }
    }

    override fun advance(time: Long) {
        val now = if (last >= 0L && time < last) last else time
        super.advance(now)
        last = now
        if (gesturing) {
            if (gestureStart < 0L) gestureStart = now
            val t = (now - gestureStart) / 1_000_000_000f
            gestureAngle = gestureFrom + (gestureTarget - gestureFrom) * curve(t, false)
            if (t >= 1f) gesturing = false
        }
        if (!moving) return
        if (start < 0L) start = now
        elapsed = max(0f, (now - start) / 1_000_000f)
        for (i in geometry.indices) {
            var delay = 0f
            var duration = when (mode) { 1 -> 3500f; 2 -> 2100f; else -> 1667f }
            if (i == FACES && mode == 2) {
                delay = 400f; duration = 1600f
            } else if (i == LOCK_BG || i == HOME_BG) {
                delay = if (mode == 3 && i == HOME_BG) 133f else 0f
                duration = if (mode == 3) 900f else 1000f
            } else if ((i == DOTS || i == STARS || i == LINES) && mode == 2) {
                delay = 750f; duration = 700f
            }
            val t = curve((elapsed - delay) / duration, false)
            geometry[i] = fromGeometry[i] + (targetGeometry[i] - fromGeometry[i]) * t
        }
        for (i in 0 until 5) {
            groups[i] = if (mode == 1) {
                fromGroups[i] + (1f - fromGroups[i]) * curve((elapsed - (220f + i * 120f)) / 2500f, false)
            } else {
                1f
            }
        }
        if (elapsed >= when (mode) { 1 -> 4000f; 2 -> 2100f; else -> 1667f }) {
            moving = false
            System.arraycopy(targetGeometry, 0, geometry, 0, geometry.size)
            groups.fill(1f)
        }
    }

    fun pulseDots(): Float {
        if (!moving || mode == 1) return 0f
        val peak = if (mode == 2) 750f else 667f
        val fadeStart = if (mode == 2) 750f else 867f
        val fadeDuration = if (mode == 2) 700f else 800f
        return curve(elapsed / peak, false) * (1f - curve((elapsed - fadeStart) / fadeDuration, false))
    }

    fun pulseLines(): Float {
        if (!moving || mode == 1) return 0f
        val peak = if (mode == 2) 750f else 367f
        val fadeDuration = if (mode == 2) 700f else 900f
        return (if (mode == 2) 0.8f else 0.5f) *
            curve(elapsed / peak, false) * (1f - curve((elapsed - peak) / fadeDuration, false))
    }

    override fun swipe(distance: Float) {
        if (!gestureEnabled() || scene == 0 || !distance.isFinite() || abs(distance) < 0.04f) return
        gestureFrom = gestureAngle
        gestureTarget = gestureAngle + 20f.withSign(distance)
        gestureStart = -1L
        gesturing = true
    }

    fun rotationY(): Float = (if (scene == 0) 0f else interaction() + gestureAngle) + desktopRotation()

    override fun pause() {
        super.pause()
        last = -1L
    }

    override fun isTransitioning(): Boolean = moving || super.isTransitioning()

    override fun active(): Boolean = moving || gesturing || super.active()

    companion object {
        const val SCALE = 0
        const val ROTATE = 1
        const val LOCK_BG = 2
        const val HOME_BG = 3
        const val FACES = 4
        const val DOTS = 5
        const val LINES = 6
        const val STARS = 7
        const val BRIGHT = 8
    }
}
