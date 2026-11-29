package com.frederic22.hyperextreme.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.frederic22.hyperextreme.ui.nav.NavBarBottomGap
import com.frederic22.hyperextreme.vivo.VivoLiquidSpec
import com.frederic22.hyperextreme.vivo.VivoMaskCanvas
import com.frederic22.hyperextreme.vivo.VivoMaskGeometry
import com.frederic22.hyperextreme.vivo.VivoPresetStore
import com.frederic22.hyperextreme.vivo.VivoSubjectSegmenter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.DropdownArrowEndAction
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.ChevronForward
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.theme.LocalDismissState
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 闪卡与液态壁纸共用的「效果范围」单行下拉行与毛玻璃竖排选择弹窗。
 */
@Composable
internal fun VivoAreaDropdownRow(
    selectedArea: Int,
    enabled: Boolean,
    loading: Boolean = false,
    onSelect: (Int) -> Unit,
) {
    var pickerOpen by remember { mutableStateOf(false) }
    val haptic = rememberClickHaptic()
    val actionColor = MiuixTheme.colorScheme.onSurfaceVariantActions
    val effectiveEnabled = enabled && !loading

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = effectiveEnabled) {
                haptic()
                pickerOpen = true
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "效果范围",
            style = MiuixTheme.textStyles.headline1,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = if (loading) "识别中…" else VivoLiquidSpec.areaName(selectedArea),
            fontSize = MiuixTheme.textStyles.body2.fontSize,
            color = if (effectiveEnabled) actionColor else actionColor.copy(alpha = 0.4f),
            modifier = Modifier.padding(end = 8.dp),
        )
        DropdownArrowEndAction(
            actionColor = if (effectiveEnabled) actionColor else actionColor.copy(alpha = 0.4f),
        )
    }

    AppGlassDialog(
        title = "效果范围",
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
            VivoLiquidSpec.areas.forEach { info ->
                val selected = info.id == selectedArea
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable {
                            haptic()
                            onSelect(info.id)
                            pickerOpen = false
                            dismissState?.invoke()
                        }
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = info.label,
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

/**
 * 闪卡与液态壁纸共用的标准 Miuix 蒙版编辑入口行（按「效果范围」动态显隐：修整主体 / 编辑涂抹选区）。
 */
@Composable
internal fun VivoMaskNavRow(
    title: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val haptic = rememberClickHaptic()
    val actionColor = MiuixTheme.colorScheme.onSurfaceVariantActions
    val tint = if (enabled) actionColor else actionColor.copy(alpha = 0.4f)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) {
                haptic()
                onClick()
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MiuixTheme.textStyles.headline1,
            color = if (enabled) Color.Unspecified else MiuixTheme.colorScheme.disabledOnSurface,
            modifier = Modifier.weight(1f),
        )
        Image(
            imageVector = MiuixIcons.ChevronForward,
            contentDescription = null,
            colorFilter = ColorFilter.tint(tint),
            modifier = Modifier.size(16.dp),
        )
    }
}

/**
 * 闪卡与液态壁纸共享的独立涂抹 / 擦除蒙版编辑浮页（基于 Miuix [GlassBottomSheet] + [VivoMaskCanvas]）。
 */
@Composable
internal fun VivoMaskEditorSheet(
    show: Boolean,
    family: Int,
    presetId: String,
    photoFile: String?,
    existingMaskFile: String?,
    isPaint: Boolean,
    onSaved: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptic = rememberClickHaptic()

    var canvasView by remember { mutableStateOf<VivoMaskCanvas?>(null) }
    var loading by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var segmenting by remember { mutableStateOf(false) }
    var eraseMode by remember { mutableStateOf(false) }
    var showMask by remember { mutableStateOf(true) }
    var brushSize by remember { mutableFloatStateOf(0.045f) }
    var historyTick by remember { mutableIntStateOf(0) }
    var photoAspect by remember { mutableFloatStateOf(0.56f) }

    fun releaseCanvas() {
        canvasView?.close()
        canvasView = null
    }

    LaunchedEffect(show, family, presetId, photoFile, existingMaskFile, isPaint) {
        if (!show) {
            releaseCanvas()
            return@LaunchedEffect
        }
        loading = true
        eraseMode = false
        showMask = true
        brushSize = 0.045f
        val created = withContext(Dispatchers.IO) {
            val photoF: File = VivoPresetStore.resolvePhotoFile(ctx, family, presetId, photoFile)
                ?: return@withContext null
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(photoF.absolutePath, opts)
            val maxSide = max(opts.outWidth, opts.outHeight).coerceAtLeast(1)
            val sample = (maxSide / 1280).coerceAtLeast(1)
            val photoBmp = BitmapFactory.decodeFile(
                photoF.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample },
            ) ?: return@withContext null

            val initMask: Bitmap? = runCatching {
                val customMaskFile = VivoPresetStore.namedFileOf(ctx, family, presetId, existingMaskFile)
                val raw = when {
                    customMaskFile != null -> BitmapFactory.decodeFile(customMaskFile.absolutePath)
                    photoFile.isNullOrEmpty() -> VivoPresetStore.loadFactoryMaskBitmap(ctx, family, isPaint)
                    else -> null
                }
                if (raw != null) {
                    val norm = VivoMaskGeometry.normalizeTexture(raw, photoBmp.width, photoBmp.height)
                    if (norm !== raw) raw.recycle()
                    norm
                } else {
                    null
                }
            }.getOrNull()

            Triple(photoBmp, initMask, photoBmp.width.toFloat() / photoBmp.height.coerceAtLeast(1).toFloat())
        }
        releaseCanvas()
        if (created != null) {
            photoAspect = created.third.coerceIn(0.42f, 0.85f)
            canvasView = VivoMaskCanvas(ctx, created.first, created.second).apply {
                brush = brushSize
                erase = eraseMode
                this.showMask = showMask
                onHistoryChanged = { historyTick++ }
            }
        } else {
            Toast.makeText(ctx, "无法加载壁纸原图", Toast.LENGTH_SHORT).show()
            onDismiss()
        }
        loading = false
    }

    DisposableEffect(Unit) {
        onDispose { releaseCanvas() }
    }

    fun runAiFill() {
        val view = canvasView ?: return
        if (segmenting || saving) return
        haptic()
        segmenting = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val photoF = VivoPresetStore.resolvePhotoFile(ctx, family, presetId, photoFile)
                    ?: return@withContext Result.failure<Pair<Bitmap, String>>(IllegalStateException("源图片不存在"))
                VivoSubjectSegmenter.segmentToBitmap(ctx, photoF)
            }
            segmenting = false
            result.onSuccess { (bmp, summary) ->
                if (canvasView === view) {
                    view.replaceMask(bmp)
                    historyTick++
                    Toast.makeText(ctx, summary, Toast.LENGTH_SHORT).show()
                }
                bmp.recycle()
            }.onFailure { err ->
                if (canvasView === view) {
                    Toast.makeText(ctx, err.message ?: "AI 识别失败", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun saveAndClose() {
        val view = canvasView ?: return
        if (saving || segmenting) return
        haptic()
        saving = true
        val copy = view.mask.copy(Bitmap.Config.ARGB_8888, false)
        scope.launch {
            val savedName = withContext(Dispatchers.IO) {
                try {
                    VivoPresetStore.saveMaskBitmap(ctx, family, presetId, isPaint, copy, toDraft = true)
                } finally {
                    copy.recycle()
                }
            }
            saving = false
            if (canvasView !== view) {
                if (savedName != null) {
                    withContext(Dispatchers.IO) {
                        VivoPresetStore.deleteDraftFile(ctx, family, presetId, savedName)
                    }
                }
                return@launch
            }
            if (savedName == null) {
                Toast.makeText(ctx, "保存蒙版失败", Toast.LENGTH_SHORT).show()
            } else {
                onSaved(savedName)
            }
        }
    }

    GlassBottomSheet(
        onDismissRequest = onDismiss,
        show = show,
        backdrop = LocalPageBackdrop.current,
        title = if (isPaint) "涂抹效果区域" else "修整主体蒙版",
        insideMargin = DpSize(24.dp, 0.dp),
        startAction = {
            IconButton(onClick = { haptic(); onDismiss() }) {
                MaskSheetCloseIcon()
            }
        },
        endAction = {
            IconButton(
                enabled = !loading && !saving && !segmenting && canvasView != null,
                onClick = { saveAndClose() },
            ) {
                MaskSheetCheckIcon(enabled = !loading && !saving && !segmenting && canvasView != null)
            }
        },
    ) { innerPadding ->
        val glassSurface = rememberGlassCardSurface()
        @Suppress("UNUSED_EXPRESSION")
        historyTick
        val canUndo = canvasView?.canUndo() == true

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(innerPadding)
                .padding(bottom = NavBarBottomGap),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(340.dp)
                    .squircleClip(16.dp)
                    .background(Color.Black.copy(alpha = 0.25f)),
                contentAlignment = Alignment.Center,
            ) {
                val view = canvasView
                if (view != null && !loading) {
                    AndroidView(
                        factory = { view },
                        update = { v ->
                            v.erase = eraseMode
                            v.showMask = showMask
                            v.brush = brushSize
                        },
                        modifier = Modifier
                            .fillMaxSize()
                            .aspectRatio(photoAspect, matchHeightConstraintsFirst = true),
                    )
                } else {
                    Text(
                        text = if (loading) "正在载入画布…" else "画布未就绪",
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                VivoCompactPill(
                    label = "画笔",
                    highlighted = !eraseMode,
                    idleBg = glassSurface,
                    enabled = !saving && !segmenting,
                    onClick = { haptic(); eraseMode = false },
                )
                VivoCompactPill(
                    label = "橡皮",
                    highlighted = eraseMode,
                    idleBg = glassSurface,
                    enabled = !saving && !segmenting,
                    onClick = { haptic(); eraseMode = true },
                )
                VivoCompactPill(
                    label = if (showMask) "隐藏蒙版" else "显示蒙版",
                    highlighted = !showMask,
                    idleBg = glassSurface,
                    enabled = !saving && !segmenting,
                    onClick = { haptic(); showMask = !showMask },
                )
                VivoCompactPill(
                    label = "撤销",
                    highlighted = false,
                    idleBg = glassSurface,
                    enabled = canUndo && !saving && !segmenting,
                    onClick = {
                        haptic()
                        canvasView?.undo()
                        historyTick++
                    },
                )
                VivoCompactPill(
                    label = "清空",
                    highlighted = false,
                    idleBg = glassSurface,
                    enabled = !saving && !segmenting,
                    onClick = {
                        haptic()
                        canvasView?.clearMask()
                        historyTick++
                    },
                )
                VivoCompactPill(
                    label = if (segmenting) "识别中…" else "AI 填充",
                    highlighted = false,
                    idleBg = glassSurface,
                    enabled = !saving && !segmenting,
                    onClick = { runAiFill() },
                )
            }

            Spacer(Modifier.height(12.dp))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .squircleClip(16.dp)
                    .background(glassSurface),
            ) {
                ParallaxSliderRow(
                    title = "笔刷大小",
                    text = "${(brushSize * 100f).roundToInt()}%",
                    value = brushSize,
                    range = 0.015f..0.12f,
                    steps = 20,
                    onValueChange = { brushSize = it.coerceIn(0.015f, 0.12f) },
                    onFinished = {},
                )
            }
        }
    }
}

@Composable
internal fun VivoCompactPill(
    label: String,
    highlighted: Boolean,
    idleBg: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val bg by animateColorAsState(
        targetValue = if (highlighted) MiuixTheme.colorScheme.primary else idleBg,
        animationSpec = tween(BUTTON_FADE_MS),
    )
    val fg by animateColorAsState(
        targetValue = when {
            !enabled -> MiuixTheme.colorScheme.disabledOnSurface
            highlighted -> MiuixTheme.colorScheme.onPrimary
            else -> MiuixTheme.colorScheme.onSurface
        },
        animationSpec = tween(BUTTON_FADE_MS),
    )
    Box(
        modifier = Modifier
            .squircleClip(12.dp)
            .background(bg)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.body2,
            color = fg,
        )
    }
}

@Composable
private fun MaskSheetCloseIcon() {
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

@Composable
private fun MaskSheetCheckIcon(enabled: Boolean) {
    val tint = if (enabled) {
        MiuixTheme.colorScheme.onSurface
    } else {
        MiuixTheme.colorScheme.disabledOnSurface
    }
    Canvas(
        modifier = Modifier
            .size(24.dp)
            .semantics { this.contentDescription = "保存" },
    ) {
        val stroke = 2.dp.toPx()
        val path = Path().apply {
            moveTo(size.width * 0.18f, size.height * 0.52f)
            lineTo(size.width * 0.42f, size.height * 0.74f)
            lineTo(size.width * 0.82f, size.height * 0.28f)
        }
        drawPath(
            path = path,
            color = tint,
            style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}
