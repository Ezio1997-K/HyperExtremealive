package com.frederic22.hyperextreme.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.frederic22.hyperextreme.data.LogCaptureManager
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 设置页「日志录制」Miuix 卡片（100% 复用上游 Miuix 组件）：
 *
 * - 支持一键「开始录制 / 停止并打包」，实时显示录制状态与已录制时长；
 * - 打包完成后展示最新 `.zip` 文件名、体积与导出路径，并提供「分享日志包」按钮（经 FileProvider 调起系统分享）。
 */
@Composable
internal fun LogCaptureCard() {
    val context = LocalContext.current
    val haptic = rememberClickHaptic()
    val capture = LogCaptureManager.uiState

    LaunchedEffect(Unit) {
        LogCaptureManager.refreshState(context)
    }

    var elapsedSec by remember { mutableLongStateOf(0L) }
    LaunchedEffect(capture.phase, capture.startedElapsedMs) {
        if (capture.phase != LogCaptureManager.Phase.RECORDING) {
            elapsedSec = 0L
            return@LaunchedEffect
        }
        while (true) {
            elapsedSec = ((SystemClock.elapsedRealtime() - capture.startedElapsedMs) / 1000L)
                .coerceAtLeast(0L)
            delay(500L)
        }
    }

    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        // 无论通知权限是否授予，前台服务与日志录制都可正常执行
        LogCaptureManager.startCapture(context) { _, msg ->
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    fun triggerStart() {
        val granted = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            LogCaptureManager.startCapture(context) { _, msg ->
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }
        } else {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val statusSummary = when (capture.phase) {
        LogCaptureManager.Phase.IDLE ->
            capture.lastError ?: "捕获 main / system / crash 日志（单轮上限约 32MB）"
        LogCaptureManager.Phase.STARTING -> "正在启动日志录制…"
        LogCaptureManager.Phase.RECORDING ->
            "正在录制日志 · 已录制 ${LogCaptureManager.formatDuration(elapsedSec)}"
        LogCaptureManager.Phase.STOPPING -> "正在终止 logcat 并压缩打包…"
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
        insideMargin = PaddingValues(0.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            BasicComponent(
                title = "日志录制",
                summary = statusSummary,
            )

            // 开始录制 / 停止并打包 主按钮
            val isRec = capture.isRecording
            val btnLabel = when (capture.phase) {
                LogCaptureManager.Phase.IDLE -> "开始录制"
                LogCaptureManager.Phase.STARTING -> "启动中…"
                LogCaptureManager.Phase.RECORDING -> "停止并打包"
                LogCaptureManager.Phase.STOPPING -> "打包中…"
            }
            val btnBg by animateColorAsState(
                targetValue = if (isRec) {
                    MiuixTheme.colorScheme.error
                } else {
                    MiuixTheme.colorScheme.primary
                },
                animationSpec = tween(BUTTON_FADE_MS),
            )
            val btnFg by animateColorAsState(
                targetValue = if (isRec) {
                    MiuixTheme.colorScheme.onError
                } else {
                    MiuixTheme.colorScheme.onPrimary
                },
                animationSpec = tween(BUTTON_FADE_MS),
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = {
                        haptic()
                        if (isRec) {
                            LogCaptureManager.stopAndExport(context) { _, msg ->
                                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                            }
                        } else {
                            triggerStart()
                        }
                    },
                    enabled = !capture.isBusy,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColorsPrimary(
                        color = btnBg,
                        disabledColor = btnBg.copy(alpha = 0.5f),
                        contentColor = btnFg,
                        disabledContentColor = btnFg.copy(alpha = 0.7f),
                    ),
                ) {
                    Crossfade(targetState = btnLabel, animationSpec = tween(BUTTON_FADE_MS)) { text ->
                        Text(
                            text = text,
                            style = MiuixTheme.textStyles.button,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            // 最新导出结果与分享按钮
            val latest = capture.lastExport
            AnimatedVisibility(visible = latest != null) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (latest != null) {
                        BasicComponent(
                            title = latest.fileName,
                            summary = "${latest.publicPath}（${LogCaptureManager.formatSize(latest.sizeBytes)}）",
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                        ) {
                            Button(
                                onClick = {
                                    haptic()
                                    if (!LogCaptureManager.shareLatest(context)) {
                                        Toast.makeText(context, "找不到可分享的日志包", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                enabled = !capture.isBusy,
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(),
                            ) {
                                Text(
                                    text = "分享日志包",
                                    style = MiuixTheme.textStyles.button,
                                    color = MiuixTheme.colorScheme.primary,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(0.dp))
                }
            }
        }
    }
}
