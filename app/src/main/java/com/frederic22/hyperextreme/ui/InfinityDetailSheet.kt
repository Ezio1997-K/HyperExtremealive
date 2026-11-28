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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.frederic22.hyperextreme.data.InfinityStyleSpec
import com.frederic22.hyperextreme.ui.nav.NavBarBottomGap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File

private val INFINITY_CARD_RADIUS = 16.dp
private val INFINITY_CHIP_RADIUS = 12.dp

/**
 * Infinity 壁纸三级详情浮页（对齐上游 [AliveGroupSheet] 三态卡 + 纯净单行开关骨架）。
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
    val ctx = LocalContext.current
    val haptic = rememberClickHaptic()
    val screen = rememberScreenSizePx()
    val slotsScroll = rememberScrollState()
    val fallbackBmp = rememberCover(coverFile, null)

    var triState by remember { mutableStateOf<TriStateBitmaps?>(null) }
    LaunchedEffect(show, entry?.variant, darkMode) {
        if (!show) return@LaunchedEffect
        val v = entry?.variant ?: return@LaunchedEffect
        TriStatePreviewRenderer.cachedInfinity(v, darkMode)?.let {
            triState = it
            return@LaunchedEffect
        }
        triState = withContext(Dispatchers.IO) {
            TriStatePreviewRenderer.renderInfinity(ctx, v, darkMode)
        }
    }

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
        val glassSurface = rememberGlassCardSurface()

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(innerPadding)
                .padding(bottom = NavBarBottomGap),
        ) {
            // ── 顶部 AOD / 锁屏 / 桌面 三态横向卡片（对齐上游 AliveGroupSheet）──
            TriStatePreviewRow(
                bitmaps = triState,
                fallback = fallbackBmp,
                screen = screen,
                scrollState = slotsScroll,
            )

            // ── 系列内配色选择器 ──
            if (family != null && entry != null) {
                val colorOptions = InfinityStyleSpec.colorOptionsOf(family, entry.polygonStarMode)
                Spacer(Modifier.height(12.dp))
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

            // ── 参数开关卡（对齐上游 AliveGroupSheet：纯净单行标题 + 开关，无灰色副标题）──
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp)
                    .squircleClip(INFINITY_CARD_RADIUS)
                    .background(glassSurface),
            ) {
                CleanSheetSwitchRow(
                    title = "深色压暗",
                    checked = darkMode,
                    onCheckedChange = {
                        haptic()
                        onDarkChange(it)
                    },
                )
                CleanSheetSwitchRow(
                    title = "桌面滑动跟随",
                    checked = gestureEnabled,
                    onCheckedChange = {
                        haptic()
                        onGestureChange(it)
                    },
                )
                CleanSheetSwitchRow(
                    title = "陀螺仪视差",
                    checked = gyroEnabled,
                    onCheckedChange = {
                        haptic()
                        onGyroChange(it)
                    },
                )
            }

            Spacer(Modifier.height(14.dp))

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
