package com.frederic22.hyperextreme.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.frederic22.hyperextreme.data.MaskPrefs
import com.frederic22.hyperextreme.screenoff.ScreenOffConfig
import com.frederic22.hyperextreme.screenoff.ScreenOffEffect
import com.frederic22.hyperextreme.screenoff.ScreenOffPrefs
import com.frederic22.hyperextreme.screenoff.ScreenOffRenderer
import com.frederic22.hyperextreme.screenoff.ScreenOffThumbnails
import com.frederic22.hyperextreme.screenoff.ScreenOffZone
import com.frederic22.hyperextreme.ui.icons.ChevronBackwardIcon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 轻量全屏实时熄屏特效预览页：
 * - 黑底沉浸式全屏 `Canvas` 实时驱动 [ScreenOffRenderer]（点击画面随时重播）；
 * - 顶部返回 + 特效名 + 更换/恢复自定义预览底图（走兼容 HyperOS 4 的 [ImagePick.One]）；
 * - 底部「重播」与「应用」按钮。
 */
class ScreenOffPreviewActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )
        val initialEffect = ScreenOffEffect.fromKey(intent.getStringExtra(EXTRA_EFFECT_KEY))
        val previewConfigOverride = intent.getStringExtra(EXTRA_PREVIEW_CFG)
            ?.takeIf { it.isNotBlank() }
            ?.let { ScreenOffConfig.decode(it) }
        val prefs = MaskPrefs(this)
        setContent {
            val controller = rememberThemeController(
                ThemeMode.of(prefs.themeMode),
                prefs.monetColor,
            )
            MiuixTheme(controller = controller, textStyles = HyperTextStyles) {
                ScreenOffPreviewScreen(
                    effect = initialEffect,
                    overrideConfig = previewConfigOverride,
                    onApplied = {
                        setResult(RESULT_OK)
                        finish()
                    },
                    onBack = { finish() },
                )
            }
        }
    }

    companion object {
        private const val EXTRA_EFFECT_KEY = "effect_key"
        private const val EXTRA_PREVIEW_CFG = "preview_cfg"

        fun intent(context: Context, effectKey: String, encodedConfig: String? = null): Intent =
            Intent(context, ScreenOffPreviewActivity::class.java)
                .putExtra(EXTRA_EFFECT_KEY, effectKey)
                .apply {
                    if (!encodedConfig.isNullOrBlank()) {
                        putExtra(EXTRA_PREVIEW_CFG, encodedConfig)
                    }
                }
    }
}

@Composable
private fun ScreenOffPreviewScreen(
    effect: ScreenOffEffect,
    overrideConfig: ScreenOffConfig?,
    onApplied: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptic = rememberClickHaptic()

    val config = remember(effect.key, overrideConfig) {
        (overrideConfig ?: ScreenOffPrefs.load(context)).copy(effectKey = effect.key)
    }
    var hasCustomBg by remember { mutableStateOf(ScreenOffThumbnails.hasCustomPreview(context)) }
    var clearingCustomBg by remember { mutableStateOf(false) }
    var sceneBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var bgEpoch by remember { mutableIntStateOf(0) }
    var playEpoch by remember { mutableIntStateOf(0) }
    var tapOriginNorm by remember { mutableStateOf<Pair<Float, Float>?>(null) }

    fun applyEffectNow() {
        val latest = ScreenOffPrefs.load(context)
        ScreenOffPrefs.saveAndSync(
            context,
            latest.copy(
                enabled = true,
                effectKey = effect.key,
                randomEffect = config.randomEffect,
                randomPool = config.randomPool,
                haptic = config.haptic,
                zone = config.zone,
                durationMs = config.durationMs,
                particleScale = config.particleScale,
                intensity = config.intensity,
            ),
        )
        AppToast.show(context, "已应用「${effect.label}」熄屏特效")
        onApplied()
    }

    LaunchedEffect(bgEpoch) {
        sceneBitmap = withContext(Dispatchers.IO) {
            ScreenOffThumbnails.getPreviewSceneBitmap(context)
        }
    }

    val imagePicker = rememberLauncherForActivityResult(ImagePick.One()) { result ->
        val uri = ImagePick.consume(context, result).firstOrNull() ?: return@rememberLauncherForActivityResult
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                ScreenOffThumbnails.saveCustomPreviewBitmap(context, uri)
            }
            if (saved != null) {
                hasCustomBg = true
                tapOriginNorm = null
                bgEpoch++
                playEpoch++
                AppToast.show(context, "已更换预览底图")
            } else {
                AppToast.show(context, "无法读取所选图片")
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        sceneBitmap?.let { bmp ->
            ScreenOffCanvasPreview(
                effect = effect,
                config = config,
                bitmap = bmp,
                playEpoch = playEpoch,
                tapOriginNorm = tapOriginNorm,
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(config.zone) {
                        detectTapGestures { offset ->
                            haptic()
                            tapOriginNorm = if (
                                config.zone == ScreenOffZone.FOLLOW_TAP.index &&
                                size.width > 0 &&
                                size.height > 0
                            ) {
                                (offset.x / size.width.toFloat()) to (offset.y / size.height.toFloat())
                            } else {
                                null
                            }
                            playEpoch++
                        }
                    },
            )
        }

        // 顶部透明工具条
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.42f))
                    .clickable {
                        haptic()
                        onBack()
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = ChevronBackwardIcon,
                    contentDescription = "返回",
                    tint = Color.White,
                    modifier = Modifier.graphicsLayer { translationX = -1.dp.toPx() },
                )
            }

            Spacer(Modifier.width(12.dp))

            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color.Black.copy(alpha = 0.42f))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text(
                    text = "${effect.label} · ${config.durationMs} ms",
                    style = MiuixTheme.textStyles.body2,
                    color = Color.White,
                )
            }

            Spacer(Modifier.weight(1f))

            if (hasCustomBg) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(Color.Black.copy(alpha = 0.42f))
                        .clickable(enabled = !clearingCustomBg) {
                            haptic()
                            clearingCustomBg = true
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    ScreenOffThumbnails.clearCustomPreviewBitmap(context)
                                }
                                clearingCustomBg = false
                                hasCustomBg = false
                                tapOriginNorm = null
                                bgEpoch++
                                playEpoch++
                                AppToast.show(context, "已恢复默认底图")
                            }
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = "恢复",
                        style = MiuixTheme.textStyles.body2,
                        color = Color.White,
                    )
                }
                Spacer(Modifier.width(8.dp))
            }

            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color.Black.copy(alpha = 0.42f))
                    .clickable {
                        haptic()
                        imagePicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                        )
                    }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text(
                    text = "换底图",
                    style = MiuixTheme.textStyles.body2,
                    color = Color.White,
                )
            }
        }

        // 底部简洁操作胶囊
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = {
                    haptic()
                    tapOriginNorm = null
                    playEpoch++
                },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(
                    color = Color.White.copy(alpha = 0.16f),
                ),
            ) {
                Text(text = "重播", color = Color.White)
            }

            Button(
                onClick = {
                    haptic()
                    val compatOn = ScreenOffPrefs.load(context).compatDynamicWallpaper
                    if (!compatOn && detectScreenOffConflict(context) != null) {
                        AppToast.show(context, SCREEN_OFF_CONFLICT_TOAST, long = true)
                    } else {
                        applyEffectNow()
                    }
                },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColorsPrimary(),
            ) {
                Text(text = "应用")
            }
        }
    }
}

@Composable
private fun ScreenOffCanvasPreview(
    effect: ScreenOffEffect,
    config: ScreenOffConfig,
    bitmap: Bitmap,
    playEpoch: Int,
    tapOriginNorm: Pair<Float, Float>?,
    modifier: Modifier = Modifier,
) {
    val viewRef = remember { mutableStateOf<PreviewCanvasView?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            viewRef.value?.stop()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            PreviewCanvasView(ctx).also { v ->
                viewRef.value = v
                v.play(effect, config, bitmap, tapOriginNorm)
            }
        },
        update = { view ->
            view.playIfNeeded(effect, config, bitmap, playEpoch, tapOriginNorm)
        },
    )
}

private class PreviewCanvasView(context: Context) : View(context) {
    private var renderer: ScreenOffRenderer? = null
    private var bitmap: Bitmap? = null
    private var progress: Float = 0f
    private var prepared = false
    private var animator: ValueAnimator? = null
    private var lastEpoch = -1
    private var lastBitmap: Bitmap? = null

    fun playIfNeeded(
        effect: ScreenOffEffect,
        config: ScreenOffConfig,
        bmp: Bitmap,
        epoch: Int,
        tapOriginNorm: Pair<Float, Float>?,
    ) {
        if (epoch != lastEpoch || bmp !== lastBitmap) {
            lastEpoch = epoch
            lastBitmap = bmp
            play(effect, config, bmp, tapOriginNorm)
        }
    }

    fun play(
        effect: ScreenOffEffect,
        config: ScreenOffConfig,
        bmp: Bitmap,
        tapOriginNorm: Pair<Float, Float>? = null,
    ) {
        stop()
        bitmap = bmp
        renderer = ScreenOffRenderer(
            effect = effect,
            config = config,
            seed = System.nanoTime(),
            customOriginNormX = tapOriginNorm?.first,
            customOriginNormY = tapOriginNorm?.second,
        )
        prepared = false
        progress = 0f
        if (width > 0 && height > 0) {
            renderer?.prepare(width, height, bmp)
            prepared = true
        }
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = config.durationMs.toLong()
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                progress = va.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun stop() {
        animator?.cancel()
        animator = null
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            renderer?.prepare(w, h, bitmap)
            prepared = true
        }
    }

    override fun onDraw(canvas: Canvas) {
        val r = renderer
        if (r == null) {
            canvas.drawColor(AndroidColor.BLACK)
            return
        }
        if (!prepared && width > 0 && height > 0) {
            r.prepare(width, height, bitmap)
            prepared = true
        }
        r.draw(canvas, progress)
    }
}
