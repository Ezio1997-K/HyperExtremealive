package com.frederic22.hyperextreme.ui

import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.frederic22.hyperextreme.vivo.VivoFlashSpec
import com.frederic22.hyperextreme.vivo.VivoPhotoViewport
import top.yukonga.miuix.kmp.basic.DropdownArrowEndAction
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.theme.LocalDismissState
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.max

/**
 * 与 Alive / [com.frederic22.hyperextreme.vivo.VivoGlassPass] 稳态公式同源的 AGSL 预览着色器
 *（minSdk 33 原生 `RuntimeShader`，零外部资源增量）。
 */
private const val VIVO_PREVIEW_GLASS_AGSL = """
uniform shader uContent;
uniform float2 uSize;
uniform float uStyle;

float texHash21(float2 p) {
    float2 q = fract(p * float2(0.1031, 0.1030));
    q += dot(q, q.yx + 33.33);
    return fract((q.x + q.y) * q.x);
}

float texSmoothNoise(float2 p) {
    float2 cell = floor(p);
    float2 f = fract(p);
    float2 u = f * f * (3.0 - 2.0 * f);
    float n00 = texHash21(cell);
    float n10 = texHash21(cell + float2(1.0, 0.0));
    float n01 = texHash21(cell + float2(0.0, 1.0));
    float n11 = texHash21(cell + float2(1.0, 1.0));
    return mix(mix(n00, n10, u.x), mix(n01, n11, u.x), u.y);
}

half3 sampleUv(float2 uv, float2 sz) {
    float2 px = clamp(uv, float2(0.0), float2(1.0)) * max(sz - float2(1.0), float2(0.0)) + float2(0.5);
    return uContent.eval(px).rgb;
}

half3 softBlur5(float2 uv, float2 rad, float2 sz) {
    half3 acc = sampleUv(uv, sz) * 0.44;
    acc += sampleUv(uv + float2( rad.x,  rad.y * 0.45), sz) * 0.14;
    acc += sampleUv(uv + float2(-rad.x, -rad.y * 0.45), sz) * 0.14;
    acc += sampleUv(uv + float2(-rad.x * 0.45,  rad.y), sz) * 0.14;
    acc += sampleUv(uv + float2( rad.x * 0.45, -rad.y), sz) * 0.14;
    return acc;
}

half4 main(float2 fragCoord) {
    float2 sz = max(uSize, float2(1.0));
    float2 uv = fragCoord / sz;
    if (uStyle < 0.5) {
        return uContent.eval(fragCoord);
    }
    float minDim = min(sz.x, sz.y);
    if (uStyle < 2.5) {
        bool curved = uStyle > 1.5;
        float wave = curved ? (0.045 * sin(uv.y * 37.7)) : 0.0;
        float ribWidth = curved ? 0.050 : 0.040;
        float localX = fract(((uv.x - 0.5) - wave) / ribWidth + 0.5);
        float lensCurve = localX * localX * localX;
        float focus = curved ? 0.5 : 0.7;
        float distF = abs(lensCurve - focus);
        float g = (lensCurve < focus) ? (distF / focus) : (distF / (1.0 - focus));
        float refractDir = (1.0 - sqrt(clamp(g, 0.0, 1.0))) * 2.0 - 1.0;
        float ampX = 0.030;
        float ampY = curved ? -0.007 : 0.0;
        float2 ruv = clamp(uv + float2(refractDir * ampX, refractDir * ampY), float2(0.0), float2(1.0));
        float blurPx = max(2.2 * (minDim / 1080.0), 0.75);
        float2 blurRad = float2(blurPx / sz.x, blurPx / sz.y);
        return half4(clamp(softBlur5(ruv, blurRad, sz), half3(0.0), half3(1.0)), 1.0);
    }
    float cellPx = max(2.6 * (minDim / 1080.0), 1.35);
    float2 p = fragCoord / cellPx;
    float stepCell = 1.0 / cellPx;
    float h0 = texSmoothNoise(p);
    float hx = texSmoothNoise(p - float2(stepCell, 0.0));
    float hy = texSmoothNoise(p - float2(0.0, stepCell));
    float2 grad = float2(hx - h0, hy - h0);
    float2 ruv = clamp(uv + grad * 0.095, float2(0.0), float2(1.0));
    float blurPx = max(2.4 * (minDim / 1080.0), 0.9);
    float2 blurRad = float2(blurPx / sz.x, blurPx / sz.y);
    return half4(clamp(softBlur5(ruv, blurRad, sz), half3(0.0), half3(1.0)), 1.0);
}
"""

private const val VIVO_DUAL_SLOT_SCALE = 0.8f
private val VIVO_DUAL_SLOT_GAP = 12.dp

/** 为指定像素视口构建实时玻璃纹理 [RenderEffect]；`texStyle == 0` 或尺寸未就绪时返回 null。 */
@Composable
internal fun rememberGlassPreviewRenderEffect(
    texStyle: Int,
    widthPx: Float,
    heightPx: Float,
): RenderEffect? = remember(texStyle, widthPx, heightPx) {
    if (texStyle <= VivoFlashSpec.TEX_STYLE_NONE || widthPx <= 1f || heightPx <= 1f) {
        null
    } else {
        runCatching {
            val shader = RuntimeShader(VIVO_PREVIEW_GLASS_AGSL).apply {
                setFloatUniform("uSize", widthPx, heightPx)
                setFloatUniform("uStyle", texStyle.toFloat())
            }
            AndroidRenderEffect
                .createRuntimeShaderEffect(shader, "uContent")
                .asComposeRenderEffect()
        }.getOrNull()
    }
}

/**
 * 闪卡 / 液态三级页共享的「锁屏 + 桌面」双卡平铺预览（与 [TriStatePreviewRow] 同款比例、圆角、描边、间距与底部标签）：
 * - 常规态：左右两卡各自按 `texStyle` + `texScope` 实时挂载 `RuntimeShader` 玻璃纹理，所见即所得；
 * - 取景态（`cropEditing == true`）：两卡临时隐藏玻璃纹理以清晰原图辅助对位，在任意一卡拖动/双指缩放实时联动。
 */
@Composable
internal fun VivoDualPreviewRow(
    previewBmp: ImageBitmap?,
    importing: Boolean,
    screen: Size,
    glassSurface: Color,
    cropEditing: Boolean,
    cropX: Float,
    cropY: Float,
    cropZoom: Float,
    texStyle: Int,
    texScope: Int,
    onCropChange: (Float, Float, Float) -> Unit,
) {
    val density = LocalDensity.current
    val screenAspect = (screen.width.toFloat() / screen.height.coerceAtLeast(1).toFloat()).coerceIn(0.38f, 0.7f)
    val lockTex = if (!cropEditing && texStyle > VivoFlashSpec.TEX_STYLE_NONE &&
        (texScope == VivoFlashSpec.TEX_SCOPE_LOCK || texScope == VivoFlashSpec.TEX_SCOPE_GLOBAL)
    ) {
        texStyle
    } else {
        VivoFlashSpec.TEX_STYLE_NONE
    }
    val deskTex = if (!cropEditing && texStyle > VivoFlashSpec.TEX_STYLE_NONE &&
        (texScope == VivoFlashSpec.TEX_SCOPE_DESKTOP || texScope == VivoFlashSpec.TEX_SCOPE_GLOBAL)
    ) {
        texStyle
    } else {
        VivoFlashSpec.TEX_STYLE_NONE
    }

    BoxWithConstraints(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        val idealW: Dp = with(density) { (screen.width * CARD_WIDTH_RATIO * VIVO_DUAL_SLOT_SCALE).toDp() }
        val maxFitW: Dp = ((maxWidth - VIVO_DUAL_SLOT_GAP) / 2f).coerceAtLeast(96.dp)
        val slotW: Dp = if (idealW < maxFitW) idealW else maxFitW
        val slotH: Dp = (slotW.value / screenAspect).dp
        val slotRadiusPx = rememberCardRadiusPx(
            with(density) { slotW.toPx() },
            screen.width.toFloat(),
        )
        val slotRadius: Dp = with(density) { slotRadiusPx.toDp() }

        Row(
            modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(VIVO_DUAL_SLOT_GAP, Alignment.CenterHorizontally),
        ) {
            VivoDualSlotCard(
                title = "锁屏",
                previewBmp = previewBmp,
                importing = importing,
                width = slotW,
                height = slotH,
                radius = slotRadius,
                glassSurface = glassSurface,
                cropEditing = cropEditing,
                cropX = cropX,
                cropY = cropY,
                cropZoom = cropZoom,
                activeTexStyle = lockTex,
                onCropChange = onCropChange,
            )
            VivoDualSlotCard(
                title = "桌面",
                previewBmp = previewBmp,
                importing = importing,
                width = slotW,
                height = slotH,
                radius = slotRadius,
                glassSurface = glassSurface,
                cropEditing = cropEditing,
                cropX = cropX,
                cropY = cropY,
                cropZoom = cropZoom,
                activeTexStyle = deskTex,
                onCropChange = onCropChange,
            )
        }
    }
}

@Composable
private fun VivoDualSlotCard(
    title: String,
    previewBmp: ImageBitmap?,
    importing: Boolean,
    width: Dp,
    height: Dp,
    radius: Dp,
    glassSurface: Color,
    cropEditing: Boolean,
    cropX: Float,
    cropY: Float,
    cropZoom: Float,
    activeTexStyle: Int,
    onCropChange: (Float, Float, Float) -> Unit,
) {
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    val latestCropX by rememberUpdatedState(cropX)
    val latestCropY by rememberUpdatedState(cropY)
    val latestCropZoom by rememberUpdatedState(cropZoom)
    val latestOnCropChange by rememberUpdatedState(onCropChange)
    val primary = MiuixTheme.colorScheme.primary
    val previewGlassEffect = rememberGlassPreviewRenderEffect(
        texStyle = activeTexStyle,
        widthPx = boxSize.width.toFloat(),
        heightPx = boxSize.height.toFloat(),
    )

    Column(
        modifier = Modifier.width(width),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(width, height)
                .squircleClip(radius)
                .background(glassSurface)
                .then(
                    when {
                        cropEditing -> Modifier.squircleStroke({ 2.dp }, { primary }, radius)
                        previewBmp != null -> Modifier.squircleStroke({ CARD_STROKE_WIDTH }, { CARD_STROKE }, radius)
                        else -> Modifier
                    },
                )
                .clipToBounds()
                .onSizeChanged { boxSize = it }
                .then(
                    if (cropEditing) {
                        // 仅依赖图片、尺寸与编辑态，移除 cropX/Y/Zoom 避免首帧提交即重启手势协程导致拖动/缩放中断
                        Modifier.pointerInput(previewBmp, boxSize, cropEditing) {
                            val bmp = previewBmp ?: return@pointerInput
                            if (boxSize.width <= 0 || boxSize.height <= 0) return@pointerInput
                            val vp = VivoPhotoViewport().apply {
                                dimensions(bmp.width, bmp.height, boxSize.width, boxSize.height)
                            }
                            var synced = false
                            var lastEmittedX = Float.NaN
                            var lastEmittedY = Float.NaN
                            var lastEmittedZoom = Float.NaN
                            detectTransformGestures { centroid, pan, zoomChange, _ ->
                                val cx = latestCropX
                                val cy = latestCropY
                                val cz = latestCropZoom
                                if (!synced || cx != lastEmittedX || cy != lastEmittedY || cz != lastEmittedZoom) {
                                    vp.restore(cx, cy, cz)
                                    synced = true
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
                                val nx = vp.centerX()
                                val ny = vp.centerY()
                                val nz = vp.zoom()
                                lastEmittedX = nx
                                lastEmittedY = ny
                                lastEmittedZoom = nz
                                latestOnCropChange(nx, ny, nz)
                            }
                        }
                    } else {
                        Modifier
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (previewBmp != null && boxSize.width > 0 && boxSize.height > 0) {
                val vp = remember(previewBmp, boxSize, cropX, cropY, cropZoom) {
                    VivoPhotoViewport().apply {
                        dimensions(previewBmp.width, previewBmp.height, boxSize.width, boxSize.height)
                        restore(cropX, cropY, cropZoom)
                    }
                }
                val baseScale = max(
                    boxSize.width.toFloat() / previewBmp.width.toFloat(),
                    boxSize.height.toFloat() / previewBmp.height.toFloat(),
                )
                val renderedW = previewBmp.width * baseScale * vp.zoom()
                val renderedH = previewBmp.height * baseScale * vp.zoom()
                val tx = (0.5f - vp.centerX()) * renderedW
                val ty = (0.5f - vp.centerY()) * renderedH
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            renderEffect = previewGlassEffect
                        },
                ) {
                    Image(
                        bitmap = previewBmp,
                        contentDescription = title,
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
                }
            } else if (previewBmp != null) {
                Image(
                    bitmap = previewBmp,
                    contentDescription = title,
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
        Spacer(Modifier.height(8.dp))
        Text(
            text = title,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** 闪卡 / 液态三级页共享的纯文本 `AppGlassDialog` 单选行（复用 `DropdownArrowEndAction` + 蓝 `✓`）。 */
@Composable
internal fun VivoOptionDialogRow(
    title: String,
    options: List<String>,
    selectedIndex: Int,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    var pickerOpen by remember { mutableStateOf(false) }
    val haptic = rememberClickHaptic()
    val actionColor = MiuixTheme.colorScheme.onSurfaceVariantActions
    val effectiveColor = if (enabled) actionColor else actionColor.copy(alpha = 0.4f)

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
            text = title,
            style = MiuixTheme.textStyles.headline1,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = options.getOrElse(selectedIndex) { options.firstOrNull().orEmpty() },
            fontSize = MiuixTheme.textStyles.body2.fontSize,
            color = effectiveColor,
            modifier = Modifier.padding(end = 8.dp),
        )
        DropdownArrowEndAction(actionColor = effectiveColor)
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
