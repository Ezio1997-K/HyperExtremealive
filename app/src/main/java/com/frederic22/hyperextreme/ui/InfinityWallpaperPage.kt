package com.frederic22.hyperextreme.ui

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.widget.Toast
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.frederic22.hyperextreme.data.AodState
import com.frederic22.hyperextreme.data.InfinityControl
import com.frederic22.hyperextreme.data.InfinityFlag
import com.frederic22.hyperextreme.data.InfinityStyleSpec
import com.frederic22.hyperextreme.data.MaskPrefs
import com.frederic22.hyperextreme.data.WallpaperProc
import com.frederic22.hyperextreme.data.WallpaperVersion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 二级页「Infinity壁纸」：
 *
 * * 顶部 [CoverCarousel] 展示三大系列卡（经典星云 / N8 光影 / 几何多面体），每张卡记忆并展示当前选中样式；
 * * 中部主按钮直接对当前聚焦系列的选中样式执行「应用 / 取消应用」；
 * * 下方一张 Miuix [Card] 提供 Infinity 专属「自定义息屏亮度」开关与曝光倍率滑块（`0.25× ~ 5.00×`）；
 * * 点击居中系列卡打开三级玻璃浮页 [InfinityDetailSheet]，选择系列内配色 / 几何两档及渲染选项。
 */
@Composable
internal fun InfinityWallpaperDetail(state: MaskUiState) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptic = rememberClickHaptic()
    val prefs = remember { MaskPrefs(ctx) }

    val families = remember { InfinityStyleSpec.families }
    val allEntries = remember { InfinityStyleSpec.entries }
    var covers by remember { mutableStateOf<Map<Int, File?>>(emptyMap()) }
    var loaded by remember { mutableStateOf(false) }

    var activeVariant by remember { mutableIntStateOf(prefs.infinityActiveVariant) }
    var darkMode by remember { mutableStateOf(prefs.infinityDark) }
    var gestureEnabled by remember { mutableStateOf(prefs.infinityGesture) }
    var gyroEnabled by remember { mutableStateOf(prefs.infinityGyro) }
    var aodBrightnessOn by remember { mutableStateOf(prefs.infinityAodBrightnessOn) }
    var aodBrightness by remember { mutableFloatStateOf(prefs.infinityAodBrightness) }

    var selectedByFamily by remember {
        mutableStateOf(
            families.associateWith { fam ->
                val activeFam = InfinityStyleSpec.familyOf(prefs.infinityActiveVariant)
                if (activeFam == fam) {
                    prefs.infinityActiveVariant
                } else {
                    prefs.infinitySelectedVariant(fam)
                }
            },
        )
    }

    val initialIdx = remember {
        val activeFam = InfinityStyleSpec.familyOf(prefs.infinityActiveVariant)
        families.indexOf(activeFam).coerceAtLeast(0)
    }
    var focused by rememberSaveable { mutableIntStateOf(initialIdx) }

    // 三级详情浮页（常驻组合树以保留 Miuix 玻璃退出动画）
    var sheetOpen by remember { mutableStateOf(false) }
    var viewingFamily by remember { mutableStateOf<InfinityStyleSpec.Family?>(null) }

    var showConflict by remember { mutableStateOf(false) }
    var conflictOther by remember { mutableStateOf<RunningWallpaper?>(null) }
    var showAodWarn by remember { mutableStateOf(false) }

    // 外部关闭回灌（AOD 关闭 / 壁纸进程重启 / 换壁纸指纹变化自动关闭）
    val uiHandler = remember { Handler(Looper.getMainLooper()) }
    DisposableEffect(Unit) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == MaskPrefs.KEY_INFINITY_ACTIVE) {
                val next = prefs.infinityActiveVariant
                uiHandler.post { if (activeVariant != next) activeVariant = next }
            }
        }
        prefs.registerListener(listener)
        onDispose { prefs.unregisterListener(listener) }
    }

    LaunchedEffect(Unit) {
        covers = withContext(Dispatchers.IO) {
            allEntries.associate { it.variant to InfinityStyleSpec.coverFile(ctx, it.variant) }
        }
        loaded = true
    }

    fun entryForFamily(fam: InfinityStyleSpec.Family): InfinityStyleSpec.Entry {
        val v = selectedByFamily[fam] ?: fam.defaultVariant
        return InfinityStyleSpec.entryOf(v) ?: InfinityStyleSpec.entryOf(fam.defaultVariant)!!
    }

    val focusedFamily = families.getOrNull(focused) ?: families.first()
    val selected = entryForFamily(focusedFamily)
    val activeFamily = InfinityStyleSpec.familyOf(activeVariant)

    fun effectiveAodBright(): Float = if (aodBrightnessOn) aodBrightness else 0f

    fun pushLiveOptions() {
        val expected = activeVariant
        if (expected > 0) {
            InfinityFlag.pushOptionsIfActive(
                ctx = ctx,
                expectedVariant = expected,
                dark = darkMode,
                gesture = gestureEnabled,
                gyro = gyroEnabled,
                aodBrightness = effectiveAodBright(),
            )
        }
    }

    fun selectVariant(variant: Int) {
        val entry = InfinityStyleSpec.entryOf(variant) ?: return
        prefs.setInfinitySelectedVariant(entry.family, entry.variant)
        selectedByFamily = selectedByFamily + (entry.family to entry.variant)
    }

    fun applyNow(entry: InfinityStyleSpec.Entry) {
        haptic()
        selectVariant(entry.variant)
        prefs.setInfinityActiveVariant(entry.variant)
        activeVariant = entry.variant
        InfinityFlag.push(
            active = true,
            variant = entry.variant,
            dark = darkMode,
            gesture = gestureEnabled,
            gyro = gyroEnabled,
            aodBrightness = effectiveAodBright(),
        )
        InfinityControl.syncLauncherScroll(ctx, enable = gestureEnabled)
        val app = ctx.applicationContext ?: ctx
        Thread {
            runCatching {
                val version = WallpaperVersion.compute(app)
                if (version.usable) prefs.setInfinityWallpaperFp(version.value)
            }
        }.apply { isDaemon = true }.start()
        Toast.makeText(ctx, "${entry.title} 已生效", Toast.LENGTH_LONG).show()
    }

    fun apply(entry: InfinityStyleSpec.Entry) {
        if (!state.requireActivated()) return
        if (!AodState.enabled(ctx)) {
            showAodWarn = true
            return
        }
        val other = WallpaperConflict.running(ctx, state, WallpaperChain.INFINITY)
        if (other != null) {
            conflictOther = other
            showConflict = true
            return
        }
        WallpaperProc.applyWhenReady(ctx) { applyNow(entry) }
    }

    fun clearActive() {
        if (activeVariant <= 0) return
        haptic()
        InfinityControl.disable(ctx, "Infinity壁纸已关闭")
        activeVariant = 0
    }

    fun openDetail(fam: InfinityStyleSpec.Family) {
        viewingFamily = fam
        sheetOpen = true
    }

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
                items = families.map { fam ->
                    val entry = entryForFamily(fam)
                    CoverItem(
                        id = fam.id,
                        cover = covers[entry.variant],
                        badge = InfinityStyleSpec.cardBadge(entry),
                    )
                },
                initialPage = initialIdx,
                activeId = activeFamily?.id.orEmpty(),
                deletingId = null,
                shiftDir = 0f,
                shiftFromPage = -1,
                shiftToken = 0,
                screen = screen,
                onFocus = { focused = it.coerceIn(0, families.lastIndex) },
                onNew = {},
                onClick = { item ->
                    families.firstOrNull { it.id == item.id }?.let { openDetail(it) }
                },
                onDelete = {},
                onDeleteSettled = {},
                allowDelete = false,
                showNewCard = false,
            )
        } else {
            Spacer(Modifier.height(carouselHeight))
        }

        Spacer(Modifier.height(BLOCK_GAP - pagerPadding))

        // 主按钮：应用 ⇄ 取消应用（点卡片可进入三级详情浮页切换配色/两档与渲染选项）
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            val isActive = selected.variant == activeVariant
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
                    if (isActive) clearActive() else apply(selected)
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

        // ── Infinity 专属息屏亮度控制卡（100% 复用上游 Miuix Card / SwitchRow / ParallaxSliderRow）──
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp),
            insideMargin = PaddingValues(0.dp),
        ) {
            Column {
                SwitchRow(
                    title = "自定义息屏亮度",
                    summary = if (aodBrightnessOn) {
                        "仅 Infinity 息屏态生效，亮屏首帧自动还原"
                    } else {
                        "跟随系统原生息屏亮度，零额外开销"
                    },
                    checked = aodBrightnessOn,
                    onCheckedChange = { on ->
                        aodBrightnessOn = on
                        prefs.setInfinityAodBrightnessOn(on)
                        pushLiveOptions()
                    },
                )
                ParallaxSliderRow(
                    title = "息屏曝光倍率",
                    text = if (aodBrightnessOn) formatExposure(aodBrightness) else "跟随系统",
                    value = aodBrightness,
                    range = MaskPrefs.INFINITY_AOD_BRIGHTNESS_MIN..MaskPrefs.INFINITY_AOD_BRIGHTNESS_MAX,
                    steps = 18,
                    enabled = aodBrightnessOn,
                    onValueChange = { raw ->
                        val snapped = (raw * 4f).roundToInt().coerceIn(1, 20) / 4f
                        aodBrightness = snapped
                    },
                    onFinished = {
                        prefs.setInfinityAodBrightness(aodBrightness)
                        pushLiveOptions()
                    },
                )
            }
        }
    }

    // 三级详情浮页（常驻组合树、用 show 控制）
    val detailFamily = viewingFamily
    val detailEntry = detailFamily?.let { entryForFamily(it) }
    InfinityDetailSheet(
        show = sheetOpen,
        family = detailFamily,
        entry = detailEntry,
        coverFile = detailEntry?.let { covers[it.variant] },
        isActive = detailEntry != null && detailEntry.variant == activeVariant,
        darkMode = darkMode,
        gestureEnabled = gestureEnabled,
        gyroEnabled = gyroEnabled,
        onSelectVariant = { variant ->
            selectVariant(variant)
        },
        onDarkChange = { on ->
            darkMode = on
            prefs.setInfinityDark(on)
            pushLiveOptions()
        },
        onGestureChange = { on ->
            gestureEnabled = on
            prefs.setInfinityGesture(on)
            pushLiveOptions()
            if (activeVariant > 0) {
                InfinityControl.syncLauncherScroll(ctx, enable = on)
            }
        },
        onGyroChange = { on ->
            gyroEnabled = on
            prefs.setInfinityGyro(on)
            pushLiveOptions()
        },
        onToggleApply = {
            val target = detailEntry ?: return@InfinityDetailSheet
            if (target.variant == activeVariant) {
                clearActive()
            } else {
                apply(target)
            }
        },
        onDismiss = {
            sheetOpen = false
        },
    )

    FeatureConflictDialog(
        show = showConflict,
        summary = conflictOther?.let { WallpaperConflict.summary(it, WallpaperChain.INFINITY) } ?: "",
        onDismissRequest = {
            showConflict = false
            conflictOther = null
        },
        onConfirmClose = {
            val other = conflictOther
            showConflict = false
            conflictOther = null
            if (other != null) scope.launch { WallpaperConflict.disable(ctx, state, other) }
        },
    )

    AodRequiredDialog(
        show = showAodWarn,
        onDismissRequest = { showAodWarn = false },
        onJump = {
            showAodWarn = false
            if (!AodState.openSettings(ctx)) {
                Toast.makeText(ctx, "无法打开系统息屏设置，请手动前往", Toast.LENGTH_LONG).show()
            }
        },
    )
}

private fun formatExposure(value: Float): String = String.format(Locale.US, "%.2f×", value)
