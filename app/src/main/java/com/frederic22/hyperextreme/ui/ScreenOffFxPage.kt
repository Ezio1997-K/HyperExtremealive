package com.frederic22.hyperextreme.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.frederic22.hyperextreme.data.AliveControl
import com.frederic22.hyperextreme.data.AliveDynamicControl
import com.frederic22.hyperextreme.data.InfinityControl
import com.frederic22.hyperextreme.data.MaskPrefs
import com.frederic22.hyperextreme.screenoff.ScreenOffCategory
import com.frederic22.hyperextreme.screenoff.ScreenOffConfig
import com.frederic22.hyperextreme.screenoff.ScreenOffEffect
import com.frederic22.hyperextreme.screenoff.ScreenOffPrefs
import com.frederic22.hyperextreme.screenoff.ScreenOffThumbnails
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File

/**
 * 二级页「熄屏特效」—— 对齐 [AliveDynamicWallpaperDetail] 极简主览层级：
 * 1. 大号标题（由 `DetailTabHost` 承载）+ 复用 [CoverCarousel] 横向轮播全部 17 款特效；
 * 2. 居中「应用 ⇄ 取消应用」主按钮（显式应用制，默认未应用）；
 * 3. 下方单张极简设置卡（仅保留「省电模式下停用」及独立互斥说明）；
 * 4. 点击卡片弹出三级玻璃浮页 [ScreenOffDetailSheet] 调节全部参数与进入全屏预览。
 */
internal const val SCREEN_OFF_CONFLICT_TOAST = "当前壁纸自带完整熄屏动效，不支持叠加熄屏特效"

internal fun detectScreenOffConflict(ctx: Context): RunningWallpaper? {
    val prefs = MaskPrefs(ctx)
    return when {
        prefs.aliveActiveId.isNotEmpty() -> RunningWallpaper(WallpaperChain.ALIVE, WallpaperMode.HOOK)
        prefs.adynActiveVariant > 0 -> RunningWallpaper(WallpaperChain.ALIVE_DYNAMIC, WallpaperMode.HOOK)
        prefs.infinityActiveVariant > 0 -> RunningWallpaper(WallpaperChain.INFINITY, WallpaperMode.HOOK)
        else -> null
    }
}

@Composable
internal fun ScreenOffFxDetail() {
    val ctx = LocalContext.current
    val haptic = rememberClickHaptic()
    val effects = remember { ScreenOffEffect.entries }

    var config by remember { mutableStateOf(ScreenOffPrefs.load(ctx)) }
    var covers by remember { mutableStateOf<Map<String, File>>(emptyMap()) }
    var loaded by remember { mutableStateOf(false) }
    var bgRevision by remember { mutableIntStateOf(0) }
    var sheetCommitToken by remember { mutableIntStateOf(0) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                config = ScreenOffPrefs.load(ctx)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 监听 screen_off_fx SharedPreferences 变更：后台互斥关闭时 UI 即时刷新（对齐 Alive / Infinity）
    DisposableEffect(ctx) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            config = ScreenOffPrefs.load(ctx)
        }
        val sp = ScreenOffPrefs.registerOnChangeListener(ctx, listener)
        onDispose { sp.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    val initialIdx = remember(effects) {
        val current = ScreenOffPrefs.load(ctx).effectKey
        effects.indexOfFirst { it.key == current }.coerceAtLeast(0)
    }
    var focused by rememberSaveable { mutableIntStateOf(initialIdx) }
    var scrollToPage by remember { mutableIntStateOf(initialIdx) }
    var scrollToToken by remember { mutableIntStateOf(0) }
    var sheetOpen by remember { mutableStateOf(false) }
    var sheetEffect by remember { mutableStateOf(effects.getOrElse(initialIdx) { ScreenOffEffect.CRT }) }

    LaunchedEffect(bgRevision) {
        val map = withContext(Dispatchers.IO) {
            effects.associate { fx -> fx.key to ScreenOffThumbnails.getOrWriteThumbFile(ctx, fx) }
        }
        covers = map
        loaded = true
    }

    val previewLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        bgRevision++
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            config = ScreenOffPrefs.load(ctx)
            sheetCommitToken++
        }
    }

    fun updateConfig(transform: (ScreenOffConfig) -> ScreenOffConfig) {
        config = ScreenOffPrefs.saveAndSync(ctx, transform(config))
    }

    fun syncCarouselTo(effect: ScreenOffEffect) {
        sheetEffect = effect
        val idx = effects.indexOf(effect)
        if (idx >= 0) {
            focused = idx
            scrollToPage = idx
            scrollToToken++
        }
    }

    fun applyEffectNow(effect: ScreenOffEffect, draft: ScreenOffConfig? = null) {
        val wasSameActive = config.enabled &&
            draft != null &&
            (config.randomEffect && draft.randomEffect || !config.randomEffect && !draft.randomEffect && effect.key == config.effectKey)
        updateConfig { current ->
            if (draft != null) {
                current.copy(
                    enabled = true,
                    effectKey = effect.key,
                    randomEffect = draft.randomEffect,
                    randomPool = draft.randomPool,
                    haptic = draft.haptic,
                    zone = draft.zone,
                    durationMs = draft.durationMs,
                    particleScale = draft.particleScale,
                    intensity = draft.intensity,
                )
            } else {
                current.copy(enabled = true, effectKey = effect.key)
            }
        }
        syncCarouselTo(effect)
        sheetCommitToken++
        AppToast.show(
            ctx,
            if (wasSameActive) "参数已更新并生效" else "「${effect.label}」熄屏特效已应用",
        )
    }

    fun applyEffect(effect: ScreenOffEffect, draft: ScreenOffConfig? = null) {
        haptic()
        val compatOn = (draft ?: config).compatDynamicWallpaper
        if (!compatOn && detectScreenOffConflict(ctx) != null) {
            AppToast.show(ctx, SCREEN_OFF_CONFLICT_TOAST, long = true)
            return
        }
        applyEffectNow(effect, draft)
    }

    fun cancelApply() {
        haptic()
        updateConfig { it.copy(enabled = false) }
        sheetCommitToken++
        AppToast.show(ctx, "熄屏特效已取消应用")
    }

    fun openFullPreview(effect: ScreenOffEffect, draft: ScreenOffConfig? = null) {
        haptic()
        previewLauncher.launch(ScreenOffPreviewActivity.intent(ctx, effect.key, draft?.encode()))
    }

    val selected = effects.getOrElse(focused.coerceIn(0, effects.lastIndex)) { ScreenOffEffect.CRT }
    val screen = rememberScreenSizePx()
    val density = LocalDensity.current
    val cardWidthDp: Dp = with(density) { (screen.width * CARD_WIDTH_RATIO).toDp() }
    val buttonWidth: Dp = cardWidthDp * 5f / 6f
    val pagerPadding = pagerVPadding(cardWidthDp)
    val carouselHeight: Dp = with(density) {
        (screen.width * CARD_WIDTH_RATIO * screen.height / screen.width).toDp()
    } + pagerPadding * 2

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberPageScroll())
            .padding(top = LocalTopBarHeight.current, bottom = 32.dp),
    ) {
        Spacer(Modifier.height(BLOCK_GAP))

        if (loaded) {
            CoverCarousel(
                items = effects.map { fx ->
                    val catTag = if (fx.category == ScreenOffCategory.CLASSIC) "经典" else "实验"
                    CoverItem(
                        id = fx.key,
                        cover = covers[fx.key],
                        badge = "${fx.label} · $catTag",
                    )
                },
                initialPage = initialIdx,
                activeId = if (config.enabled) config.effectKey else "",
                deletingId = null,
                shiftDir = 0f,
                shiftFromPage = -1,
                shiftToken = 0,
                screen = screen,
                onFocus = { focused = it.coerceIn(0, effects.lastIndex) },
                onNew = {},
                onClick = { item ->
                    val target = ScreenOffEffect.fromKey(item.id)
                    sheetEffect = target
                    sheetOpen = true
                },
                onDelete = {},
                onDeleteSettled = {},
                allowDelete = false,
                showNewCard = false,
                scrollToPage = scrollToPage,
                scrollToToken = scrollToToken,
            )
        } else {
            Spacer(Modifier.height(carouselHeight))
        }

        Spacer(Modifier.height(BLOCK_GAP - pagerPadding))

        // 主按钮：应用 ⇄ 取消应用（对齐 AliveDynamicWallpaperPage）
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            val isActive = config.enabled && (selected.key == config.effectKey || config.randomEffect)
            val label = if (isActive) "取消应用" else "应用"
            val bg by animateColorAsState(
                targetValue = if (isActive) {
                    MiuixTheme.colorScheme.surfaceContainerHigh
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
                onClick = {
                    if (isActive) cancelApply() else applyEffect(selected)
                },
                modifier = Modifier.width(buttonWidth),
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

        Spacer(Modifier.height(BLOCK_GAP))

        // 极简设置卡：兼容动态壁纸 + 显示熄屏时钟 + 省电模式停用
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp),
            insideMargin = PaddingValues(0.dp),
        ) {
            SwitchRow(
                title = "兼容动态壁纸",
                summary = if (config.compatDynamicWallpaper) {
                    "将接管动态壁纸的熄屏动画，并在熄屏后直接淡入动态壁纸息屏态"
                } else {
                    "默认关闭；开启后可与 Alive / Infinity 共存并接管其熄屏动画"
                },
                checked = config.compatDynamicWallpaper,
                onCheckedChange = { on ->
                    if (on) {
                        updateConfig { it.withCompatDynamicWallpaper(true) }
                        AppToast.show(
                            ctx,
                            "将接管动态壁纸的熄屏动画，并在熄屏后直接淡入动态壁纸息屏态",
                            long = true,
                        )
                    } else {
                        val conflictNow = config.enabled && detectScreenOffConflict(ctx) != null
                        updateConfig { cur ->
                            val next = cur.withCompatDynamicWallpaper(false)
                            if (conflictNow) next.copy(enabled = false) else next
                        }
                        if (conflictNow) {
                            sheetCommitToken++
                            AppToast.show(ctx, "已关闭兼容模式，因动态壁纸互斥已取消熄屏特效", long = true)
                        }
                    }
                },
            )
            SwitchRow(
                title = "显示熄屏时钟",
                summary = "动画播完后保留纯黑底息屏时钟，关闭则直接进入纯黑屏",
                checked = config.showAodClock,
                onCheckedChange = { on -> updateConfig { it.copy(showAodClock = on) } },
            )
            SwitchRow(
                title = "省电模式下停用",
                summary = if (config.compatDynamicWallpaper) {
                    "系统开启省电模式时自动回退原生熄屏"
                } else {
                    "独立熄屏效果，仅兼容无完整息屏动画的壁纸，与 Alive / Infinity 互斥"
                },
                checked = config.respectLpm,
                onCheckedChange = { on -> updateConfig { it.copy(respectLpm = on) } },
            )
        }
    }

    // 三级玻璃浮页（常驻组合树、用 show 控制）
    ScreenOffDetailSheet(
        show = sheetOpen,
        effect = sheetEffect,
        config = config,
        bgRevision = bgRevision,
        commitToken = sheetCommitToken,
        onFullPreview = { fx, draft -> openFullPreview(fx, draft) },
        onApplyDraft = { fx, draft -> applyEffect(fx, draft) },
        onCancelApply = { cancelApply() },
        onDismiss = { sheetOpen = false },
    )
}
