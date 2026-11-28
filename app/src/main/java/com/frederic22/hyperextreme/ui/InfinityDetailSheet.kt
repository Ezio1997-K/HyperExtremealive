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

private const val INFINITY_PREVIEW_SCALE = 0.62f
private val INFINITY_CARD_RADIUS = 16.dp
private val INFINITY_CHIP_RADIUS = 12.dp

/**
 * Infinity 壁纸三级详情浮页（完全复用上游 [AliveGroupSheet] 同款 [GlassBottomSheet] + Miuix 组件骨架）。
 *
 * 收口展示：
 * 1. 当前选中样式竖版预览与渲染简介（切换配色或几何两档时实时刷新）；
 * 2. 系列内配色选择器（横向色块胶囊）与几何多面体专属「星空 / 渐变」两档切换；
 * 3. 「深色压暗 / 桌面滑动跟随 / 陀螺仪视差」三项开关（玻璃卡片容器，切换即生效）；
 * 4. 底部「应用 / 取消应用」主操作按钮。
 */
@Composable
internal fun InfinityDetailSheet(
    show: Boolean,
    family: InfinityStyleSpec.Family?,
    entry: InfinityStyleSpec.Entry?,
    coverFile: File?,
    isActive: Boolean,
    darkMode: Boolean,
    gestureEnabled: Boolean,
    gyroEnabled: Boolean,
    onSelectVariant: (Int) -> Unit,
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
        title = entry?.title ?: family?.title ?: "Infinity壁纸",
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

            // ── 壁纸竖版预览卡（与 AliveGroupSheet / CoverCard 同一套 squircle 圆角与描边）──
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

            // ── 系列内配色选择器 ──
            if (family != null && entry != null) {
                val colorOptions = InfinityStyleSpec.colorOptionsOf(family, entry.polygonStarMode)
                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for (option in colorOptions) {
                        val selected = option.colorKey == entry.colorKey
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
                                .squircleClip(INFINITY_CHIP_RADIUS)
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

                // ── 几何多面体专属：星空 / 渐变两档切换 ──
                if (family == InfinityStyleSpec.Family.POLYGON) {
                    val starSelected = entry.polygonStarMode == true
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .squircleClip(INFINITY_CHIP_RADIUS)
                            .background(glassSurface)
                            .padding(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        PolygonModeTab(
                            label = "星空（桌面多面体）",
                            selected = starSelected,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                if (!starSelected) {
                                    haptic()
                                    InfinityStyleSpec.polygonEntry(entry.colorKey, starMode = true)
                                        ?.let { onSelectVariant(it.variant) }
                                }
                            },
                        )
                        PolygonModeTab(
                            label = "渐变（锁屏多面体）",
                            selected = !starSelected,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                if (starSelected) {
                                    haptic()
                                    InfinityStyleSpec.polygonEntry(entry.colorKey, starMode = false)
                                        ?.let { onSelectVariant(it.variant) }
                                }
                            },
                        )
                    }
                }
            }

            // ── 参数开关卡（同 AliveGroupSheet 玻璃卡片容器）──
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 14.dp)
                    .squircleClip(INFINITY_CARD_RADIUS)
                    .background(glassSurface),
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
                    glassSurface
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
private fun PolygonModeTab(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val bg by animateColorAsState(
        targetValue = if (selected) MiuixTheme.colorScheme.primary else Color.Transparent,
        animationSpec = tween(BUTTON_FADE_MS),
    )
    val fg by animateColorAsState(
        targetValue = if (selected) {
            MiuixTheme.colorScheme.onPrimary
        } else {
            MiuixTheme.colorScheme.onSurfaceVariantSummary
        },
        animationSpec = tween(BUTTON_FADE_MS),
    )
    Box(
        modifier = modifier
            .squircleClip(10.dp)
            .background(bg)
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.body2,
            color = fg,
            textAlign = TextAlign.Center,
        )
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
