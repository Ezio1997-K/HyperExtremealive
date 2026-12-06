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
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.frederic22.hyperextreme.data.InfinityStyleSpec
import com.frederic22.hyperextreme.data.MaskPrefs
import com.frederic22.hyperextreme.ui.nav.NavBarBottomGap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.DropdownArrowEndAction
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.theme.LocalDismissState
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File

private val INFINITY_CARD_RADIUS = 16.dp
private val INFINITY_CHIP_RADIUS = 12.dp

/**
 * Infinity 壁纸三级详情浮页（对齐上游 [AliveGroupSheet] 三态卡 + 纯净单行开关骨架）。
 *
 * 采用「进入快照 + 本地草稿 + 改参变应用」统一交互：
 * - 页内配色、两档模式、星星数量、星云视觉增强及各开关均先修改本地草稿，不静默热推；
 * - 正在应用且无未提交改动 → 显示「取消应用」；切换变体或改动任一参数 → 自动变为「应用」；
 * - 顶栏 ✕ / 下滑关闭丢弃未提交草稿，不污染当前生效状态。
 */
@Composable
internal fun InfinityDetailSheet(
    show: Boolean,
    family: InfinityStyleSpec.Family?,
    entry: InfinityStyleSpec.Entry?,
    covers: Map<Int, File?>,
    activeVariant: Int,
    darkMode: Boolean,
    gestureEnabled: Boolean,
    gyroEnabled: Boolean,
    starCount: Int,
    s8Enhanced: Boolean,
    commitToken: Int,
    onApplyDraft: (
        target: InfinityStyleSpec.Entry,
        dark: Boolean,
        gesture: Boolean,
        gyro: Boolean,
        starCount: Int,
        s8Enhanced: Boolean,
    ) -> Unit,
    onCancelApply: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val haptic = rememberClickHaptic()
    val screen = rememberScreenSizePx()
    val slotsScroll = rememberScrollState()

    var initDark by remember { mutableStateOf(darkMode) }
    var initGesture by remember { mutableStateOf(gestureEnabled) }
    var initGyro by remember { mutableStateOf(gyroEnabled) }
    var initStarCount by remember { mutableIntStateOf(starCount) }
    var initS8Enhanced by remember { mutableStateOf(s8Enhanced) }

    var draftVariant by remember { mutableIntStateOf(entry?.variant ?: 0) }
    var draftDark by remember { mutableStateOf(darkMode) }
    var draftGesture by remember { mutableStateOf(gestureEnabled) }
    var draftGyro by remember { mutableStateOf(gyroEnabled) }
    var draftStarCount by remember { mutableIntStateOf(starCount) }
    var draftS8Enhanced by remember { mutableStateOf(s8Enhanced) }

    LaunchedEffect(show, entry?.variant) {
        if (show) {
            initDark = darkMode
            initGesture = gestureEnabled
            initGyro = gyroEnabled
            initStarCount = starCount
            initS8Enhanced = s8Enhanced
            draftVariant = entry?.variant ?: 0
            draftDark = darkMode
            draftGesture = gestureEnabled
            draftGyro = gyroEnabled
            draftStarCount = starCount
            draftS8Enhanced = s8Enhanced
        }
    }
    LaunchedEffect(commitToken) {
        if (show && commitToken > 0) {
            initDark = darkMode
            initGesture = gestureEnabled
            initGyro = gyroEnabled
            initStarCount = starCount
            initS8Enhanced = s8Enhanced
            draftDark = darkMode
            draftGesture = gestureEnabled
            draftGyro = gyroEnabled
            draftStarCount = starCount
            draftS8Enhanced = s8Enhanced
        }
    }

    val draftEntry = InfinityStyleSpec.entryOf(draftVariant) ?: entry
    val fallbackBmp = rememberCover(draftEntry?.let { covers[it.variant] }, null)

    var triState by remember { mutableStateOf<TriStateBitmaps?>(null) }
    val previewStarCount = if (family == InfinityStyleSpec.Family.S8) draftStarCount else MaskPrefs.INFINITY_STAR_DEFAULT
    val previewS8Enhanced = if (family == InfinityStyleSpec.Family.S8) draftS8Enhanced else true
    LaunchedEffect(show, draftEntry?.variant, draftDark, previewStarCount, previewS8Enhanced) {
        if (!show) return@LaunchedEffect
        val v = draftEntry?.variant ?: return@LaunchedEffect
        TriStatePreviewRenderer.cachedInfinity(v, draftDark, previewStarCount, previewS8Enhanced)?.let {
            triState = it
            return@LaunchedEffect
        }
        triState = withContext(Dispatchers.IO) {
            TriStatePreviewRenderer.renderInfinity(ctx, v, draftDark, previewStarCount, previewS8Enhanced)
        }
    }

    val isCurrentApplied = draftEntry != null && draftEntry.variant == activeVariant && activeVariant > 0
    val isS8 = family == InfinityStyleSpec.Family.S8
    val isDirty = draftDark != initDark ||
        draftGesture != initGesture ||
        draftGyro != initGyro ||
        (isS8 && (draftStarCount != initStarCount || draftS8Enhanced != initS8Enhanced))
    val showCancel = isCurrentApplied && !isDirty

    GlassBottomSheet(
        onDismissRequest = onDismiss,
        show = show,
        backdrop = LocalPageBackdrop.current,
        title = draftEntry?.title ?: family?.title ?: "Infinity壁纸",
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
            if (family != null && draftEntry != null) {
                val colorOptions = InfinityStyleSpec.colorOptionsOf(family, draftEntry.polygonStarMode)
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for (option in colorOptions) {
                        val selected = option.colorKey == draftEntry.colorKey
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
                                        draftVariant = option.variant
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
                    val starSelected = draftEntry.polygonStarMode == true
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
                                    InfinityStyleSpec.polygonEntry(draftEntry.colorKey, starMode = true)
                                        ?.let { draftVariant = it.variant }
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
                                    InfinityStyleSpec.polygonEntry(draftEntry.colorKey, starMode = false)
                                        ?.let { draftVariant = it.variant }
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
                if (isS8) {
                    InfinityStarCountRow(
                        starCount = draftStarCount,
                        onSelect = { draftStarCount = it },
                    )
                    CleanSheetSwitchRow(
                        title = "星云视觉增强",
                        checked = draftS8Enhanced,
                        onCheckedChange = {
                            haptic()
                            draftS8Enhanced = it
                        },
                    )
                }
                CleanSheetSwitchRow(
                    title = "深色压暗",
                    checked = draftDark,
                    onCheckedChange = {
                        haptic()
                        draftDark = it
                    },
                )
                CleanSheetSwitchRow(
                    title = "桌面滑动跟随",
                    checked = draftGesture,
                    onCheckedChange = {
                        haptic()
                        draftGesture = it
                    },
                )
                CleanSheetSwitchRow(
                    title = "陀螺仪视差",
                    checked = draftGyro,
                    onCheckedChange = {
                        haptic()
                        draftGyro = it
                    },
                )
            }

            Spacer(Modifier.height(14.dp))

            // ── 主按钮：双态（应用 ⇄ 取消应用；改参后自动变「应用」）──
            val label = if (showCancel) "取消应用" else "应用"
            val bg by animateColorAsState(
                targetValue = if (showCancel) {
                    glassSurface
                } else {
                    MiuixTheme.colorScheme.primary
                },
                animationSpec = tween(BUTTON_FADE_MS),
            )
            val fg by animateColorAsState(
                targetValue = if (showCancel) {
                    MiuixTheme.colorScheme.primary
                } else {
                    MiuixTheme.colorScheme.onPrimary
                },
                animationSpec = tween(BUTTON_FADE_MS),
            )
            Button(
                onClick = {
                    if (showCancel) {
                        onCancelApply()
                    } else if (draftEntry != null) {
                        onApplyDraft(
                            draftEntry,
                            draftDark,
                            draftGesture,
                            draftGyro,
                            draftStarCount,
                            draftS8Enhanced,
                        )
                    }
                },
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

private val INFINITY_STAR_PRESETS = listOf(
    MaskPrefs.INFINITY_STAR_DEFAULT to "默认",
    MaskPrefs.INFINITY_STAR_HIGH to "较高",
    MaskPrefs.INFINITY_STAR_ULTRA to "极高",
)

@Composable
private fun InfinityStarCountRow(
    starCount: Int,
    onSelect: (Int) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val haptic = rememberClickHaptic()
    val actionColor = MiuixTheme.colorScheme.onSurfaceVariantActions
    val currentLabel = INFINITY_STAR_PRESETS.firstOrNull { it.first == starCount }?.second ?: "默认"

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                haptic()
                open = true
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "星星数量",
            style = MiuixTheme.textStyles.headline1,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = currentLabel,
            fontSize = MiuixTheme.textStyles.body2.fontSize,
            color = actionColor,
            modifier = Modifier.padding(end = 8.dp),
        )
        DropdownArrowEndAction(actionColor = actionColor)
    }

    AppGlassDialog(
        title = "星星数量",
        show = open,
        onDismissRequest = { open = false },
    ) {
        val dismissState = LocalDismissState.current
        Column(modifier = Modifier.fillMaxWidth()) {
            for ((count, label) in INFINITY_STAR_PRESETS) {
                val chosen = count == starCount
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .squircleClip(12.dp)
                        .clickable {
                            haptic()
                            if (!chosen) onSelect(count)
                            open = false
                            dismissState?.invoke()
                        }
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = label,
                        style = MiuixTheme.textStyles.headline1,
                        fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (chosen) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    if (chosen) {
                        Text(
                            text = "✓",
                            style = MiuixTheme.textStyles.headline1,
                            color = MiuixTheme.colorScheme.primary,
                        )
                    }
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
