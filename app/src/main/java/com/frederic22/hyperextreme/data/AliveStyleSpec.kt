package com.frederic22.hyperextreme.data

import androidx.annotation.DrawableRes
import com.frederic22.hyperextreme.R

/**
 * Alive 壁纸全部息屏样式的只读注册表。
 *
 * 样式顺序与 ID 与 [AliveStore] 一一对应：
 * * `0` 启航（透镜圆球）
 * * `1` 留光（`leave_light` 相纸遮罩）
 * * `2` 星月（`moon`）
 * * `3` 轻启（`door`）
 * * `4` 山脉（`mountain`）
 * * `5` 银河（`galaxy`）
 *
 * 2~5 号样式的遮罩参数与动画曲线对齐 OpenAlive `PhotoStyle.java`，共用上游
 * `LIUGUANG_FRAG` + `BLEND_FRAG_LIUGUANG` + `blurSource` 渲染管线。
 */
internal object AliveStyleSpec {

    /** 单条动画轨道：时长、起始延迟、cubic-bezier 控制点（null 表示默认 AccelerateDecelerate）。 */
    data class TrackSpec(
        val durationMs: Long,
        val delayMs: Long = 0L,
        val x1: Float = Float.NaN,
        val y1: Float = Float.NaN,
        val x2: Float = Float.NaN,
        val y2: Float = Float.NaN,
    ) {
        val hasBezier: Boolean get() = !x1.isNaN()
    }

    /** 遮罩类样式（1~5）的完整参数定义（所有遮罩统一 720×720）。 */
    data class MaskConfig(
        val folder: String,
        /** 遮罩帧边长（统一 720）。 */
        val size: Int,
        /** 编号帧数量（`000.rgbz`..`(frames-1).rgbz`）。 */
        val frames: Int,
        val fps: Int,
        val endMicros: Long,
        /** 帧量化步长：`leave_light` 120fps 用 2（只播偶数帧），其余 60fps 用 1。 */
        val step: Int,
        /** true = 使用 `start.rgbz`（索引 0）与 `end.rgbz`（末索引）；false = 直接用 `000..last`。 */
        val useStartEnd: Boolean,
        /** true = R 通道含衬纸需要 `rearOff` 偏移（仅留光为 true，其余样式 R 通道为空）。 */
        val hasRear: Boolean = false,
        val scaleAod: Float,
        val rotAod: Float,
        val contentAod: Float,
        val blurAod: Float,
        val centerYAod: Float,
        /** `BLEND_FRAG_LIUGUANG` 里的 `uHalfWidthRatio`（留光相纸窄边 `170/720`，其余 0.5）。 */
        val halfWidthRatio: Float,
        /** 三界混合时长：进 AOD / 出 AOD。 */
        val blendEnterMs: Long,
        val blendExitMs: Long,
        /** 各通道轨道（enter = 锁屏/桌面→AOD；exit = AOD→锁屏/桌面）。 */
        val enterScale: TrackSpec,
        val exitScale: TrackSpec,
        val enterPosY: TrackSpec,
        val exitPosY: TrackSpec,
        val enterRot: TrackSpec,
        val exitRot: TrackSpec,
        val enterContent: TrackSpec,
        val exitContent: TrackSpec,
        val enterBlur: TrackSpec,
        val exitBlur: TrackSpec,
        /** 静态预览图的模糊半径缩放（与 CPU boxBlur 口径匹配）。 */
        val previewBlurScale: Float = 1.0f,
    ) {
        /** 缓存中实际总帧数（启用 start/end 时首尾各多 1 帧）。 */
        val totalFrames: Int get() = if (useStartEnd) frames + 2 else frames

        /** 遮罩时间轴总时长（ms）。 */
        val maskDurationMs: Long get() = (endMicros / 1000L).coerceAtLeast(1L)

        /** 进 AOD 几何总时长（ms）。 */
        val enterGeomTotalMs: Long
            get() = maxOf(
                enterScale.durationMs + enterScale.delayMs,
                enterPosY.durationMs + enterPosY.delayMs,
                enterRot.durationMs + enterRot.delayMs,
                enterContent.durationMs + enterContent.delayMs,
                enterBlur.durationMs + enterBlur.delayMs,
                maskDurationMs,
            )

        /** 出 AOD 几何总时长（ms）。 */
        val exitGeomTotalMs: Long
            get() = maxOf(
                exitScale.durationMs + exitScale.delayMs,
                exitPosY.durationMs + exitPosY.delayMs,
                exitRot.durationMs + exitRot.delayMs,
                exitContent.durationMs + exitContent.delayMs,
                exitBlur.durationMs + exitBlur.delayMs,
                maskDurationMs,
            )
    }

    data class Entry(
        val id: Int,
        val label: String,
        @DrawableRes val previewRes: Int,
        val mask: MaskConfig?,
    )

    private val DEFAULT_400 = TrackSpec(400L)

    val entries: List<Entry> = listOf(
        Entry(
            id = AliveStore.STYLE_QIHANG,
            label = "启航",
            previewRes = R.drawable.alive_style_qihang,
            mask = null,
        ),
        // 留光：完全保留上游 AliveLiuguang / AliveMaskFrames 的既有实测参数，零行为偏移
        Entry(
            id = AliveStore.STYLE_LIUGUANG,
            label = "留光",
            previewRes = R.drawable.alive_style_liuguang,
            mask = MaskConfig(
                folder = "leave_light",
                size = 720,
                frames = 61,
                fps = 120,
                endMicros = 483_667L,
                step = 2,
                useStartEnd = false,
                hasRear = true,
                scaleAod = 0.70486f,
                rotAod = -5f,
                contentAod = 1f,
                blurAod = 0f,
                centerYAod = 0.335f,
                halfWidthRatio = 170f / 720f,
                blendEnterMs = 567L,
                blendExitMs = 567L,
                enterScale = TrackSpec(517L, 50L, 0.28f, 0f, 0.33f, 1f),
                exitScale = TrackSpec(450L, 0L, 0.28f, 0f, 0.33f, 1f),
                enterPosY = TrackSpec(517L, 50L, 0.28f, 0f, 0.33f, 1f),
                exitPosY = TrackSpec(450L, 0L, 0.28f, 0f, 0.33f, 1f),
                enterRot = TrackSpec(167L, 0L, 0.33f, 0f, 0.67f, 1f),
                exitRot = TrackSpec(450L, 0L, 0.28f, 0f, 0.33f, 1f),
                enterContent = DEFAULT_400,
                exitContent = DEFAULT_400,
                enterBlur = DEFAULT_400,
                exitBlur = DEFAULT_400,
            ),
        ),
        // 星月：OpenAlive PhotoStyle(2, "moon", 720, 32, 60, 516667, 0, 22, 0.986, 2.34, ...)
        Entry(
            id = AliveStore.STYLE_MOON,
            label = "星月",
            previewRes = R.drawable.alive_style_moon,
            mask = MaskConfig(
                folder = "moon",
                size = 720,
                frames = 32,
                fps = 60,
                endMicros = 516_667L,
                step = 1,
                useStartEnd = true,
                scaleAod = 0.986f,
                rotAod = 0f,
                contentAod = 2.34f,
                blurAod = 22f,
                centerYAod = 0.335f,
                halfWidthRatio = 0.5f,
                blendEnterMs = 743L,
                blendExitMs = 553L,
                enterScale = TrackSpec(567L, 176L, 0.32f, -0.04f, 0.1f, 1.01f),
                exitScale = TrackSpec(367L, 0L, 0.32f, 0.03f, 0.1f, 0.99f),
                enterPosY = TrackSpec(467L, 176L, 0.32f, 0.01f, 0.1f, 1f),
                exitPosY = TrackSpec(367L, 0L, 0.32f, 0.01f, 0.1f, 1f),
                enterRot = DEFAULT_400,
                exitRot = DEFAULT_400,
                enterContent = TrackSpec(600L, 0L, 0.33f, 0f, 0.67f, 1f),
                exitContent = TrackSpec(533L, 0L, 0.37f, 0.01f, 0.34f, 1f),
                enterBlur = TrackSpec(600L, 0L, 0.33f, 0f, 0.67f, 1f),
                exitBlur = TrackSpec(533L, 0L, 0.37f, 0.01f, 0.34f, 1f),
                previewBlurScale = 1.4f,
            ),
        ),
        // 轻启：OpenAlive PhotoStyle(3, "door", 720, 41, 60, 616667, 0, 100, 0.917, 2.34, ...)
        Entry(
            id = AliveStore.STYLE_DOOR,
            label = "轻启",
            previewRes = R.drawable.alive_style_door,
            mask = MaskConfig(
                folder = "door",
                size = 720,
                frames = 41,
                fps = 60,
                endMicros = 616_667L,
                step = 1,
                useStartEnd = true,
                scaleAod = 0.917f,
                rotAod = 0f,
                contentAod = 2.34f,
                blurAod = 100f,
                centerYAod = 0.335f,
                halfWidthRatio = 0.5f,
                blendEnterMs = 733L,
                blendExitMs = 717L,
                enterScale = TrackSpec(533L, 200L, 0.25f, 0f, 0.25f, 1f),
                exitScale = TrackSpec(267L, 133L, 0.06f, 0.12f, 0.25f, 1f),
                enterPosY = TrackSpec(433L, 200L, 0.25f, 0f, 0.25f, 1f),
                exitPosY = TrackSpec(250L, 133L, 0.06f, 0.12f, 0.25f, 1f),
                enterRot = DEFAULT_400,
                exitRot = DEFAULT_400,
                enterContent = TrackSpec(667L, 0L, 0.33f, 0f, 0.67f, 1f),
                exitContent = TrackSpec(717L, 0L, 0.17f, 0f, 0.25f, 1f),
                enterBlur = TrackSpec(667L, 0L, 0.33f, 0f, 0.67f, 1f),
                exitBlur = TrackSpec(717L, 0L, 0.25f, 0f, 0.25f, 1f),
                previewBlurScale = 0.45f,
            ),
        ),
        // 山脉：遮罩已离线统一降采样为 720×720（与 end.rgbz 一致，消除 5 槽缓存抖动）
        Entry(
            id = AliveStore.STYLE_MOUNTAIN,
            label = "山脉",
            previewRes = R.drawable.alive_style_mountain,
            mask = MaskConfig(
                folder = "mountain",
                size = 720,
                frames = 43,
                fps = 60,
                endMicros = 716_667L,
                step = 1,
                useStartEnd = true,
                scaleAod = 0.833f,
                rotAod = 0f,
                contentAod = 2.34f,
                blurAod = 100f,
                centerYAod = 0.335f,
                halfWidthRatio = 0.5f,
                blendEnterMs = 684L,
                blendExitMs = 750L,
                enterScale = TrackSpec(467L, 217L, 0.14f, 0f, 0.67f, 1f),
                exitScale = TrackSpec(483L, 0L, 0.25f, 0f, 0.25f, 1f),
                enterPosY = TrackSpec(433L, 217L, 0.14f, 0f, 0.33f, 0.95f),
                exitPosY = TrackSpec(483L, 0L, 0.25f, 0f, 0.25f, 1f),
                enterRot = DEFAULT_400,
                exitRot = DEFAULT_400,
                enterContent = TrackSpec(667L, 0L, 0.25f, 0f, 0.25f, 1f),
                exitContent = TrackSpec(750L, 0L, 0.25f, 0f, 0.25f, 1f),
                enterBlur = TrackSpec(667L, 0L, 0.25f, 0f, 0.25f, 1f),
                exitBlur = TrackSpec(750L, 0L, 0.25f, 0f, 0.25f, 1f),
                previewBlurScale = 0.45f,
            ),
        ),
        // 银河：遮罩已离线统一降采样为 720×720（与 end.rgbz 一致，消除 5 槽缓存抖动）
        Entry(
            id = AliveStore.STYLE_GALAXY,
            label = "银河",
            previewRes = R.drawable.alive_style_galaxy,
            mask = MaskConfig(
                folder = "galaxy",
                size = 720,
                frames = 56,
                fps = 60,
                endMicros = 916_667L,
                step = 1,
                useStartEnd = true,
                scaleAod = 0.833f,
                rotAod = 0f,
                contentAod = 2.34f,
                blurAod = 100f,
                centerYAod = 0.335f,
                halfWidthRatio = 0.5f,
                blendEnterMs = 800L,
                blendExitMs = 950L,
                enterScale = TrackSpec(533L, 267L, 0.14f, 0f, 0.1f, 1f),
                exitScale = TrackSpec(517L, 317L, 0.25f, 0f, 0.25f, 1f),
                enterPosY = TrackSpec(433L, 267L, 0.14f, 0f, 0.1f, 1f),
                exitPosY = TrackSpec(450L, 383L, 0.25f, 0f, 0.25f, 1f),
                enterRot = DEFAULT_400,
                exitRot = DEFAULT_400,
                enterContent = TrackSpec(600L, 0L, 0.25f, 0f, 0.25f, 1f),
                exitContent = TrackSpec(600L, 350L, 0.25f, 0f, 0.25f, 1f),
                enterBlur = TrackSpec(600L, 0L, 0.25f, 0f, 0.25f, 1f),
                exitBlur = TrackSpec(600L, 350L, 0.25f, 0f, 0.25f, 1f),
                previewBlurScale = 0.45f,
            ),
        ),
    )

    val labels: List<String> = entries.map { it.label }

    fun entryOf(style: Int): Entry = entries.firstOrNull { it.id == style } ?: entries.first()

    fun labelOf(style: Int): String = entryOf(style).label

    @DrawableRes
    fun previewResOf(style: Int): Int = entryOf(style).previewRes

    fun maskOf(style: Int): MaskConfig? = entryOf(style).mask

    fun isMaskStyle(style: Int): Boolean = maskOf(style) != null
}
