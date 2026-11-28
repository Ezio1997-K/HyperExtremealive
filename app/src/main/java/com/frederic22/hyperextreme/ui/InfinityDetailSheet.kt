package com.frederic22.hyperextreme.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.frederic22.hyperextreme.data.InfinityStyleSpec
import com.frederic22.hyperextreme.ui.nav.NavBarBottomGap
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File

private const val INFINITY_PREVIEW_SCALE = 0.72f
private val INFINITY_CARD_RADIUS = 16.dp

/**
 * Infinity 壁纸三级详情浮页（完全复用上游 [AliveGroupSheet] 同款 [GlassBottomSheet] + Miuix 组件骨架）。
 *
 * 收口展示：
 * 1. 当前壁纸竖版预览与渲染范式简介；
 * 2. 「深色压暗 / 桌面滑动跟随 / 陀螺仪视差」三项开关（玻璃卡片容器，切换即生效）；
 * 3. 底部「应用 / 取消应用」主操作按钮。
 */
@Composable
internal fun InfinityDetailSheet(
    show: Boolean,
    entry: InfinityStyleSpec.Entry?,
    coverFile: File?,
    isActive: Boolean,
    darkMode: Boolean,
    gestureEnabled: Boolean,
    gyroEnabled: Boolean,
    onDarkChange: (Boolean) -> Unit,
    onGestureChange: (Boolean) -> Unit,
    onGyroChange: (Boolean) -> Unit,
    onToggleApply: () -> Unit,
    onDismiss: () -> Unit,
) {
    val haptic = rememberClickHaptic()
    val screen = rememberScreenSizePx()
    val density = LocalDensity.current

    GlassBottomSheet(
        onDismissRequest = onDismiss,
        show = show,
        backdrop = LocalPageBackdrop.current,
        title = entry?.title ?: "Infinity壁纸",
        insideMargin = DpSize(24.dp, 0.dp),
        startAction = {
            IconButton(onClick = { haptic(); onDismiss() }) {
                InfinitySheetCloseIcon()
            }
        },
    ) { innerPadding ->
        val slotW: Dp = with(density) { (screen.width * CARD_WIDTH_RATIO * INFINITY_PREVIEW_SCALE).toDp() }
        val slotH: Dp = with(density) { (slotW.value * screen.height / screen.width).dp }
        val slotRadiusPx = rememberCardRadiusPx(
            with(density) { slotW.toPx() },
            screen.width.toFloat(),
        )
        val slotRadius: Dp = with(density) { slotRadiusPx.toDp() }
        val cover = rememberCover(coverFile, null)

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(innerPadding)
                .padding(bottom = NavBarBottomGap),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(4.dp))

            // ── 壁纸竖版预览卡（与 AliveGroupSheet / CoverCard 同一套 squircle 圆角与描边）──
            Box(
                modifier = Modifier
                    .size(slotW, slotH)
                    .squircleClip(slotRadius)
                    .background(rememberGlassCardSurface())
                    .squircleStroke({ CARD_STROKE_WIDTH }, { CARD_STROKE }, slotRadius),
                contentAlignment = Alignment.Center,
            ) {
                CardImage(cover, Modifier.fillMaxSize())
            }

            if (entry != null) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = entry.summary,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // ── 参数开关卡（同 AliveGroupSheet 玻璃卡片容器）──
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 16.dp)
                    .squircleClip(INFINITY_CARD_RADIUS)
                    .background(rememberGlassCardSurface()),
            ) {
                InfinitySheetSwitchRow(
                    title = "深色压暗",
                    summary = "降低整体亮度至 75%",
                    checked = darkMode,
                    onCheckedChange = {
                        haptic()
                        onDarkChange(it)
                    },
                )
                InfinitySheetSwitchRow(
                    title = "桌面滑动跟随",
                    summary = "桌面翻页与跟手视差",
                    checked = gestureEnabled,
                    onCheckedChange = {
                        haptic()
                        onGestureChange(it)
                    },
                )
                InfinitySheetSwitchRow(
                    title = "陀螺仪视差",
                    summary = "随设备倾斜动态偏转视角",
                    checked = gyroEnabled,
                    onCheckedChange = {
                        haptic()
                        onGyroChange(it)
                    },
                )
            }

            Spacer(Modifier.height(16.dp))

            // ── 主按钮：应用 ⇄ 取消应用 ──
            val label = if (isActive) "取消应用" else "应用"
            val bg by animateColorAsState(
                targetValue = if (isActive) {
                    rememberGlassCardSurface()
                } else {
                    MiuixTheme.colorScheme.primary
                },
                animationSpec = tween(BUTTON_FADE_MS),
            )
            val fg by animateColorAsState(
                targetValue = if (isActive) {
                    MiuixTheme.colorScheme.primary
                } else {
                    MiuixTheme.colorScheme.onPrimary
                },
                animationSpec = tween(BUTTON_FADE_MS),
            )
            Button(
                onClick = { onToggleApply() },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColorsPrimary(
                    color = bg,
                    disabledColor = bg,
                    contentColor = fg,
                    disabledContentColor = fg,
                ),
            ) {
                Crossfade(targetState = label, animationSpec = tween(BUTTON_FADE_MS)) { text ->
                    Text(
                        text = text,
                        style = MiuixTheme.textStyles.button,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun InfinitySheetSwitchRow(
    title: String,
    summary: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.headline1,
            )
            Text(
                text = summary,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}

/** 顶栏 ✕（与 AliveGroupSheet / RasterGroupSheet 同一笔画口径）。 */
@Composable
private fun InfinitySheetCloseIcon() {
    val tint = MiuixTheme.colorScheme.onSurface
    Canvas(
        modifier = Modifier
            .size(24.dp)
            .semantics { this.contentDescription = "关闭" },
    ) {
        val stroke = 2.dp.toPx()
        drawLine(
            color = tint,
            start = Offset(size.width * 0.22f, size.height * 0.22f),
            end = Offset(size.width * 0.78f, size.height * 0.78f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = tint,
            start = Offset(size.width * 0.78f, size.height * 0.22f),
            end = Offset(size.width * 0.22f, size.height * 0.78f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}
