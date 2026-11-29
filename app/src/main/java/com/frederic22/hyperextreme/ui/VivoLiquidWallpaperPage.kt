package com.frederic22.hyperextreme.ui

import android.util.Log
import android.widget.Toast
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.frederic22.hyperextreme.data.MaskPrefs
import com.frederic22.hyperextreme.vivo.VivoEngineRuntime
import com.frederic22.hyperextreme.vivo.VivoFlashSpec
import com.frederic22.hyperextreme.vivo.VivoLiquidPreset
import com.frederic22.hyperextreme.vivo.VivoPresetStore
import com.frederic22.hyperextreme.vivo.VivoWallpaperApply
import com.frederic22.hyperextreme.vivo.VivoWallpaperService
import com.frederic22.hyperextreme.wallpaper.SpatialServiceMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentColors
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.LocalDismissState
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

private val vivoLiquidApplyScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
private val vivoLiquidStateSyncTick = MutableStateFlow(0)

/**
 * 二级页「液态壁纸」（Stage 2B，严格对齐上游 [AliveWallpaperDetail] 与 [VivoFlashWallpaperDetail] 预设卡片流交互）。
 */
@Composable
internal fun VivoLiquidWallpaperDetail(state: MaskUiState) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptic = rememberClickHaptic()
    val prefs = remember { MaskPrefs(ctx) }

    var items by remember { mutableStateOf<List<VivoLiquidPreset>>(emptyList()) }
    var covers by remember { mutableStateOf<Map<String, File?>>(emptyMap()) }
    var reload by remember { mutableIntStateOf(0) }
    var loaded by remember { mutableStateOf(false) }
    var located by rememberSaveable { mutableStateOf(false) }
    var focused by rememberSaveable { mutableIntStateOf(0) }
    var keepOrderOnReload by rememberSaveable { mutableStateOf(false) }

    var serviceRunning by remember { mutableStateOf(false) }
    var activeId by remember { mutableStateOf("") }

    var pendingDelete by remember { mutableStateOf<VivoLiquidPreset?>(null) }
    var deletingId by remember { mutableStateOf<String?>(null) }
    var shiftDir by remember { mutableFloatStateOf(0f) }
    var shiftFromPage by remember { mutableIntStateOf(-1) }
    var shiftToken by remember { mutableIntStateOf(0) }
    var clearSeq by remember { mutableIntStateOf(0) }
    var showClearAll by remember { mutableStateOf(false) }

    var showConflict by remember { mutableStateOf(false) }
    var conflictOther by remember { mutableStateOf<RunningWallpaper?>(null) }
    var busy by remember { mutableStateOf(false) }

    var sheetOpen by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<VivoLiquidPreset?>(null) }
    var creating by remember { mutableStateOf(false) }

    var aodBrightnessOn by remember { mutableStateOf(prefs.vivoLiquidAodBrightnessOn) }
    var aodBrightness by remember { mutableFloatStateOf(prefs.vivoLiquidAodBrightness) }

    fun effectiveAodBrightness(): Float = if (aodBrightnessOn) aodBrightness else 0f

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            VivoEngineRuntime.prepare(ctx)
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch {
                    val running = withContext(Dispatchers.IO) {
                        SpatialServiceMode.isRunning(ctx, VivoWallpaperService::class.java) &&
                            VivoPresetStore.isLiquidTarget(ctx)
                    }
                    val targetId = if (running) {
                        withContext(Dispatchers.IO) { VivoPresetStore.readServiceTarget(ctx)?.presetId.orEmpty() }
                    } else {
                        ""
                    }
                    serviceRunning = running
                    activeId = targetId
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(reload) {
        val order = if (keepOrderOnReload) {
            keepOrderOnReload = false
            items.map { it.id }
        } else {
            prefs.vivoLiquidPresetOrder
        }
        val (list, coverMap, running, targetId) = withContext(Dispatchers.IO) {
            val l = VivoPresetStore.listLiquid(ctx, order)
            val cMap = l.associate { it.id to VivoPresetStore.liquidCoverFileOf(ctx, it) }
            val run = SpatialServiceMode.isRunning(ctx, VivoWallpaperService::class.java) &&
                VivoPresetStore.isLiquidTarget(ctx)
            val tid = if (run) VivoPresetStore.readServiceTarget(ctx)?.presetId.orEmpty() else ""
            LiquidQuad(l, cMap, run, tid)
        }
        items = list
        covers = coverMap
        serviceRunning = running
        activeId = if (running && list.any { it.id == targetId }) targetId else ""
        if (!located) {
            located = true
            focused = if (list.isEmpty()) 0 else 1
        }
        loaded = true
    }

    LaunchedEffect(items.size) {
        if (focused > items.size) focused = items.size
    }

    LaunchedEffect(items, deletingId) {
        if (deletingId != null && items.none { it.id == deletingId }) deletingId = null
    }

    val selected = items.getOrNull(focused - 1)

    fun openSheet(preset: VivoLiquidPreset?) {
        haptic()
        if (preset == null) {
            editing = VivoPresetStore.createDraftLiquidPreset()
            creating = true
        } else {
            editing = preset
            creating = false
        }
        sheetOpen = true
    }

    LaunchedEffect(Unit) {
        var first = true
        vivoLiquidStateSyncTick.collect {
            if (first) {
                first = false
            } else {
                reload++
            }
        }
    }

    fun applyPreset(preset: VivoLiquidPreset) {
        val other = WallpaperConflict.running(ctx, state, WallpaperChain.VIVO_LIQUID)
        if (other != null) {
            conflictOther = other
            showConflict = true
            return
        }
        haptic()
        busy = true
        val appCtx = ctx.applicationContext
        val appPrefs = MaskPrefs(appCtx)
        val aodBright = effectiveAodBrightness()
        vivoLiquidApplyScope.launch {
            try {
                Log.i("VivoLiquidPage", "applyPreset: id=${preset.id}, style=${preset.style}, area=${preset.area}")
                val outcome = withContext(Dispatchers.IO) {
                    VivoWallpaperApply.applyLiquid(appCtx, preset, aodBright)
                }
                when (outcome) {
                    VivoWallpaperApply.Outcome.HotReloaded -> {
                        appPrefs.setVivoLiquidPresetOrder(
                            listOf(preset.id) + appPrefs.vivoLiquidPresetOrder.filterNot { it == preset.id },
                        )
                        serviceRunning = true
                        activeId = preset.id
                        Toast.makeText(appCtx, "液态壁纸已切换为「${preset.badge}」", Toast.LENGTH_SHORT).show()
                    }
                    VivoWallpaperApply.Outcome.AppliedDirect -> {
                        appPrefs.setVivoLiquidPresetOrder(
                            listOf(preset.id) + appPrefs.vivoLiquidPresetOrder.filterNot { it == preset.id },
                        )
                        serviceRunning = true
                        activeId = preset.id
                        Toast.makeText(appCtx, "液态壁纸已应用（${preset.badge}）", Toast.LENGTH_SHORT).show()
                    }
                    is VivoWallpaperApply.Outcome.OpenedPicker -> {
                        appPrefs.setVivoLiquidPresetOrder(
                            listOf(preset.id) + appPrefs.vivoLiquidPresetOrder.filterNot { it == preset.id },
                        )
                        Toast.makeText(appCtx, "请在系统预览页点击应用完成设置", Toast.LENGTH_LONG).show()
                    }
                    is VivoWallpaperApply.Outcome.OpenedChooser -> {
                        appPrefs.setVivoLiquidPresetOrder(
                            listOf(preset.id) + appPrefs.vivoLiquidPresetOrder.filterNot { it == preset.id },
                        )
                        val tip = if (outcome.fallbackReason.isNullOrBlank()) {
                            "请在动态壁纸列表中选择「HyperExtreme」完成应用"
                        } else {
                            "已打开系统动态壁纸列表，请选择「HyperExtreme」（${outcome.fallbackReason}）"
                        }
                        Toast.makeText(appCtx, tip, Toast.LENGTH_LONG).show()
                    }
                    is VivoWallpaperApply.Outcome.Failed -> {
                        Log.e("VivoLiquidPage", "applyPreset failed: ${outcome.reason}")
                        Toast.makeText(appCtx, "应用失败：${outcome.reason}", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                Log.e("VivoLiquidPage", "applyPreset unexpected error: $msg", t)
                Toast.makeText(appCtx, "应用异常：$msg", Toast.LENGTH_LONG).show()
            } finally {
                busy = false
                vivoLiquidStateSyncTick.value = vivoLiquidStateSyncTick.value + 1
            }
        }
    }

    fun clearActive() {
        if (!serviceRunning && activeId.isEmpty()) return
        haptic()
        busy = true
        val appCtx = ctx.applicationContext
        vivoLiquidApplyScope.launch {
            try {
                val cleared = withContext(Dispatchers.IO) {
                    VivoWallpaperApply.disableSideSpecific(appCtx)
                }
                val stillRunning = !cleared
                serviceRunning = stillRunning
                activeId = if (stillRunning) activeId else ""
                if (stillRunning) {
                    Log.e("VivoLiquidPage", "clearActive: VivoWallpaperService still running after clear()")
                    Toast.makeText(appCtx, "关闭液态壁纸未生效，请在系统壁纸中切换其他壁纸", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(appCtx, "液态壁纸已关闭", Toast.LENGTH_SHORT).show()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                Log.e("VivoLiquidPage", "clearActive error: $msg", t)
                Toast.makeText(appCtx, "关闭失败：$msg", Toast.LENGTH_LONG).show()
            } finally {
                busy = false
                vivoLiquidStateSyncTick.value = vivoLiquidStateSyncTick.value + 1
            }
        }
    }

    fun deleteItem(item: VivoLiquidPreset) {
        pendingDelete = null
        if (deletingId != null) return
        deletingId = item.id
    }

    fun commitDelete() {
        val id = deletingId ?: return
        val idx = items.indexOfFirst { it.id == id }
        if (idx < 0) return
        val page = idx + 1
        val lastPage = items.size
        shiftDir = if (page < lastPage) 1f else -1f
        shiftFromPage = page
        shiftToken++
        items = items.filterNot { it.id == id }
        prefs.setVivoLiquidPresetOrder(prefs.vivoLiquidPresetOrder.filterNot { it == id })
        deletingId = null
        scope.launch {
            withContext(Dispatchers.IO) { VivoPresetStore.deleteLiquidPreset(ctx, id) }
        }
    }

    fun commitClearAll() {
        activeId = ""
        serviceRunning = false
        focused = 0
        items = emptyList()
        prefs.setVivoLiquidPresetOrder(emptyList())
        scope.launch {
            val n = withContext(Dispatchers.IO) { VivoPresetStore.deleteAllLiquidPresets(ctx) }
            reload++
            Toast.makeText(ctx, "已清除 $n 项预设", Toast.LENGTH_SHORT).show()
        }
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
                items = items.map { p ->
                    CoverItem(
                        id = p.id,
                        cover = covers[p.id],
                        badge = p.badge,
                    )
                },
                initialPage = if (items.isEmpty()) 0 else 1,
                activeId = activeId,
                deletingId = deletingId,
                shiftDir = shiftDir,
                shiftFromPage = shiftFromPage,
                shiftToken = shiftToken,
                clearToken = clearSeq,
                screen = screen,
                onFocus = { focused = it },
                onNew = { openSheet(null) },
                onClick = { item ->
                    items.firstOrNull { it.id == item.id }?.let { openSheet(it) }
                },
                onDelete = { item ->
                    val target = items.firstOrNull { it.id == item.id }
                    when {
                        target == null -> Unit
                        target.id == activeId ->
                            Toast.makeText(ctx, "请先取消应用", Toast.LENGTH_SHORT).show()
                        else -> {
                            haptic()
                            pendingDelete = target
                        }
                    }
                },
                onDeleteSettled = { commitDelete() },
                onClearSettled = { commitClearAll() },
            )
        } else {
            Spacer(Modifier.height(carouselHeight))
        }

        Spacer(Modifier.height(BLOCK_GAP - pagerPadding))

        // 主按钮：三态（新预设 / 应用 / 取消应用）
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            val isActive = selected != null && selected.id == activeId && serviceRunning
            val label = when {
                selected == null -> "新预设"
                isActive -> "取消应用"
                else -> "应用"
            }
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
                    val target = selected
                    when {
                        target == null -> openSheet(null)
                        isActive -> clearActive()
                        else -> applyPreset(target)
                    }
                },
                enabled = !busy,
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

        // 底部简洁息屏亮度控制卡（无冗余小字备注）
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp),
            insideMargin = PaddingValues(0.dp),
        ) {
            Column {
                SwitchRow(
                    title = "自定义息屏亮度",
                    checked = aodBrightnessOn,
                    onCheckedChange = { on ->
                        aodBrightnessOn = on
                        prefs.setVivoLiquidAodBrightnessOn(on)
                        if (serviceRunning) {
                            scope.launch(Dispatchers.IO) {
                                VivoPresetStore.updateActiveAodBrightness(
                                    ctx,
                                    VivoFlashSpec.FAMILY_LIQUID,
                                    effectiveAodBrightness(),
                                )
                            }
                        }
                    },
                )
                ParallaxSliderRow(
                    title = "息屏曝光倍率",
                    text = if (aodBrightnessOn) formatLiquidExposure(aodBrightness) else "跟随系统",
                    value = aodBrightness,
                    range = MaskPrefs.INFINITY_AOD_BRIGHTNESS_MIN..MaskPrefs.INFINITY_AOD_BRIGHTNESS_MAX,
                    steps = 18,
                    enabled = aodBrightnessOn,
                    onValueChange = { raw ->
                        val snapped = (raw * 4f).roundToInt().coerceIn(1, 20) / 4f
                        aodBrightness = snapped
                    },
                    onFinished = {
                        prefs.setVivoLiquidAodBrightness(aodBrightness)
                        if (serviceRunning) {
                            scope.launch(Dispatchers.IO) {
                                VivoPresetStore.updateActiveAodBrightness(
                                    ctx,
                                    VivoFlashSpec.FAMILY_LIQUID,
                                    effectiveAodBrightness(),
                                )
                            }
                        }
                    },
                )
            }
        }

        // 「清除所有液态壁纸预设」独立危险卡
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .padding(top = 12.dp),
            insideMargin = PaddingValues(0.dp),
        ) {
            BasicComponent(
                title = "清除所有液态壁纸预设",
                summary = null,
                titleColor = BasicComponentColors(
                    color = MiuixTheme.colorScheme.error,
                    disabledColor = MiuixTheme.colorScheme.disabledOnSurface,
                ),
                onClick = {
                    haptic()
                    showClearAll = true
                },
            )
        }
    }

    AppGlassDialog(
        title = "删除此预设？",
        summary = "预设内的图片与参数将被删除",
        show = pendingDelete != null,
        onDismissRequest = { pendingDelete = null },
    ) {
        val dismissState = LocalDismissState.current
        Column(modifier = Modifier.fillMaxWidth()) {
            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButtonLike(
                    text = "取消",
                    onClick = {
                        pendingDelete = null
                        dismissState?.invoke()
                    },
                )
                Spacer(Modifier.width(20.dp))
                TextButtonLike(
                    text = "确认",
                    danger = true,
                    onClick = {
                        pendingDelete?.let { deleteItem(it) }
                        dismissState?.invoke()
                    },
                )
            }
        }
    }

    AppGlassDialog(
        title = "请确认",
        summary = if (serviceRunning) {
            "所有液态壁纸预设将被清除。当前液态壁纸正在运行，点击“清除”后将恢复系统默认壁纸。"
        } else {
            "所有液态壁纸预设将被清除。"
        },
        show = showClearAll,
        onDismissRequest = { showClearAll = false },
    ) {
        val dismissState = LocalDismissState.current
        Column(modifier = Modifier.fillMaxWidth()) {
            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButtonLike(
                    text = "取消",
                    onClick = {
                        showClearAll = false
                        dismissState?.invoke()
                    },
                )
                Spacer(Modifier.width(20.dp))
                TextButtonLike(
                    text = "清除",
                    danger = true,
                    onClick = {
                        showClearAll = false
                        scope.launch {
                            if (serviceRunning) {
                                withContext(Dispatchers.IO) {
                                    VivoWallpaperApply.disableSideSpecific(ctx)
                                }
                            }
                            clearSeq++
                        }
                        dismissState?.invoke()
                    },
                )
            }
        }
    }

    VivoLiquidDetailSheet(
        show = sheetOpen,
        preset = editing,
        isNew = creating,
        onSave = { saved ->
            val wasNew = creating
            sheetOpen = false
            editing = null
            creating = false
            scope.launch {
                val persisted = withContext(Dispatchers.IO) { VivoPresetStore.commitLiquidDraftAndSave(ctx, saved) }
                if (wasNew) {
                    prefs.setVivoLiquidPresetOrder(
                        listOf(persisted.id) + prefs.vivoLiquidPresetOrder.filterNot { it == persisted.id },
                    )
                    focused = 1
                } else {
                    keepOrderOnReload = true
                    if (serviceRunning && persisted.id == activeId) {
                        withContext(Dispatchers.IO) {
                            VivoPresetStore.writeLiquidServiceTarget(ctx, persisted, effectiveAodBrightness())
                        }
                    }
                }
                reload++
            }
        },
        onDismiss = {
            val currentEditing = editing
            val wasNew = creating
            sheetOpen = false
            editing = null
            creating = false
            if (currentEditing != null) {
                scope.launch(Dispatchers.IO) {
                    if (wasNew) {
                        VivoPresetStore.deleteLiquidPreset(ctx, currentEditing.id)
                    } else {
                        VivoPresetStore.discardDraft(ctx, VivoFlashSpec.FAMILY_LIQUID, currentEditing.id)
                    }
                }
            }
        },
    )

    FeatureConflictDialog(
        show = showConflict,
        summary = conflictOther?.let { WallpaperConflict.summary(it, WallpaperChain.VIVO_LIQUID) } ?: "",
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
}

private data class LiquidQuad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

private fun formatLiquidExposure(value: Float): String = String.format(Locale.US, "%.2f×", value)
