package com.frederic22.hyperextreme.vivo

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * 闪卡壁纸预设持久化存储 + 跨进程 `:vivo_wallpaper` 目标文件交换。
 *
 * 目录布局：
 * - `filesDir/vivo_flash/presets/<id>/meta.json`
 * - `filesDir/vivo_flash/presets/<id>/photo.jpg`（仅导入自定义图片时存在）
 * - `filesDir/vivo_service_target.json`（原子写入，供 `:vivo_wallpaper` 跨进程零锁读取）
 */
object VivoPresetStore {

    const val ACTION_VIVO_RELOAD = "com.frederic22.hyperextreme.ACTION_VIVO_RELOAD"
    const val ACTION_VIVO_COEXIST = "com.frederic22.hyperextreme.ACTION_VIVO_COEXIST"
    const val EXTRA_MUSIC_COVER = "music_cover"
    const val ACTION_VIVO_AOD_CONFIG = "com.frederic22.hyperextreme.ACTION_VIVO_AOD_CONFIG"
    const val EXTRA_VIVO_AOD_ACTIVE = "vivo_aod_active"
    const val EXTRA_VIVO_AOD_BRIGHTNESS = "vivo_aod_brightness"

    private const val DIR_FLASH = "vivo_flash"
    private const val DIR_PRESETS = "presets"
    private const val META_NAME = "meta.json"
    private const val SEEDED_MARKER = ".seeded"
    private const val TARGET_FILE = "vivo_service_target.json"
    private const val MAX_IMPORT_EDGE = 2560

    private fun flashRoot(ctx: Context): File = File(ctx.applicationContext.filesDir, DIR_FLASH)
    private fun presetsRoot(ctx: Context): File = File(flashRoot(ctx), DIR_PRESETS)
    private fun presetDir(ctx: Context, id: String): File = File(presetsRoot(ctx), id)
    private fun targetFile(ctx: Context): File = File(ctx.applicationContext.filesDir, TARGET_FILE)
    private fun targetTmp(ctx: Context): File = File(ctx.applicationContext.filesDir, "$TARGET_FILE.tmp")

    /** 首次进入自动创建默认官方闪卡预设（只种子一次，允许用户主动删除）。 */
    fun ensureSeeded(ctx: Context) {
        val root = flashRoot(ctx)
        val marker = File(root, SEEDED_MARKER)
        val pRoot = presetsRoot(ctx)
        if (marker.isFile) return
        root.mkdirs()
        pRoot.mkdirs()
        val existing = pRoot.listFiles()?.any { it.isDirectory && File(it, META_NAME).isFile } == true
        if (!existing) {
            val now = System.currentTimeMillis()
            savePreset(
                ctx,
                VivoFlashPreset(
                    id = VivoFlashSpec.DEFAULT_PRESET_ID,
                    style = 1,
                    pattern = VivoFlashSpec.DEFAULT_PATTERN,
                    photoFile = null,
                    cropX = 0.5f,
                    cropY = 0.5f,
                    cropZoom = 1f,
                    sensitivity = 0,
                    wallpaperZoom = true,
                    aodAnimation = true,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }
        runCatching { marker.writeText("1") }
    }

    /** 列出所有闪卡预设，按 `order` 置顶排序，未记录的按创建时间倒序。 */
    fun list(ctx: Context, order: List<String> = emptyList()): List<VivoFlashPreset> {
        ensureSeeded(ctx)
        val dirs = presetsRoot(ctx).listFiles()?.filter { it.isDirectory }.orEmpty()
        val parsed = dirs.mapNotNull { dir -> readPreset(dir) }
        val rank = order.withIndex().associate { (i, id) -> id to i }
        return parsed.sortedWith(
            compareBy<VivoFlashPreset> { rank[it.id] ?: Int.MAX_VALUE }
                .thenByDescending { it.createdAt },
        )
    }

    fun get(ctx: Context, id: String): VivoFlashPreset? {
        if (id.isEmpty()) return null
        return readPreset(presetDir(ctx, id))
    }

    fun createDraftPreset(style: Int = 1): VivoFlashPreset {
        val now = System.currentTimeMillis()
        val id = "vf_${now}_${UUID.randomUUID().toString().take(6)}"
        return VivoFlashPreset(
            id = id,
            style = VivoFlashSpec.normalizeStyle(style),
            pattern = VivoFlashSpec.DEFAULT_PATTERN,
            photoFile = null,
            cropX = 0.5f,
            cropY = 0.5f,
            cropZoom = 1f,
            sensitivity = 0,
            wallpaperZoom = true,
            aodAnimation = true,
            createdAt = now,
            updatedAt = now,
        )
    }

    fun savePreset(ctx: Context, preset: VivoFlashPreset): VivoFlashPreset {
        val dir = presetDir(ctx, preset.id).apply { mkdirs() }
        val updated = preset.copy(
            style = VivoFlashSpec.normalizeStyle(preset.style),
            pattern = VivoFlashSpec.normalizePattern(preset.pattern),
            cropX = preset.cropX.coerceIn(0f, 1f),
            cropY = preset.cropY.coerceIn(0f, 1f),
            cropZoom = preset.cropZoom.coerceIn(1f, 8f),
            sensitivity = preset.sensitivity.coerceIn(VivoFlashSpec.SENSITIVITY_MIN, VivoFlashSpec.SENSITIVITY_MAX),
            updatedAt = System.currentTimeMillis(),
        )
        val json = JSONObject()
            .put("id", updated.id)
            .put("style", updated.style)
            .put("pattern", updated.pattern)
            .put("photoFile", updated.photoFile.orEmpty())
            .put("cropX", updated.cropX.toDouble())
            .put("cropY", updated.cropY.toDouble())
            .put("cropZoom", updated.cropZoom.toDouble())
            .put("sensitivity", updated.sensitivity)
            .put("wallpaperZoom", updated.wallpaperZoom)
            .put("aodAnimation", updated.aodAnimation)
            .put("createdAt", updated.createdAt)
            .put("updatedAt", updated.updatedAt)
        val meta = File(dir, META_NAME)
        val tmp = File(dir, "$META_NAME.tmp")
        tmp.writeText(json.toString())
        if (!tmp.renameTo(meta)) {
            meta.writeText(json.toString())
            tmp.delete()
        }
        return updated
    }

    /** 将相册 URI 解码并安全保存为预设目录内的自选照片（自动限制长边 ≤ 2560px 避免大纹理 OOM）。 */
    fun importPhoto(ctx: Context, presetId: String, uri: Uri): String? = runCatching {
        val app = ctx.applicationContext
        val dir = presetDir(app, presetId).apply { mkdirs() }
        val source = ImageDecoder.createSource(app.contentResolver, uri)
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val maxSide = maxOf(info.size.width, info.size.height)
            if (maxSide > MAX_IMPORT_EDGE) {
                val scale = MAX_IMPORT_EDGE.toFloat() / maxSide.toFloat()
                decoder.setTargetSize(
                    (info.size.width * scale).toInt().coerceAtLeast(1),
                    (info.size.height * scale).toInt().coerceAtLeast(1),
                )
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val fileName = "photo_${System.currentTimeMillis()}.jpg"
        val outFile = File(dir, fileName)
        val tmp = File(dir, "$fileName.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 94, fos)) { "JPEG 编码失败" }
                fos.fd.sync()
            }
            if (!tmp.renameTo(outFile)) {
                tmp.copyTo(outFile, overwrite = true)
                tmp.delete()
            }
            // 清理同预设目录下旧的 photo_*.jpg，避免堆积占用存储
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("photo_") && f.name != fileName) {
                    runCatching { f.delete() }
                }
            }
            fileName
        } finally {
            bitmap.recycle()
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }.getOrNull()

    fun photoFileOf(ctx: Context, preset: VivoFlashPreset): File? {
        val name = preset.photoFile?.takeIf { it.isNotEmpty() } ?: return null
        return File(presetDir(ctx, preset.id), name).takeIf { it.isFile && it.length() > 0L }
    }

    /** 卡片与主页封面：有自选照片用自选照片，否则回退内置 `vivo/preview/flash.jpg`。 */
    fun coverFileOf(ctx: Context, preset: VivoFlashPreset): File? =
        photoFileOf(ctx, preset) ?: VivoFlashSpec.defaultCoverFile(ctx)

    fun deletePreset(ctx: Context, id: String) {
        runCatching { presetDir(ctx, id).deleteRecursively() }
    }

    fun deleteAllPresets(ctx: Context): Int {
        val dirs = presetsRoot(ctx).listFiles()?.filter { it.isDirectory }.orEmpty()
        var count = 0
        for (d in dirs) {
            if (runCatching { d.deleteRecursively() }.getOrDefault(false)) count++
        }
        return count
    }

    // ───────────────────────────── 跨进程服务目标 ─────────────────────────────

    fun writeServiceTarget(ctx: Context, preset: VivoFlashPreset, aodBrightness: Float): Result<Unit> {
        val app = ctx.applicationContext
        val photoAbs = photoFileOf(app, preset)?.absolutePath.orEmpty()
        val safeBright = if (aodBrightness > 0.01f) aodBrightness.coerceIn(0.25f, 5f) else 0f
        val now = System.currentTimeMillis()
        val res = runCatching {
            val json = JSONObject()
                .put("family", VivoFlashSpec.FAMILY_FLASH)
                .put("presetId", preset.id)
                .put("style", VivoFlashSpec.normalizeStyle(preset.style))
                .put("pattern", VivoFlashSpec.normalizePattern(preset.pattern))
                .put("photoPath", photoAbs)
                .put("cropX", preset.cropX.toDouble())
                .put("cropY", preset.cropY.toDouble())
                .put("cropZoom", preset.cropZoom.toDouble())
                .put("sensitivity", preset.sensitivity)
                .put("wallpaperZoom", preset.wallpaperZoom)
                .put("aodAnimation", preset.aodAnimation)
                .put("aodBrightness", safeBright.toDouble())
                .put("stamp", now)
            val tmp = targetTmp(app)
            val dst = targetFile(app)
            tmp.writeText(json.toString())
            if (!tmp.renameTo(dst)) {
                dst.writeText(json.toString())
                tmp.delete()
            }
        }
        if (res.isFailure) {
            android.util.Log.e("VivoPresetStore", "writeServiceTarget failed", res.exceptionOrNull())
            return res
        }
        notifyServiceReload(app)
        notifySystemUiAodConfig(app, active = true, aodBrightness = safeBright)
        return Result.success(Unit)
    }

    fun updateActiveAodBrightness(ctx: Context, aodBrightness: Float) {
        val app = ctx.applicationContext
        val current = readServiceTarget(app) ?: return
        val safeBright = if (aodBrightness > 0.01f) aodBrightness.coerceIn(0.25f, 5f) else 0f
        val now = System.currentTimeMillis()
        runCatching {
            val json = JSONObject()
                .put("family", current.family)
                .put("presetId", current.presetId)
                .put("style", current.style)
                .put("pattern", current.pattern)
                .put("photoPath", current.photoPath)
                .put("cropX", current.cropX.toDouble())
                .put("cropY", current.cropY.toDouble())
                .put("cropZoom", current.cropZoom.toDouble())
                .put("sensitivity", current.sensitivity)
                .put("wallpaperZoom", current.wallpaperZoom)
                .put("aodAnimation", current.aodAnimation)
                .put("aodBrightness", safeBright.toDouble())
                .put("stamp", now)
            val tmp = targetTmp(app)
            val dst = targetFile(app)
            tmp.writeText(json.toString())
            if (!tmp.renameTo(dst)) {
                dst.writeText(json.toString())
                tmp.delete()
            }
        }
        notifyServiceReload(app)
        notifySystemUiAodConfig(app, active = true, aodBrightness = safeBright)
    }

    fun clearServiceTarget(ctx: Context) {
        val app = ctx.applicationContext
        runCatching {
            targetFile(app).delete()
            targetTmp(app).delete()
        }
        notifySystemUiAodConfig(app, active = false, aodBrightness = 0f)
    }

    fun readServiceTarget(ctx: Context): VivoServiceTarget? = runCatching {
        val f = targetFile(ctx)
        if (!f.isFile) return null
        val j = JSONObject(f.readText())
        VivoServiceTarget(
            family = j.optInt("family", VivoFlashSpec.FAMILY_FLASH),
            presetId = j.optString("presetId", VivoFlashSpec.DEFAULT_PRESET_ID),
            style = VivoFlashSpec.normalizeStyle(j.optInt("style", 1)),
            pattern = VivoFlashSpec.normalizePattern(j.optString("pattern", VivoFlashSpec.DEFAULT_PATTERN)),
            photoPath = j.optString("photoPath", ""),
            cropX = j.optDouble("cropX", 0.5).toFloat().coerceIn(0f, 1f),
            cropY = j.optDouble("cropY", 0.5).toFloat().coerceIn(0f, 1f),
            cropZoom = j.optDouble("cropZoom", 1.0).toFloat().coerceIn(1f, 8f),
            sensitivity = j.optInt("sensitivity", 0)
                .coerceIn(VivoFlashSpec.SENSITIVITY_MIN, VivoFlashSpec.SENSITIVITY_MAX),
            wallpaperZoom = j.optBoolean("wallpaperZoom", true),
            aodAnimation = j.optBoolean("aodAnimation", true),
            aodBrightness = j.optDouble("aodBrightness", 0.0).toFloat().coerceIn(0f, 5f),
            stamp = j.optLong("stamp", f.lastModified()),
        )
    }.getOrNull()

    fun targetStamp(ctx: Context): Long =
        runCatching { targetFile(ctx).lastModified() }.getOrDefault(0L)

    fun isFlashTarget(ctx: Context): Boolean {
        val t = readServiceTarget(ctx)
        return t == null || t.family == VivoFlashSpec.FAMILY_FLASH
    }

    fun activeCoverFile(ctx: Context): File? {
        val target = readServiceTarget(ctx)
        if (target != null && target.photoPath.isNotEmpty()) {
            val f = File(target.photoPath)
            if (f.isFile && f.length() > 0L) return f
        }
        val preset = target?.let { get(ctx, it.presetId) }
        if (preset != null) return coverFileOf(ctx, preset)
        return VivoFlashSpec.defaultCoverFile(ctx)
    }

    fun notifyServiceReload(ctx: Context) {
        val app = ctx.applicationContext
        runCatching {
            app.sendBroadcast(Intent(ACTION_VIVO_RELOAD).setPackage(app.packageName))
        }
    }

    fun notifySystemUiAodConfig(ctx: Context, active: Boolean, aodBrightness: Float) {
        val app = ctx.applicationContext
        runCatching {
            app.sendBroadcast(
                Intent(ACTION_VIVO_AOD_CONFIG)
                    .setPackage("com.android.systemui")
                    .putExtra(EXTRA_VIVO_AOD_ACTIVE, active)
                    .putExtra(EXTRA_VIVO_AOD_BRIGHTNESS, aodBrightness),
            )
        }
    }

    private fun readPreset(dir: File): VivoFlashPreset? = runCatching {
        val meta = File(dir, META_NAME)
        if (!meta.isFile) return null
        val j = JSONObject(meta.readText())
        val id = j.optString("id", dir.name).ifEmpty { dir.name }
        val photo = j.optString("photoFile", "").takeIf { it.isNotEmpty() && File(dir, it).isFile }
        VivoFlashPreset(
            id = id,
            style = VivoFlashSpec.normalizeStyle(j.optInt("style", 1)),
            pattern = VivoFlashSpec.normalizePattern(j.optString("pattern", VivoFlashSpec.DEFAULT_PATTERN)),
            photoFile = photo,
            cropX = j.optDouble("cropX", 0.5).toFloat().coerceIn(0f, 1f),
            cropY = j.optDouble("cropY", 0.5).toFloat().coerceIn(0f, 1f),
            cropZoom = j.optDouble("cropZoom", 1.0).toFloat().coerceIn(1f, 8f),
            sensitivity = j.optInt("sensitivity", 0)
                .coerceIn(VivoFlashSpec.SENSITIVITY_MIN, VivoFlashSpec.SENSITIVITY_MAX),
            wallpaperZoom = j.optBoolean("wallpaperZoom", true),
            aodAnimation = j.optBoolean("aodAnimation", true),
            createdAt = j.optLong("createdAt", meta.lastModified()),
            updatedAt = j.optLong("updatedAt", meta.lastModified()),
        )
    }.getOrNull()
}
