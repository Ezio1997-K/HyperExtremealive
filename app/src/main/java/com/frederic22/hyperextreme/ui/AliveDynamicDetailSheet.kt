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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.frederic22.hyperextreme.data.AliveDynamicStyleSpec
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

private val ADYN_CARD_RADIUS = 16.dp
private val ADYN_CHIP_RADIUS = 12.dp

/**
 * Alive 动态壁纸三级详情浮页（对齐上游 [AliveGroupSheet] 三态卡 + 纯净单行开关骨架）。
 */
@Composable
internal fun AliveDynamicDetailSheet(
    show: Boolean,
    family: AliveDynamicStyleSpec.Family?,
    entry: AliveDynamicStyleSpec.Entry?,
    covers: Map<Int, File?>,
    activeVariant: Int,
    darkMode: Boolean,
    keepLock: Boolean,
    continuous: Boolean,
    commitToken: Int,
    onApplyDraft: (
        entry: AliveDynamicStyleSpec.Entry,
        dark: Boolean,
        keepLock: Boolean,
        continuous: Boolean,
    ) -> Unit,
    onCancelApply: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val haptic = rememberClickHaptic()
    val screen = rememberScreenSizePx()
    val slotsScroll = rememberScrollState()

    // 打开三级页时记录初始快照；所有改参先落本地草稿，仅点「应用」才提交生效，点 ✕ 丢弃未提交草稿
    var initDark by remember { mutableStateOf(darkMode) }
    var initKeepLock by remember { mutableStateOf(keepLock) }
    var initContinuous by remember { mutableStateOf(continuous) }

    var draftVariant by remember { mutableIntStateOf(entry?.variant ?: family?.defaultVariant ?: 0) }
    var draftDark by remember { mutableStateOf(darkMode) }
    var draftKeepLock by remember { mutableStateOf(keepLock) }
    var draftContinuous by remember { mutableStateOf(continuous) }

    LaunchedEffect(show, family) {
        if (!show) return@LaunchedEffect
        initDark = darkMode
        initKeepLock = keepLock
        initContinuous = continuous
        draftVariant = entry?.variant ?: family?.defaultVariant ?: 0
        draftDark = darkMode
        draftKeepLock = keepLock
        draftContinuous = continuous
    }

    LaunchedEffect(commitToken) {
        if (commitToken > 0 && show) {
            initDark = darkMode
            initKeepLock = keepLock
            initContinuous = continuous
        }
    }

    val draftEntry = AliveDynamicStyleSpec.entryOf(draftVariant) ?: entry
    val fallbackBmp = rememberCover(draftEntry?.let { covers[it.variant] }, null)
    val effectiveKeepLock = if (draftEntry?.supportsKeepLock == true) draftKeepLock else false
    var triState by remember { mutableStateOf<TriStateBitmaps?>(null) }
    LaunchedEffect(show, draftEntry?.variant, draftDark, effectiveKeepLock) {
        if (!show) return@LaunchedEffect
        val v = draftEntry?.variant ?: return@LaunchedEffect
        TriStatePreviewRenderer.cachedAliveDynamic(v, draftDark, effectiveKeepLock)?.let {
            triState = it
            return@LaunchedEffect
        }
        triState = withContext(Dispatchers.IO) {
            TriStatePreviewRenderer.renderAliveDynamic(ctx, v, draftDark, effectiveKeepLock)
        }
    }

    GlassBottomSheet(
        onDismissRequest = onDismiss,
        show = show,
        backdrop = LocalPageBackdrop.current,
        title = draftEntry?.title ?: family?.title ?: "Alive动态壁纸",
        insideMargin = DpSize(24.dp, 0.dp),
        startAction = {
            IconButton(onClick = { haptic(); onDismiss() }) {
                AdynSheetCloseIcon()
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

            // ── 系列内款式色标胶囊列表 ──
            if (family != null && draftEntry != null) {
                val options = AliveDynamicStyleSpec.entriesOf(family)
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for (option in options) {
                        val selected = option.variant == draftEntry.variant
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
            }

            // ── 系列自适应参数玻璃卡（对齐上游 AliveGroupSheet：纯净单行标题 + 开关，无灰色副标题）──
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp)
                    .squircleClip(ADYN_CARD_RADIUS)
                    .background(glassSurface),
            ) {
                CleanSheetSwitchRow(
                    title = "深色外观",
                    checked = draftDark,
                    onCheckedChange = {
                        haptic()
                        draftDark = it
                    },
                )
                if (draftEntry?.supportsKeepLock == true) {
                    CleanSheetSwitchRow(
                        title = "桌面保持锁屏构图",
                        checked = draftKeepLock,
                        onCheckedChange = {
                            haptic()
                            draftKeepLock = it
                        },
                    )
                }
                if (draftEntry?.supportsContinuous == true) {
                    CleanSheetSwitchRow(
                        title = "持续流动",
                        checked = draftContinuous,
                        onCheckedChange = {
                            haptic()
                            draftContinuous = it
                        },
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            val isCurrentApplied = activeVariant > 0 && draftEntry != null && draftEntry.variant == activeVariant
            val isDirty = draftDark != initDark ||
                (draftEntry?.supportsKeepLock == true && draftKeepLock != initKeepLock) ||
                (draftEntry?.supportsContinuous == true && draftContinuous != initContinuous)
            val showCancel = isCurrentApplied && !isDirty
            val label = if (showCancel) "取消应用" else "应用"
            val bg by animateColorAsState(
                targetValue = if (showCancel) glassSurface else MiuixTheme.colorScheme.primary,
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
                        onApplyDraft(draftEntry, draftDark, draftKeepLock, draftContinuous)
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
