package com.frederic22.hyperextreme.ui

import android.graphics.Bitmap
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.frederic22.hyperextreme.screenoff.ScreenOffCategory
import com.frederic22.hyperextreme.screenoff.ScreenOffConfig
import com.frederic22.hyperextreme.screenoff.ScreenOffEffect
import com.frederic22.hyperextreme.screenoff.ScreenOffThumbnails
import com.frederic22.hyperextreme.screenoff.ScreenOffZone
import com.frederic22.hyperextreme.ui.nav.NavBarBottomGap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.DropdownArrowEndAction
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRowDefaults
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.theme.LocalDismissState
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.Locale
import kotlin.math.roundToInt

private val SCREENOFF_CARD_RADIUS = 16.dp
private val SCREENOFF_PREVIEW_RADIUS = 18.dp
private val ScreenOffZoneDisplayList: List<ScreenOffZone> = ScreenOffZone.DISPLAY_ORDER
private val ScreenOffZoneOptions: List<String> = ScreenOffZoneDisplayList.map { it.label }
private val SCREENOFF_CATEGORY_TABS = listOf("经典", "实验")

/**
 * 熄屏特效三级玻璃浮页（对齐 [AliveGroupSheet] 弹出式选择器与 [AliveDynamicDetailSheet] 布局）：
 * - 采用「进入快照 + 本地草稿 + 改参变应用」统一交互：
 *   页内样式切换、随机播放开关、随机特效池、触感反馈、触发区域与三滑块均先写入本地草稿，不静默热推；
 * - 正在应用且无未提交改动 → 显示「取消应用」；切换特效或改动任一参数 → 自动变为「应用」；
 * - 顶栏 ✕ / 下滑关闭丢弃未提交草稿，不污染当前生效状态；
 * - 「全屏预览」携带当前草稿参数实时预览。
 */
@Composable
internal fun ScreenOffDetailSheet(
    show: Boolean,
    effect: ScreenOffEffect,
    config: ScreenOffConfig,
    bgRevision: Int,
    commitToken: Int,
    onFullPreview: (ScreenOffEffect, ScreenOffConfig) -> Unit,
    onApplyDraft: (ScreenOffEffect, ScreenOffConfig) -> Unit,
    onCancelApply: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val haptic = rememberClickHaptic()
    val screen = rememberScreenSizePx()
    val density = LocalDensity.current
    val previewW = with(density) { (screen.width * CARD_WIDTH_RATIO * 0.72f).toDp() }
    val previewAspect = (screen.width.toFloat() / screen.height.coerceAtLeast(1)).coerceIn(0.42f, 0.62f)

    var initConfig by remember { mutableStateOf(config) }
    var draftEffect by remember { mutableStateOf(effect) }
    var draftConfig by remember { mutableStateOf(config) }
    var durationDraft by remember { mutableFloatStateOf(config.durationMs.toFloat()) }
    var scaleDraft by remember { mutableFloatStateOf(config.particleScale) }
    var intensityDraft by remember { mutableFloatStateOf(config.intensity) }

    LaunchedEffect(show, effect) {
        if (show) {
            initConfig = config
            draftEffect = effect
            draftConfig = config
            durationDraft = config.durationMs.toFloat()
            scaleDraft = config.particleScale
            intensityDraft = config.intensity
        }
    }
    LaunchedEffect(commitToken) {
        if (show && commitToken > 0) {
            initConfig = config
            draftConfig = config
            durationDraft = config.durationMs.toFloat()
            scaleDraft = config.particleScale
            intensityDraft = config.intensity
        }
    }

    val snappedDuration = ((durationDraft / 25f).roundToInt() * 25)
        .coerceIn(ScreenOffConfig.MIN_DURATION_MS, ScreenOffConfig.MAX_DURATION_MS)
    val snappedScale = ((scaleDraft * 20f).roundToInt() / 20f)
        .coerceIn(ScreenOffConfig.MIN_SCALE, ScreenOffConfig.MAX_SCALE)
    val snappedIntensity = ((intensityDraft * 20f).roundToInt() / 20f)
        .coerceIn(ScreenOffConfig.MIN_INTENSITY, ScreenOffConfig.MAX_INTENSITY)
    val effectiveDraft = draftConfig.copy(
        effectKey = draftEffect.key,
        durationMs = snappedDuration,
        particleScale = snappedScale,
        intensity = snappedIntensity,
    )

    val previewBmp by produceState<Bitmap?>(null, show, draftEffect, bgRevision) {
        if (!show) return@produceState
        value = withContext(Dispatchers.Default) {
            ScreenOffThumbnails.getOrRender(draftEffect, ctx)
        }
    }

    val isCurrentApplied = config.enabled && (config.randomEffect || draftEffect.key == config.effectKey)
    val isDirty = effectiveDraft.randomEffect != initConfig.randomEffect ||
        effectiveDraft.randomPool != initConfig.randomPool ||
        effectiveDraft.haptic != initConfig.haptic ||
        effectiveDraft.zone != initConfig.zone ||
        effectiveDraft.durationMs != initConfig.durationMs ||
        effectiveDraft.particleScale != initConfig.particleScale ||
        effectiveDraft.intensity != initConfig.intensity
    val showCancel = isCurrentApplied && !isDirty

    GlassBottomSheet(
        onDismissRequest = onDismiss,
        show = show,
        backdrop = LocalPageBackdrop.current,
        title = draftEffect.label,
        insideMargin = DpSize(24.dp, 0.dp),
        startAction = {
            IconButton(onClick = { haptic(); onDismiss() }) {
                ScreenOffSheetCloseIcon()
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
            // ── 顶部居中大比例特效示意卡（点击进入全屏 120Hz 预览）──
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .width(previewW)
                        .aspectRatio(previewAspect)
                        .squircleClip(SCREENOFF_PREVIEW_RADIUS)
                        .background(Color.Black)
                        .border(
                            width = 1.dp,
                            color = MiuixTheme.colorScheme.outline.copy(alpha = 0.22f),
                            shape = RoundedCornerShape(SCREENOFF_PREVIEW_RADIUS),
                        )
                        .clickable(role = Role.Button) { onFullPreview(draftEffect, effectiveDraft) },
                ) {
                    previewBmp?.let { bmp ->
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = draftEffect.label,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }

            // ── 玻璃参数调节卡（弹出式样式选择器 + 开关 + 触发区域 + 三滑块）──
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 14.dp)
                    .squircleClip(SCREENOFF_CARD_RADIUS)
                    .background(glassSurface),
            ) {
                ScreenOffStylePickerRow(
                    effect = draftEffect,
                    config = effectiveDraft,
                    bgRevision = bgRevision,
                    onSelectSingle = { fx ->
                        draftEffect = fx
                        draftConfig = draftConfig.copy(effectKey = fx.key)
                    },
                    onTogglePool = { fx ->
                        val pool = draftConfig.randomPool.toMutableSet()
                        val nextEffect = if (fx.key in pool) {
                            if (pool.size <= 1) {
                                AppToast.show(ctx, "随机池至少保留 1 种特效")
                                return@ScreenOffStylePickerRow
                            }
                            pool.remove(fx.key)
                            if (fx.key == draftEffect.key) {
                                ScreenOffEffect.fromKey(pool.first())
                            } else {
                                draftEffect
                            }
                        } else {
                            pool.add(fx.key)
                            fx
                        }
                        draftEffect = nextEffect
                        draftConfig = draftConfig.copy(randomPool = pool, effectKey = nextEffect.key)
                    },
                )
                CleanSheetSwitchRow(
                    title = "随机播放",
                    checked = draftConfig.randomEffect,
                    onCheckedChange = { on ->
                        haptic()
                        draftConfig = draftConfig.copy(randomEffect = on)
                    },
                )
                CleanSheetSwitchRow(
                    title = "熄屏触感反馈",
                    checked = draftConfig.haptic,
                    onCheckedChange = { on ->
                        haptic()
                        draftConfig = draftConfig.copy(haptic = on)
                    },
                )
                if (draftConfig.randomEffect || draftEffect.supportsTriggerZone) {
                    val currentZone = ScreenOffZone.fromIndex(draftConfig.zone)
                    val selectedPos = ScreenOffZoneDisplayList.indexOf(currentZone).coerceAtLeast(0)
                    ScreenOffOptionDialogRow(
                        title = "触发区域",
                        options = ScreenOffZoneOptions,
                        selectedIndex = selectedPos,
                        onSelect = { pos ->
                            val picked = ScreenOffZoneDisplayList.getOrNull(pos) ?: ScreenOffZone.RANDOM
                            draftConfig = draftConfig.copy(zone = picked.index)
                        },
                    )
                }
                SheetSliderRow(
                    title = "动画时长",
                    valueText = "$snappedDuration ms",
                    value = durationDraft,
                    range = ScreenOffConfig.MIN_DURATION_MS.toFloat()..ScreenOffConfig.MAX_DURATION_MS.toFloat(),
                    steps = (ScreenOffConfig.MAX_DURATION_MS - ScreenOffConfig.MIN_DURATION_MS) / 25 - 1,
                    onValueChange = { durationDraft = it },
                    onFinished = {
                        durationDraft = snappedDuration.toFloat()
                        draftConfig = draftConfig.copy(durationMs = snappedDuration)
                    },
                )
                SheetSliderRow(
                    title = "颗粒密度",
                    valueText = String.format(Locale.US, "%.2fx", snappedScale),
                    value = scaleDraft,
                    range = ScreenOffConfig.MIN_SCALE..ScreenOffConfig.MAX_SCALE,
                    steps = 29,
                    onValueChange = { scaleDraft = it },
                    onFinished = {
                        scaleDraft = snappedScale
                        draftConfig = draftConfig.copy(particleScale = snappedScale)
                    },
                )
                SheetSliderRow(
                    title = "特效强度",
                    valueText = String.format(Locale.US, "%.2fx", snappedIntensity),
                    value = intensityDraft,
                    range = ScreenOffConfig.MIN_INTENSITY..ScreenOffConfig.MAX_INTENSITY,
                    steps = 27,
                    onValueChange = { intensityDraft = it },
                    onFinished = {
                        intensityDraft = snappedIntensity
                        draftConfig = draftConfig.copy(intensity = snappedIntensity)
                    },
                )
            }

            Spacer(Modifier.height(14.dp))

            // ── 底部操作行：全屏预览 + 双态主按钮（应用 ⇄ 取消应用；改参后自动变「应用」）──
            val applyLabel = if (showCancel) "取消应用" else "应用"
            val applyBg by animateColorAsState(
                targetValue = if (showCancel) glassSurface else MiuixTheme.colorScheme.primary,
                animationSpec = tween(BUTTON_FADE_MS),
            )
            val applyFg by animateColorAsState(
                targetValue = if (showCancel) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onPrimary,
                animationSpec = tween(BUTTON_FADE_MS),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = { onFullPreview(draftEffect, effectiveDraft) },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(color = glassSurface),
                ) {
                    Text(
                        text = "全屏预览",
                        style = MiuixTheme.textStyles.button,
                        color = MiuixTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Button(
                    onClick = {
                        if (showCancel) {
                            onCancelApply()
                        } else {
                            onApplyDraft(draftEffect, effectiveDraft)
                        }
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColorsPrimary(
                        color = applyBg,
                        disabledColor = applyBg,
                        contentColor = applyFg,
                        disabledContentColor = applyFg,
                    ),
                ) {
                    Crossfade(targetState = applyLabel, animationSpec = tween(BUTTON_FADE_MS)) { text ->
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
}

/**
 * 与 Alive 照片壁纸 [AliveStyleRow] 同款的弹出式样式选择器，顶部原样复用光栅三级页
 * [RasterModeTabRow]（`GlassSegmentedTabRow`）的「经典 / 实验」双段切换条：
 * - 打开弹窗时默认切到当前选中特效所属分组；
 * - 单选模式：「熄屏样式」→ `56dp` `squircleClip(12.dp)` 缩略图 + 名称 + 蓝 `✓`；
 * - 随机模式：「随机特效池」→ 经典/实验两组多选状态独立保留互不清空，始终至少保留 1 项。
 */
@Composable
private fun ScreenOffStylePickerRow(
    effect: ScreenOffEffect,
    config: ScreenOffConfig,
    bgRevision: Int,
    onSelectSingle: (ScreenOffEffect) -> Unit,
    onTogglePool: (ScreenOffEffect) -> Unit,
) {
    var pickerOpen by remember { mutableStateOf(false) }
    var activeTab by remember {
        mutableIntStateOf(if (effect.category == ScreenOffCategory.EXPERIMENTAL) 1 else 0)
    }
    val haptic = rememberClickHaptic()
    val actionColor = MiuixTheme.colorScheme.onSurfaceVariantActions
    val title = if (config.randomEffect) "随机特效池" else "熄屏样式"
    val valueText = if (config.randomEffect) "已选 ${config.randomPool.size} 种" else effect.label

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                haptic()
                activeTab = if (effect.category == ScreenOffCategory.EXPERIMENTAL) 1 else 0
                pickerOpen = true
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MiuixTheme.textStyles.headline1,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = valueText,
            fontSize = MiuixTheme.textStyles.body2.fontSize,
            color = actionColor,
            modifier = Modifier.padding(end = 8.dp),
        )
        DropdownArrowEndAction(actionColor = actionColor)
    }

    val classic = remember { ScreenOffEffect.classic() }
    val experimental = remember { ScreenOffEffect.experimental() }
    val classicScroll = rememberScrollState()
    val experimentalScroll = rememberScrollState()
    val screen = rememberScreenSizePx()
    val density = LocalDensity.current
    // 固定列表高度：消除「经典（8 项）」与「实验（9 项）」条目数差异导致的弹窗高度跳动
    val pickerListHeight = remember(screen.height, density) {
        with(density) { (screen.height * 0.44f).toDp() }.coerceIn(260.dp, 400.dp)
    }

    AppGlassDialog(
        title = title,
        show = pickerOpen,
        onDismissRequest = { pickerOpen = false },
    ) {
        val dismissState = LocalDismissState.current
        val backdrop = LocalPageBackdrop.current
        val items = if (activeTab == 0) classic else experimental
        val listScroll = if (activeTab == 0) classicScroll else experimentalScroll

        Column(modifier = Modifier.fillMaxWidth()) {
            // 顶部复用光栅壁纸三级页的「图片 / 视频」切换样式（锁定满宽，避免切换分组时横向跳动）
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp),
            ) {
                ScreenOffCategoryTabRow(
                    selected = activeTab,
                    onSelect = { tab ->
                        if (tab != activeTab) {
                            haptic()
                            activeTab = tab
                        }
                    },
                    backdrop = backdrop,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (config.randomEffect) {
                val classicCount = classic.count { it.key in config.randomPool }
                val expCount = experimental.count { it.key in config.randomPool }
                Text(
                    text = "已选 经典 $classicCount / 实验 $expCount（至少保留 1 项）",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                )
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(pickerListHeight)
                    .verticalScroll(listScroll),
            ) {
                items.forEach { fx ->
                    val selected = if (config.randomEffect) {
                        fx.key in config.randomPool
                    } else {
                        fx.key == effect.key
                    }
                    EffectPickerDialogItem(
                        effect = fx,
                        selected = selected,
                        bgRevision = bgRevision,
                        onClick = {
                            haptic()
                            if (config.randomEffect) {
                                onTogglePool(fx)
                            } else {
                                onSelectSingle(fx)
                                pickerOpen = false
                                dismissState?.invoke()
                            }
                        },
                    )
                }
            }
        }
    }
}

/**
 * 复用光栅壁纸三级页 [RasterModeTabRow] 的 `GlassSegmentedTabRow` 切换样式（不触碰光栅自身文件）。
 * 有 [Backdrop] 时使用 miuix `GlassSegmentedTabRow`（相连轨道 + 弹簧滑动指示器），
 * 无 [Backdrop] 时使用同几何 `GlassSegmentedTabRowDefaults` 退化纯色轨道。
 */
@Composable
private fun ScreenOffCategoryTabRow(
    selected: Int,
    onSelect: (Int) -> Unit,
    backdrop: Backdrop?,
    modifier: Modifier = Modifier,
) {
    if (backdrop != null) {
        GlassSegmentedTabRow(
            tabs = SCREENOFF_CATEGORY_TABS,
            selectedIndex = selected,
            onSelect = onSelect,
            backdrop = backdrop,
            modifier = modifier.fillMaxWidth(),
        )
    } else {
        val h = GlassSegmentedTabRowDefaults.Height
        val shape = GlassSegmentedTabRowDefaults.shape(h)
        val trackColor = GlassSegmentedTabRowDefaults.restingTrackColor()
        val indicatorColor = GlassSegmentedTabRowDefaults.indicatorColor()
        val pad = GlassSegmentedTabRowDefaults.TrackPadding
        val gap = GlassSegmentedTabRowDefaults.TabGap
        val contentColor = MiuixTheme.colorScheme.onSurface

        Box(
            modifier
                .fillMaxWidth()
                .height(h)
                .clip(shape)
                .background(trackColor),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(pad),
                horizontalArrangement = Arrangement.spacedBy(gap),
            ) {
                SCREENOFF_CATEGORY_TABS.forEachIndexed { i, label ->
                    val on = i == selected
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(shape)
                            .background(if (on) indicatorColor else Color.Transparent)
                            .clickable { onSelect(i) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            style = MiuixTheme.textStyles.subtitle,
                            color = contentColor,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EffectPickerDialogItem(
    effect: ScreenOffEffect,
    selected: Boolean,
    bgRevision: Int,
    onClick: () -> Unit,
) {
    val ctx = LocalContext.current
    val primary = MiuixTheme.colorScheme.primary
    val thumb by produceState<Bitmap?>(null, effect, bgRevision) {
        value = withContext(Dispatchers.Default) {
            ScreenOffThumbnails.getOrRender(effect, ctx)
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .squircleClip(12.dp)
                .background(Color.Black),
        ) {
            thumb?.let { bmp ->
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = effect.label,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        Spacer(Modifier.width(14.dp))
        Text(
            text = effect.label,
            style = MiuixTheme.textStyles.main,
            color = if (selected) primary else Color.Unspecified,
            modifier = Modifier.weight(1f),
        )
        if (selected) {
            Text(
                text = "✓",
                style = MiuixTheme.textStyles.main,
                color = primary,
            )
        }
    }
}

/** 与 Alive 照片壁纸 [AliveOptionRow] 同款的纯文本 `AppGlassDialog` 选择行（供触发区域使用）。 */
@Composable
private fun ScreenOffOptionDialogRow(
    title: String,
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    var pickerOpen by remember { mutableStateOf(false) }
    val haptic = rememberClickHaptic()
    val actionColor = MiuixTheme.colorScheme.onSurfaceVariantActions

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                haptic()
                pickerOpen = true
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MiuixTheme.textStyles.headline1,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = options.getOrElse(selectedIndex) { "" },
            fontSize = MiuixTheme.textStyles.body2.fontSize,
            color = actionColor,
            modifier = Modifier.padding(end = 8.dp),
        )
        DropdownArrowEndAction(actionColor = actionColor)
    }

    AppGlassDialog(
        title = title,
        show = pickerOpen,
        onDismissRequest = { pickerOpen = false },
    ) {
        val dismissState = LocalDismissState.current
        val primary = MiuixTheme.colorScheme.primary
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
        ) {
            options.forEachIndexed { index, label ->
                val selected = index == selectedIndex
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable {
                            haptic()
                            onSelect(index)
                            pickerOpen = false
                            dismissState?.invoke()
                        }
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = label,
                        style = MiuixTheme.textStyles.main,
                        color = if (selected) primary else Color.Unspecified,
                        modifier = Modifier.weight(1f),
                    )
                    if (selected) {
                        Text(
                            text = "✓",
                            style = MiuixTheme.textStyles.main,
                            color = primary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SheetSliderRow(
    title: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    onValueChange: (Float) -> Unit,
    onFinished: () -> Unit,
) {
    BasicComponent(
        title = title,
        endActions = {
            Text(
                text = valueText,
                modifier = Modifier
                    .padding(end = 8.dp)
                    .align(Alignment.CenterVertically),
                fontSize = MiuixTheme.textStyles.body2.fontSize,
                color = MiuixTheme.colorScheme.onSurfaceVariantActions,
                textAlign = TextAlign.End,
            )
        },
    )
    Slider(
        value = value.coerceIn(range),
        onValueChange = onValueChange,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
        valueRange = range,
        steps = steps,
        onValueChangeFinished = onFinished,
    )
}

@Composable
private fun ScreenOffSheetCloseIcon() {
    val color = MiuixTheme.colorScheme.onSurface
    Canvas(
        modifier = Modifier
            .size(18.dp)
            .semantics { contentDescription = "关闭" },
    ) {
        val stroke = 1.9.dp.toPx()
        val inset = size.minDimension * 0.22f
        val end = size.minDimension - inset
        drawLine(color, Offset(inset, inset), Offset(end, end), strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(end, inset), Offset(inset, end), strokeWidth = stroke, cap = StrokeCap.Round)
    }
}
