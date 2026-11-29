package com.frederic22.hyperextreme.ui

import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.frederic22.hyperextreme.ui.nav.NavBarBottomGap
import com.frederic22.hyperextreme.vivo.VivoFlashPreset
import com.frederic22.hyperextreme.vivo.VivoFlashSpec
import com.frederic22.hyperextreme.vivo.VivoLiquidSpec
import com.frederic22.hyperextreme.vivo.VivoPhotoViewport
import com.frederic22.hyperextreme.vivo.VivoPresetStore
import com.frederic22.hyperextreme.vivo.VivoSubjectSegmenter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.DropdownArrowEndAction
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.theme.LocalDismissState
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

private val FLASH_SHEET_CARD_RADIUS = 16.dp
private val FLASH_SHEET_CHIP_RADIUS = 12.dp

/**
 * 闪卡壁纸三级玻璃编辑浮页（Stage 2A + 2B 共享 AI/涂抹蒙版体系；
 * 对齐上游 [AliveGroupSheet] 清爽排版，开关项下不堆砌小字备注）。
 */
@Composable
internal fun VivoFlashDetailSheet(
    show: Boolean,
    preset: VivoFlashPreset?,
    isNew: Boolean,
    onSave: (VivoFlashPreset) -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptic = rememberClickHaptic()
    val screen = rememberScreenSizePx()

    var working by remember { mutableStateOf<VivoFlashPreset?>(null) }
    var style by remember { mutableIntStateOf(1) }
    var area by remember { mutableIntStateOf(VivoLiquidSpec.AREA_FULL) }
    var pattern by remember { mutableStateOf(VivoFlashSpec.DEFAULT_PATTERN) }
    var photoFile by remember { mutableStateOf<String?>(null) }
    var subjectFile by remember { mutableStateOf<String?>(null) }
    var paintFile by remember { mutableStateOf<String?>(null) }
    var cropX by remember { mutableFloatStateOf(0.5f) }
    var cropY by remember { mutableFloatStateOf(0.5f) }
    var cropZoom by remember { mutableFloatStateOf(1f) }
    var sensitivity by remember { mutableIntStateOf(0) }
    var wallpaperZoom by remember { mutableStateOf(true) }
    var aodAnimation by remember { mutableStateOf(true) }
    var cropEditing by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var segmenting by remember { mutableStateOf(false) }
    var sessionToken by remember { mutableIntStateOf(0) }
    var photoToken by remember { mutableIntStateOf(0) }

    var maskEditorOpen by remember { mutableStateOf(false) }
    var maskEditorPaint by remember { mutableStateOf(false) }

    var previewBmp by remember { mutableStateOf<ImageBitmap?>(null) }
    var styleThumbs by remember { mutableStateOf<Map<Int, ImageBitmap>>(emptyMap()) }

    LaunchedEffect(show, preset?.id) {
        sessionToken++
        photoToken++
        importing = false
        segmenting = false
        if (!show) return@LaunchedEffect
        val p = preset ?: return@LaunchedEffect
        working = p
        style = p.style
        area = p.area
        pattern = p.pattern
        photoFile = p.photoFile
        subjectFile = p.subjectFile
        paintFile = p.paintFile
        cropX = p.cropX
        cropY = p.cropY
        cropZoom = p.cropZoom
        sensitivity = p.sensitivity
        wallpaperZoom = p.wallpaperZoom
        aodAnimation = p.aodAnimation
        cropEditing = false
        maskEditorOpen = false
    }

    LaunchedEffect(show) {
        if (!show || styleThumbs.size == VivoFlashSpec.styles.size) return@LaunchedEffect
        styleThumbs = withContext(Dispatchers.IO) {
            VivoFlashSpec.styles.mapNotNull { info ->
                val bmp = runCatching {
                    ctx.assets.open(info.previewAsset).use { BitmapFactory.decodeStream(it)?.asImageBitmap() }
                }.getOrNull()
                if (bmp != null) info.id to bmp else null
            }.toMap()
        }
    }

    LaunchedEffect(show, working?.id, photoFile) {
        if (!show) return@LaunchedEffect
        val current = working ?: return@LaunchedEffect
        previewBmp = withContext(Dispatchers.IO) {
            val file: File? = VivoPresetStore.resolvePhotoFile(ctx, VivoFlashSpec.FAMILY_FLASH, current.id, photoFile)
            file?.let { f ->
                runCatching {
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(f.absolutePath, opts)
                    val maxSide = max(opts.outWidth, opts.outHeight).coerceAtLeast(1)
                    val sample = (maxSide / 1080).coerceAtLeast(1)
                    BitmapFactory.decodeFile(
                        f.absolutePath,
                        BitmapFactory.Options().apply { inSampleSize = sample },
                    )?.asImageBitmap()
                }.getOrNull()
            }
        }
    }

    fun triggerAiSegment(targetArea: Int? = null, fallbackAreaOnFailure: Int? = null) {
        val p = working ?: return
        if (segmenting || importing) return
        val presetId = p.id
        val capturedSession = sessionToken
        val capturedPhoto = photoToken
        val capturedPhotoFile = photoFile
        segmenting = true
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                val src = VivoPresetStore.resolvePhotoFile(ctx, VivoFlashSpec.FAMILY_FLASH, presetId, capturedPhotoFile)
                    ?: return@withContext Result.failure<Pair<String, String>>(IllegalStateException("源图片不存在"))
                VivoSubjectSegmenter.segmentAndSave(ctx, VivoFlashSpec.FAMILY_FLASH, presetId, src, toDraft = true)
            }
            val stale = capturedSession != sessionToken || capturedPhoto != photoToken || working?.id != presetId
            if (stale) {
                res.getOrNull()?.first?.let { staleDraft ->
                    withContext(Dispatchers.IO) {
                        VivoPresetStore.deleteDraftFile(ctx, VivoFlashSpec.FAMILY_FLASH, presetId, staleDraft)
                    }
                }
                if (capturedSession == sessionToken) segmenting = false
                return@launch
            }
            segmenting = false
            res.onSuccess { (savedName, summary) ->
                subjectFile = savedName
                if (targetArea != null) area = targetArea
                Toast.makeText(ctx, summary, Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                if (fallbackAreaOnFailure != null) area = fallbackAreaOnFailure
                Toast.makeText(ctx, err.message ?: "主体识别失败", Toast.LENGTH_LONG).show()
            }
        }
    }

    val photoPicker = rememberLauncherForActivityResult(
        contract = ImagePick.One(),
    ) { result ->
        val p = working ?: return@rememberLauncherForActivityResult
        val uri = ImagePick.consume(ctx, result).firstOrNull()
            ?: return@rememberLauncherForActivityResult
        val presetId = p.id
        val capturedSession = sessionToken
        scope.launch {
            importing = true
            val savedName = withContext(Dispatchers.IO) {
                VivoPresetStore.importPhoto(ctx, presetId, uri, toDraft = true)
            }
            if (capturedSession != sessionToken || working?.id != presetId) {
                if (savedName != null) {
                    withContext(Dispatchers.IO) {
                        VivoPresetStore.deleteDraftFile(ctx, VivoFlashSpec.FAMILY_FLASH, presetId, savedName)
                    }
                }
                return@launch
            }
            importing = false
            if (savedName == null) {
                Toast.makeText(ctx, "图片导入失败", Toast.LENGTH_SHORT).show()
            } else {
                photoToken++
                photoFile = savedName
                subjectFile = null
                paintFile = null
                cropX = 0.5f
                cropY = 0.5f
                cropZoom = 1f
                if (area == VivoLiquidSpec.AREA_SUBJECT || area == VivoLiquidSpec.AREA_BACKGROUND) {
                    triggerAiSegment(fallbackAreaOnFailure = VivoLiquidSpec.AREA_FULL)
                }
            }
        }
    }

    fun commitAndClose() {
        val base = working ?: return
        val next = base.copy(
            style = style,
            area = area,
            pattern = pattern,
            photoFile = photoFile,
            subjectFile = subjectFile,
            paintFile = paintFile,
            cropX = cropX,
            cropY = cropY,
            cropZoom = cropZoom,
            sensitivity = sensitivity,
            wallpaperZoom = wallpaperZoom,
            aodAnimation = aodAnimation,
        )
        haptic()
        onSave(next)
    }

    GlassBottomSheet(
        onDismissRequest = onDismiss,
        show = show,
        backdrop = LocalPageBackdrop.current,
        title = if (isNew) "新建闪卡预设" else "编辑闪卡预设",
        insideMargin = DpSize(24.dp, 0.dp),
        startAction = {
            IconButton(onClick = { haptic(); onDismiss() }) {
                FlashSheetCloseIcon()
            }
        },
        endAction = {
            IconButton(
                enabled = !importing && !segmenting && working != null,
                onClick = { commitAndClose() },
            ) {
                FlashSheetCheckIcon(enabled = !importing && !segmenting && working != null)
            }
        },
    ) { innerPadding ->
        val glassSurface = rememberGlassCardSurface()
        val aspect = (screen.width.toFloat() / screen.height.toFloat()).coerceIn(0.38f, 0.7f)

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState(), enabled = !cropEditing)
                .padding(innerPadding)
                .padding(bottom = NavBarBottomGap),
        ) {
            // ── 顶部取景预览卡（支持「调整取景」手势拖动与双指缩放）──
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                var boxSize by remember { mutableStateOf(IntSize.Zero) }
                val borderColor = if (cropEditing) MiuixTheme.colorScheme.primary else Color.Transparent
                Box(
                    modifier = Modifier
                        .width(168.dp)
                        .aspectRatio(aspect)
                        .squircleClip(FLASH_SHEET_CARD_RADIUS)
                        .background(glassSurface)
                        .border(if (cropEditing) 2.dp else 0.dp, borderColor)
                        .clipToBounds()
                        .onSizeChanged { boxSize = it }
                        .then(
                            if (cropEditing) {
                                Modifier.pointerInput(previewBmp, boxSize) {
                                    detectTransformGestures { centroid, pan, zoomChange, _ ->
                                        val bmp = previewBmp ?: return@detectTransformGestures
                                        if (boxSize.width <= 0 || boxSize.height <= 0) return@detectTransformGestures
                                        val vp = VivoPhotoViewport().apply {
                                            dimensions(bmp.width, bmp.height, boxSize.width, boxSize.height)
                                            restore(cropX, cropY, cropZoom)
                                        }
                                        if (zoomChange != 1f) {
                                            vp.scale(
                                                zoomChange,
                                                (centroid.x / boxSize.width).coerceIn(0f, 1f),
                                                (centroid.y / boxSize.height).coerceIn(0f, 1f),
                                            )
                                        }
                                        if (pan.x != 0f || pan.y != 0f) {
                                            vp.drag(pan.x / boxSize.width, pan.y / boxSize.height)
                                        }
                                        cropX = vp.centerX()
                                        cropY = vp.centerY()
                                        cropZoom = vp.zoom()
                                    }
                                }
                            } else {
                                Modifier
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    val bmp = previewBmp
                    if (bmp != null && boxSize.width > 0 && boxSize.height > 0) {
                        val vp = remember(bmp, boxSize, cropX, cropY, cropZoom) {
                            VivoPhotoViewport().apply {
                                dimensions(bmp.width, bmp.height, boxSize.width, boxSize.height)
                                restore(cropX, cropY, cropZoom)
                            }
                        }
                        val baseScale = max(
                            boxSize.width.toFloat() / bmp.width.toFloat(),
                            boxSize.height.toFloat() / bmp.height.toFloat(),
                        )
                        val renderedW = bmp.width * baseScale * vp.zoom()
                        val renderedH = bmp.height * baseScale * vp.zoom()
                        val tx = (0.5f - vp.centerX()) * renderedW
                        val ty = (0.5f - vp.centerY()) * renderedH
                        Image(
                            bitmap = bmp,
                            contentDescription = "闪卡壁纸预览",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    scaleX = vp.zoom()
                                    scaleY = vp.zoom()
                                    translationX = tx
                                    translationY = ty
                                },
                        )
                    } else if (bmp != null) {
                        Image(
                            bitmap = bmp,
                            contentDescription = "闪卡壁纸预览",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Text(
                            text = if (importing) "正在导入…" else "加载中…",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }

            // ── 换图与取景操作条 ──
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            ) {
                FlashActionPill(
                    label = if (importing) "导入中…" else "更换照片",
                    highlighted = false,
                    glassSurface = glassSurface,
                    enabled = !importing && !segmenting,
                    onClick = {
                        haptic()
                        photoPicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                        )
                    },
                )
                FlashActionPill(
                    label = if (cropEditing) "完成取景" else "调整取景",
                    highlighted = cropEditing,
                    glassSurface = glassSurface,
                    enabled = !importing && !segmenting,
                    onClick = {
                        haptic()
                        cropEditing = !cropEditing
                    },
                )
                if (cropEditing) {
                    FlashActionPill(
                        label = "复位",
                        highlighted = false,
                        glassSurface = glassSurface,
                        enabled = true,
                        onClick = {
                            haptic()
                            cropX = 0.5f
                            cropY = 0.5f
                            cropZoom = 1f
                        },
                    )
                } else if (photoFile != null) {
                    FlashActionPill(
                        label = "内置壁纸",
                        highlighted = false,
                        glassSurface = glassSurface,
                        enabled = !importing && !segmenting,
                        onClick = {
                            haptic()
                            photoToken++
                            photoFile = null
                            subjectFile = null
                            paintFile = null
                            cropX = 0.5f
                            cropY = 0.5f
                            cropZoom = 1f
                        },
                    )
                }
            }

            // ── 设置卡片（样式下拉 + 光斑图案 + 效果范围与按需编辑行 + 陀螺仪灵敏度 + 纯净开关）──
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp)
                    .squircleClip(FLASH_SHEET_CARD_RADIUS)
                    .background(glassSurface),
            ) {
                FlashStyleDropdownRow(
                    selectedStyle = style,
                    styleThumbs = styleThumbs,
                    enabled = !importing && !segmenting,
                    onSelect = { style = it },
                )
                if (style == 3) {
                    FlashPatternDropdownRow(
                        selectedPattern = pattern,
                        enabled = !importing && !segmenting,
                        onSelect = { pattern = it },
                    )
                }
                VivoAreaDropdownRow(
                    selectedArea = area,
                    enabled = !importing && working != null,
                    loading = segmenting,
                    onSelect = { nextArea ->
                        val hasSubject = photoFile.isNullOrEmpty() || !subjectFile.isNullOrEmpty()
                        val hasPaint = !paintFile.isNullOrEmpty()
                        when {
                            nextArea == VivoLiquidSpec.AREA_PAINT && !hasPaint -> {
                                maskEditorPaint = true
                                maskEditorOpen = true
                            }
                            (nextArea == VivoLiquidSpec.AREA_SUBJECT || nextArea == VivoLiquidSpec.AREA_BACKGROUND) && !hasSubject -> {
                                triggerAiSegment(targetArea = nextArea)
                            }
                            else -> area = nextArea
                        }
                    },
                )
                when (area) {
                    VivoLiquidSpec.AREA_SUBJECT, VivoLiquidSpec.AREA_BACKGROUND -> {
                        VivoMaskNavRow(
                            title = "修整主体",
                            enabled = !importing && !segmenting && working != null,
                            onClick = {
                                maskEditorPaint = false
                                maskEditorOpen = true
                            },
                        )
                    }
                    VivoLiquidSpec.AREA_PAINT -> {
                        VivoMaskNavRow(
                            title = "编辑涂抹选区",
                            enabled = !importing && !segmenting && working != null,
                            onClick = {
                                maskEditorPaint = true
                                maskEditorOpen = true
                            },
                        )
                    }
                }
                ParallaxSliderRow(
                    title = "陀螺仪灵敏度",
                    text = VivoFlashSpec.formatSensitivity(sensitivity),
                    value = sensitivity.toFloat(),
                    range = VivoFlashSpec.SENSITIVITY_MIN.toFloat()..VivoFlashSpec.SENSITIVITY_MAX.toFloat(),
                    steps = 19,
                    onValueChange = { raw ->
                        sensitivity = ((raw / 5f).roundToInt() * 5)
                            .coerceIn(VivoFlashSpec.SENSITIVITY_MIN, VivoFlashSpec.SENSITIVITY_MAX)
                    },
                    onFinished = {},
                )
                CleanSheetSwitchRow(
                    title = "系统三态缩放",
                    checked = wallpaperZoom,
                    onCheckedChange = {
                        haptic()
                        wallpaperZoom = it
                    },
                )
                CleanSheetSwitchRow(
                    title = "息屏效果动画",
                    checked = aodAnimation,
                    onCheckedChange = {
                        haptic()
                        aodAnimation = it
                    },
                )
            }
        }
    }

    val cur = working
    if (cur != null) {
        VivoMaskEditorSheet(
            show = maskEditorOpen,
            family = VivoFlashSpec.FAMILY_FLASH,
            presetId = cur.id,
            photoFile = photoFile,
            existingMaskFile = if (maskEditorPaint) paintFile else subjectFile,
            isPaint = maskEditorPaint,
            onSaved = { savedName ->
                maskEditorOpen = false
                if (maskEditorPaint) {
                    paintFile = savedName
                    area = VivoLiquidSpec.AREA_PAINT
                } else {
                    subjectFile = savedName
                    if (area != VivoLiquidSpec.AREA_BACKGROUND) area = VivoLiquidSpec.AREA_SUBJECT
                }
            },
            onDismiss = { maskEditorOpen = false },
        )
    }
}

@Composable
private fun FlashStyleDropdownRow(
    selectedStyle: Int,
    styleThumbs: Map<Int, ImageBitmap>,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    var pickerOpen by remember { mutableStateOf(false) }
    val haptic = rememberClickHaptic()
    val actionColor = MiuixTheme.colorScheme.onSurfaceVariantActions

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) {
                haptic()
                pickerOpen = true
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "闪卡样式",
            style = MiuixTheme.textStyles.headline1,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = VivoFlashSpec.styleName(selectedStyle),
            fontSize = MiuixTheme.textStyles.body2.fontSize,
            color = if (enabled) actionColor else actionColor.copy(alpha = 0.4f),
            modifier = Modifier.padding(end = 8.dp),
        )
        DropdownArrowEndAction(
            actionColor = if (enabled) actionColor else actionColor.copy(alpha = 0.4f),
        )
    }

    AppGlassDialog(
        title = "闪卡样式",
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
            VivoFlashSpec.styles.forEach { info ->
                val selected = info.id == selectedStyle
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
                    val thumb = styleThumbs[info.id]
                    if (thumb != null) {
                        Image(
                            bitmap = thumb,
                            contentDescription = info.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(56.dp)
                                .squircleClip(12.dp),
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .squircleClip(12.dp)
                                .background(MiuixTheme.colorScheme.surfaceContainer),
                        )
                    }
                    Spacer(Modifier.width(14.dp))
                    Text(
                        text = info.name,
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
private fun FlashPatternDropdownRow(
    selectedPattern: String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    var pickerOpen by remember { mutableStateOf(false) }
    val haptic = rememberClickHaptic()
    val actionColor = MiuixTheme.colorScheme.onSurfaceVariantActions
    val currentLabel = VivoFlashSpec.patterns.firstOrNull { it.id == selectedPattern }?.label
        ?: VivoFlashSpec.patterns.first().label

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) {
                haptic()
                pickerOpen = true
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "光斑图案",
            style = MiuixTheme.textStyles.headline1,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = currentLabel,
            fontSize = MiuixTheme.textStyles.body2.fontSize,
            color = if (enabled) actionColor else actionColor.copy(alpha = 0.4f),
            modifier = Modifier.padding(end = 8.dp),
        )
        DropdownArrowEndAction(
            actionColor = if (enabled) actionColor else actionColor.copy(alpha = 0.4f),
        )
    }

    AppGlassDialog(
        title = "光斑图案",
        show = pickerOpen,
        onDismissRequest = { pickerOpen = false },
    ) {
        val dismissState = LocalDismissState.current
        val primary = MiuixTheme.colorScheme.primary
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            VivoFlashSpec.patterns.forEach { pat ->
                val selected = pat.id == selectedPattern
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable {
                            haptic()
                            onSelect(pat.id)
                            pickerOpen = false
                            dismissState?.invoke()
                        }
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = pat.label,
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
private fun FlashActionPill(
    label: String,
    highlighted: Boolean,
    glassSurface: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val bg by animateColorAsState(
        targetValue = if (highlighted) MiuixTheme.colorScheme.primary else glassSurface,
        animationSpec = tween(BUTTON_FADE_MS),
    )
    val fg by animateColorAsState(
        targetValue = if (highlighted) {
            MiuixTheme.colorScheme.onPrimary
        } else {
            MiuixTheme.colorScheme.onSurface
        },
        animationSpec = tween(BUTTON_FADE_MS),
    )
    Box(
        modifier = Modifier
            .squircleClip(FLASH_SHEET_CHIP_RADIUS)
            .background(bg)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.body2,
            color = fg,
        )
    }
}

@Composable
private fun FlashSheetCloseIcon() {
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
private fun FlashSheetCheckIcon(enabled: Boolean) {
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
