package com.frederic22.hyperextreme.data

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import com.frederic22.hyperextreme.service.LogCaptureService
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 模块内置手动抓日志与打包导出管理器（完全独立于壁纸渲染与 Hook 链路）。
 *
 * - 开始录制：通过 [RootShell] 清空旧临时日志并异步启动
 *   `logcat -v threadtime -b main,system,crash -r 8192 -n 3 -f <tempPath>`（总上限约 32MB），
 *   同时拉起 [LogCaptureService] 前台服务保活并在通知栏提示。
 * - 停止并打包：按 PID + 命令行兜底可靠终止 `logcat`，采集 `env_info.txt`（设备、Android/HyperOS、
 *   模块版本、`getprop | grep hyperextreme`），将全部轮转日志与环境信息压缩为
 *   `HyperExtreme_log_yyyyMMdd_HHmmss.zip`，保存到 `/sdcard/Download/HyperExtreme/` 并保留
 *   可供 [FileProvider] 安全分享的副本。
 */
object LogCaptureManager {

    enum class Phase {
        IDLE,
        STARTING,
        RECORDING,
        STOPPING,
    }

    data class ExportedArchive(
        val fileName: String,
        val publicPath: String,
        val shareFile: File,
        val sizeBytes: Long,
        val createdAtMs: Long,
    )

    data class CaptureState(
        val phase: Phase = Phase.IDLE,
        val startedElapsedMs: Long = 0L,
        val lastExport: ExportedArchive? = null,
        val lastError: String? = null,
    ) {
        val isRecording: Boolean get() = phase == Phase.RECORDING
        val isBusy: Boolean get() = phase == Phase.STARTING || phase == Phase.STOPPING
    }

    private const val PUBLIC_EXPORT_DIR = "/sdcard/Download/HyperExtreme"
    private const val FILE_PROVIDER_SUFFIX = ".fileprovider"
    private const val MAX_CACHED_EXPORTS = 3

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serialExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "he-log-capture").apply { isDaemon = true }
    }

    var uiState by mutableStateOf(CaptureState())
        private set

    private fun updateState(transform: (CaptureState) -> CaptureState) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            uiState = transform(uiState)
        } else {
            mainHandler.post { uiState = transform(uiState) }
        }
    }

    private fun workRoot(ctx: Context): File = File(ctx.applicationContext.cacheDir, "log_capture")
    private fun rawDir(ctx: Context): File = File(workRoot(ctx), "raw")
    private fun exportDir(ctx: Context): File = File(workRoot(ctx), "exports")
    private fun pidFile(ctx: Context): File = File(workRoot(ctx), "logcat.pid")
    private fun errFile(ctx: Context): File = File(workRoot(ctx), "start.err")
    private fun logFile(ctx: Context): File = File(rawDir(ctx), "capture.log")

    /** 页面进入时恢复已有的录制态或最近导出包信息（不主动修改磁盘状态）。 */
    fun refreshState(ctx: Context) {
        val app = ctx.applicationContext ?: ctx
        serialExecutor.execute {
            val latest = findLatestCachedExport(app)
            if (uiState.phase == Phase.IDLE) {
                val alivePid = readAlivePid(app)
                if (alivePid != null) {
                    val startMs = pidFile(app).lastModified().let { mod ->
                        val ago = (System.currentTimeMillis() - mod).coerceAtLeast(0L)
                        (SystemClock.elapsedRealtime() - ago).coerceAtLeast(1L)
                    }
                    updateState {
                        it.copy(
                            phase = Phase.RECORDING,
                            startedElapsedMs = startMs,
                            lastExport = it.lastExport ?: latest,
                        )
                    }
                } else if (latest != null && uiState.lastExport == null) {
                    updateState { it.copy(lastExport = latest) }
                }
            }
        }
    }

    /** 开始录制日志。 */
    fun startCapture(ctx: Context, onResult: ((ok: Boolean, message: String) -> Unit)? = null) {
        val app = ctx.applicationContext ?: ctx
        serialExecutor.execute {
            if (uiState.phase == Phase.RECORDING || uiState.isBusy) {
                notifyResult(onResult, false, "日志录制正在进行中")
                return@execute
            }
            updateState { it.copy(phase = Phase.STARTING, lastError = null) }

            val root = workRoot(app)
            val raw = rawDir(app)
            val log = logFile(app)
            val pid = pidFile(app)
            val err = errFile(app)
            runCatching {
                root.mkdirs()
                raw.mkdirs()
            }
            val qRoot = shellQuote(root.absolutePath)
            val qRaw = shellQuote(raw.absolutePath)
            val qLog = shellQuote(log.absolutePath)
            val qPid = shellQuote(pid.absolutePath)
            val qErr = shellQuote(err.absolutePath)

            // 1. 先精确清理旧 logcat（禁止用 pkill -f 误杀 su -c 自身脚本），重建目录并脱离会话后台启动
            val startScript = buildString {
                append("if [ -f ").append(qPid).append(" ]; then ")
                append("OLD=$(cat ").append(qPid).append(" 2>/dev/null); ")
                append("[ -n \"${'$'}OLD\" ] && kill \"${'$'}OLD\" 2>/dev/null || true; ")
                append("fi; ")
                append(buildKillStaleLogcatSnippet(qLog, "TERM"))
                append("rm -rf ").append(qRaw).append(" ").append(qPid).append(" ").append(qErr).append(" && ")
                append("mkdir -p ").append(qRoot).append(" ").append(qRaw).append(" && ")
                append("chmod 0755 ").append(qRoot).append(" ").append(qRaw).append(" && ")
                append("if [ ! -d ").append(qRaw).append(" ] || [ ! -w ").append(qRaw).append(" ]; then ")
                append("echo \"RAW_DIR_NOT_WRITABLE:\" ").append(qRaw).append("; exit 2; fi; ")
                append("( if command -v setsid >/dev/null 2>&1; then ")
                append("exec setsid sh -c 'echo ${'$'}${'$'} > \"${'$'}1\" && chmod 0644 \"${'$'}1\"; ")
                append("exec logcat -v threadtime -b main,system,crash -r 8192 -n 3 -f \"${'$'}2\" </dev/null >/dev/null 2>\"${'$'}3\"' _ ")
                append(qPid).append(" ").append(qLog).append(" ").append(qErr).append("; ")
                append("else ")
                append("echo ${'$'}${'$'} > ").append(qPid).append(" && chmod 0644 ").append(qPid).append("; ")
                append("exec nohup logcat -v threadtime -b main,system,crash -r 8192 -n 3 -f ").append(qLog)
                append(" </dev/null >/dev/null 2>").append(qErr).append("; ")
                append("fi ) </dev/null >/dev/null 2>&1 & ")
                append("i=0; while [ ${'$'}i -lt 10 ] && [ ! -s ").append(qPid).append(" ]; do sleep 0.05; i=${'$'}((i+1)); done; ")
                append("PID=$(cat ").append(qPid).append(" 2>/dev/null); ")
                append("sleep 0.25; ")
                append("if [ -n \"${'$'}PID\" ] && kill -0 \"${'$'}PID\" 2>/dev/null; then ")
                append("echo \"STARTED:${'$'}PID\"; ")
                append("else ")
                append("ERR=$(cat ").append(qErr).append(" 2>/dev/null); ")
                append("echo \"FAILED_START:pid=${'$'}PID err=${'$'}ERR\"; exit 1; fi")
            }

            val res = RootShell.run(startScript, timeoutSeconds = 15L)
            if (!res.ok || !res.output.contains("STARTED:")) {
                val detail = res.output.trim().ifEmpty { "(无输出)" }.take(240)
                val rootLikely = res.exitCode == -1 ||
                    detail.contains("无法执行 su") ||
                    detail.contains("Permission denied", ignoreCase = true) ||
                    !RootShell.isAvailable()
                val msg = if (rootLikely) {
                    "启动日志录制失败（请检查 Root 权限，exit=${res.exitCode}）：$detail"
                } else {
                    "启动日志录制失败（exit=${res.exitCode}）：$detail"
                }
                updateState { it.copy(phase = Phase.IDLE, lastError = msg) }
                notifyResult(onResult, false, msg)
                return@execute
            }

            val nowElapsed = SystemClock.elapsedRealtime()
            updateState {
                it.copy(
                    phase = Phase.RECORDING,
                    startedElapsedMs = nowElapsed,
                    lastError = null,
                )
            }
            LogCaptureService.start(app)
            notifyResult(onResult, true, "已开始录制日志")
        }
    }

    /** 停止录制、终止 logcat 进程、抓取环境信息并打包导出到 `/sdcard/Download/HyperExtreme/`。 */
    fun stopAndExport(ctx: Context, onResult: ((ok: Boolean, message: String) -> Unit)? = null) {
        val app = ctx.applicationContext ?: ctx
        serialExecutor.execute {
            if (uiState.phase != Phase.RECORDING) {
                notifyResult(onResult, false, "当前未在录制日志")
                return@execute
            }
            val startedAt = uiState.startedElapsedMs
            updateState { it.copy(phase = Phase.STOPPING, lastError = null) }

            val raw = rawDir(app)
            val log = logFile(app)
            val pid = pidFile(app)
            val err = errFile(app)
            val qRaw = shellQuote(raw.absolutePath)
            val qLog = shellQuote(log.absolutePath)
            val qPid = shellQuote(pid.absolutePath)
            val qErr = shellQuote(err.absolutePath)

            // 1. 可靠终止 logcat 子进程（TERM -> 等待 -> KILL + 按 /proc 精准兜底，避免 pkill -f 误杀自身），并授权本应用可读
            val stopScript = buildString {
                append("if [ -f ").append(qPid).append(" ]; then ")
                append("P=$(cat ").append(qPid).append(" 2>/dev/null); ")
                append("if [ -n \"${'$'}P\" ]; then ")
                append("kill -TERM \"${'$'}P\" 2>/dev/null || true; ")
                append("i=0; while [ ${'$'}i -lt 10 ] && kill -0 \"${'$'}P\" 2>/dev/null; do sleep 0.1; i=${'$'}((i+1)); done; ")
                append("kill -0 \"${'$'}P\" 2>/dev/null && kill -KILL \"${'$'}P\" 2>/dev/null || true; ")
                append("fi; fi; ")
                append(buildKillStaleLogcatSnippet(qLog, "TERM"))
                append("sleep 0.15; ")
                append(buildKillStaleLogcatSnippet(qLog, "KILL"))
                append("rm -f ").append(qPid).append(" ").append(qErr).append("; ")
                append("chmod -R 0644 ").append(qRaw).append("/* 2>/dev/null || true; ")
                append("chmod 0755 ").append(qRaw).append(" 2>/dev/null || true")
            }
            RootShell.run(stopScript, timeoutSeconds = 15L)

            val durationSec = if (startedAt > 0L) {
                ((SystemClock.elapsedRealtime() - startedAt) / 1000L).coerceAtLeast(0L)
            } else {
                0L
            }

            try {
                // 2. 收集环境信息 env_info.txt
                val envText = buildEnvInfo(app, durationSec)

                // 3. 打包为 HyperExtreme_log_yyyyMMdd_HHmmss.zip
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val zipName = "HyperExtreme_log_$stamp.zip"
                val exports = exportDir(app).apply { mkdirs() }
                val localZip = File(exports, zipName)
                val logFiles = raw.listFiles()
                    ?.filter { it.isFile && it.length() > 0L }
                    ?.sortedBy { it.name }
                    .orEmpty()

                ZipOutputStream(BufferedOutputStream(FileOutputStream(localZip))).use { zos ->
                    zos.putNextEntry(ZipEntry("env_info.txt"))
                    zos.write(envText.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()

                    val buf = ByteArray(16 * 1024)
                    for (f in logFiles) {
                        zos.putNextEntry(ZipEntry(f.name))
                        BufferedInputStream(FileInputStream(f)).use { bis ->
                            while (true) {
                                val n = bis.read(buf)
                                if (n <= 0) break
                                zos.write(buf, 0, n)
                            }
                        }
                        zos.closeEntry()
                    }
                }

                // 4. 导出到 /sdcard/Download/HyperExtreme/
                val publicFile = "$PUBLIC_EXPORT_DIR/$zipName"
                val exportCmd = "mkdir -p ${shellQuote(PUBLIC_EXPORT_DIR)} && " +
                    "cp ${shellQuote(localZip.absolutePath)} ${shellQuote(publicFile)} && " +
                    "chmod 0644 ${shellQuote(publicFile)}"
                val exportRes = RootShell.run(exportCmd, timeoutSeconds = 20L)
                val finalPublicPath = if (exportRes.ok) {
                    publicFile
                } else {
                    // 兜底尝试直写外部存储（避免极端环境 su 写 sdcard 异常）
                    val directDir = File(PUBLIC_EXPORT_DIR)
                    val copied = runCatching {
                        directDir.mkdirs()
                        localZip.copyTo(File(directDir, zipName), overwrite = true)
                        true
                    }.getOrDefault(false)
                    if (copied) publicFile else localZip.absolutePath
                }

                // 5. 清理临时原始日志并保留最近几份本地分享缓存
                RootShell.run("rm -rf ${shellQuote(raw.absolutePath)}", timeoutSeconds = 10L)
                pruneOldCachedExports(exports, keep = MAX_CACHED_EXPORTS)

                val archive = ExportedArchive(
                    fileName = zipName,
                    publicPath = finalPublicPath,
                    shareFile = localZip,
                    sizeBytes = localZip.length(),
                    createdAtMs = System.currentTimeMillis(),
                )
                LogCaptureService.stop(app)
                updateState {
                    it.copy(
                        phase = Phase.IDLE,
                        startedElapsedMs = 0L,
                        lastExport = archive,
                        lastError = null,
                    )
                }
                notifyResult(onResult, true, "日志已打包：$zipName")
            } catch (t: Throwable) {
                LogCaptureService.stop(app)
                val msg = "打包日志失败：${t.javaClass.simpleName}: ${t.message}"
                updateState {
                    it.copy(
                        phase = Phase.IDLE,
                        startedElapsedMs = 0L,
                        lastError = msg,
                    )
                }
                notifyResult(onResult, false, msg)
            }
        }
    }

    /** 调起系统分享菜单分享最新导出的 `.zip` 日志包（经由 FileProvider）。 */
    fun shareLatest(ctx: Context): Boolean {
        val archive = uiState.lastExport ?: return false
        val target = archive.shareFile.takeIf { it.isFile }
            ?: File(archive.publicPath).takeIf { it.isFile }
            ?: return false
        return runCatching {
            val uri = FileProvider.getUriForFile(
                ctx,
                "${ctx.packageName}$FILE_PROVIDER_SUFFIX",
                target,
            )
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, archive.fileName)
                clipData = ClipData.newRawUri(archive.fileName, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(send, "分享日志包").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(chooser)
            true
        }.getOrDefault(false)
    }

    private fun buildEnvInfo(ctx: Context, durationSec: Long): String {
        val pkgInfo = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0) }.getOrNull()
        val versionName = pkgInfo?.versionName ?: "unknown"
        val versionCode = pkgInfo?.longVersionCode ?: -1L
        val hyperOsVer = RootShell.run(
            "getprop ro.mi.os.version.name; getprop ro.miui.ui.version.name; getprop ro.build.version.incremental",
            timeoutSeconds = 5L,
        ).output.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(" / ")
        val hyperProps = RootShell.run(
            "getprop | grep -i hyperextreme || true",
            timeoutSeconds = 5L,
        ).output.trim()
        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())

        return buildString {
            appendLine("=== HyperExtreme Log Capture Environment ===")
            appendLine("ExportedAt   : $timeFmt")
            appendLine("DurationSec  : ${durationSec}s")
            appendLine("Module       : ${ctx.packageName} $versionName ($versionCode)")
            appendLine("Device       : ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE} / ${Build.PRODUCT})")
            appendLine("Android      : ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("BuildDisplay : ${Build.DISPLAY}")
            appendLine("HyperOS/MIUI : ${hyperOsVer.ifEmpty { "unknown" }}")
            appendLine()
            appendLine("=== getprop | grep -i hyperextreme ===")
            appendLine(hyperProps.ifEmpty { "(none)" })
        }
    }

    /** 生成安全清理残留 logcat 的 shell 片段：只匹配 comm=logcat 且 cmdline 含目标日志路径，绝不误杀当前 su/sh 脚本。 */
    private fun buildKillStaleLogcatSnippet(qLog: String, signal: String): String = buildString {
        append("TARGET_LOG=").append(qLog).append("; ")
        append("for p in /proc/[0-9]*; do ")
        append("pid=${'$'}{p#/proc/}; ")
        append("[ \"${'$'}pid\" = \"${'$'}${'$'}\" ] && continue; ")
        append("[ \"${'$'}pid\" = \"${'$'}PPID\" ] && continue; ")
        append("comm=$(cat \"${'$'}p/comm\" 2>/dev/null); ")
        append("[ \"${'$'}comm\" = \"logcat\" ] || continue; ")
        append("cmd=$(tr '\\0' ' ' < \"${'$'}p/cmdline\" 2>/dev/null); ")
        append("case \"${'$'}cmd\" in *\"${'$'}TARGET_LOG\"*) kill -").append(signal)
        append(" \"${'$'}pid\" 2>/dev/null || true ;; esac; ")
        append("done; ")
    }

    private fun readAlivePid(ctx: Context): Int? {
        val pf = pidFile(ctx)
        if (!pf.isFile) return null
        val pid = runCatching { pf.readText().trim().toIntOrNull() }.getOrNull() ?: return null
        val chk = RootShell.run(
            "kill -0 $pid 2>/dev/null && [ \"$(cat /proc/$pid/comm 2>/dev/null)\" = \"logcat\" ] && echo ALIVE",
            timeoutSeconds = 5L,
        )
        return if (chk.ok && chk.output.contains("ALIVE")) pid else null
    }

    private fun findLatestCachedExport(ctx: Context): ExportedArchive? {
        val latest = exportDir(ctx).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".zip") }
            ?.maxByOrNull { it.lastModified() }
            ?: return null
        val pub = File(PUBLIC_EXPORT_DIR, latest.name)
        return ExportedArchive(
            fileName = latest.name,
            publicPath = if (pub.isFile) pub.absolutePath else "$PUBLIC_EXPORT_DIR/${latest.name}",
            shareFile = latest,
            sizeBytes = latest.length(),
            createdAtMs = latest.lastModified(),
        )
    }

    private fun pruneOldCachedExports(dir: File, keep: Int) {
        val files = dir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".zip") }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        files.drop(keep).forEach { runCatching { it.delete() } }
    }

    private fun notifyResult(cb: ((Boolean, String) -> Unit)?, ok: Boolean, msg: String) {
        if (cb == null) return
        mainHandler.post { cb(ok, msg) }
    }

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    fun formatDuration(seconds: Long): String {
        val s = seconds.coerceAtLeast(0L)
        val h = s / 3600L
        val m = (s % 3600L) / 60L
        val sec = s % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%02d:%02d:%02d", h, m, sec)
        } else {
            String.format(Locale.US, "%02d:%02d", m, sec)
        }
    }

    fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
