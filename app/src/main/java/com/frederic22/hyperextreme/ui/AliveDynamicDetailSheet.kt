package com.frederic22.hyperextreme.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.frederic22.hyperextreme.data.AliveDynamicStyleSpec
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

private const val ADYN_PREVIEW_SCALE = 0.62f
private val ADYN_CARD_RADIUS = 16.dp
private val ADYN_CHIP_RADIUS = 12.dp

/**
 * Alive 动态壁纸三级详情浮页（完全复用上游 Miuix [GlassBottomSheet] + 玻璃卡片骨架）。
 */
@Composable
internal fun AliveDynamicDetailSheet(
    show: Boolean,
    family: AliveDynamicStyleSpec.Family?,
    entry: AliveDynamicStyleSpec.Entry?,
    coverFile: File?,
    isActive: Boolean,
    darkMode: Boolean,
    keepLock: Boolean,
    continuous: Boolean,
    onSelectVariant: (Int) -> Unit,
    onDarkChange: (Boolean) -> Unit,
    onKeepLockChange: (Boolean) -> Unit,
    onContinuousChange: (Boolean) -> Unit,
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
        title = entry?.title ?: family?.title ?: "Alive动态壁纸",
        insideMargin = DpSize(24.dp, 0.dp),
        startAction = {
            IconButton(onClick = { haptic(); onDismiss() }) {
                AdynSheetCloseIcon()
            }
        },
    ) { innerPadding ->
        val slotW: Dp = with(density) { (screen.width * CARD_WIDTH_RATIO * ADYN_PREVIEW_SCALE).toDp() }
        val slotH: Dp = with(density) { (slotW.value * screen.height / screen.width).dp }
        val slotRadiusPx = rememberCardRadiusPx(
            with(density) { slotW.toPx() },
            screen.width.toFloat(),
        )
        val slotRadius: Dp = with(density) { slotRadiusPx.toDp() }
        val cover = rememberCover(coverFile, null)
        val glassSurface = rememberGlassCardSurface()

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(innerPadding)
                .padding(bottom = NavBarBottomGap),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(4.dp))

            Box(
                modifier = Modifier
                    .size(slotW, slotH)
                    .squircleClip(slotRadius)
                    .background(glassSurface)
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

            // 系列内款式胶囊列表（MVP 单款也会显示当前色标，1B-2 扩充全量款式即自动铺开）
            if (family != null && entry != null) {
                val options = AliveDynamicStyleSpec.entriesOf(family)
                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for (option in options) {
                        val selected = option.variant == entry.variant
                        val pillBg by animateColorAsState(
                            targetValue = if (selected) {
                                MiuixTheme.colorScheme.primary
                            } else {
                                glassSurface
                            },
                            animationSpec = tween(BUTTON_FADE_MS),
                        )
                        val pillFg by animateColorAsState(
                            targetValue = if (selected) {
                                MiuixTheme.colorScheme.onPrimary
                            } else {
                                MiuixTheme.colorScheme.onSurface
                            },
                            animationSpec = tween(BUTTON_FADE_MS),
                        )
                        Row(
                            modifier = Modifier
                                .squircleClip(ADYN_CHIP_RADIUS)
                                .background(pillBg)
                                .clickable {
                                    if (!selected) {
                                        haptic()
                                        onSelectVariant(option.variant)
                                    }
                                }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(Color(option.swatchColor)),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = option.colorLabel,
                                style = MiuixTheme.textStyles.body2,
                                color = pillFg,
                            )
                        }
                    }
                }
            }

            // ── 系列自适应参数玻璃卡 ──
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 14.dp)
                    .squircleClip(ADYN_CARD_RADIUS)
                    .background(glassSurface),
            ) {
                AdynSheetSwitchRow(
                    title = "深色外观",
                    summary = "切换为该动态主题的深色配色与暗态材质",
                    checked = darkMode,
                    onCheckedChange = {
                        haptic()
                        onDarkChange(it)
                    },
                )
                if (entry?.supportsKeepLock == true) {
                    AdynSheetSwitchRow(
                        title = "桌面保持锁屏构图",
                        summary = "解锁到桌面后保持锁屏态球体/气泡构图",
                        checked = keepLock,
                        onCheckedChange = {
                            haptic()
                            onKeepLockChange(it)
                        },
                    )
                }
                if (entry?.supportsContinuous == true) {
                    val contSummary = if (entry.family == AliveDynamicStyleSpec.Family.VIDEO) {
                        "关闭后播满 8 秒缓停省电，开启则持续循环播放"
                    } else {
                        "关闭后转场完成即自动停帧省电，开启则持续缓慢流动"
                    }
                    AdynSheetSwitchRow(
                        title = "持续流动",
                        summary = contSummary,
                        checked = continuous,
                        onCheckedChange = {
                            haptic()
                            onContinuousChange(it)
                        },
                    )
                }
            }

            Spacer(Modifier.height(16.dp))

            val label = if (isActive) "取消应用" else "应用"
            val bg by animateColorAsState(
                targetValue = if (isActive) glassSurface else MiuixTheme.colorScheme.primary,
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
private fun AdynSheetSwitchRow(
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

@Composable
private fun AdynSheetCloseIcon() {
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
