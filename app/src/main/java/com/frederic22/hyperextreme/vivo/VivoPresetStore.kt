package com.frederic22.hyperextreme.vivo

import android.app.BroadcastOptions
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.Log
import com.frederic22.hyperextreme.BuildConfig
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream

/**
 * 闪卡壁纸与液态壁纸共享预设持久化存储 + 跨进程 `:vivo_wallpaper` 目标文件交换。
 *
 * 目录布局：
 * - `filesDir/vivo_flash/presets/<id>/{meta.json, photo_*.jpg, subject_*.png, paint_*.png, draft/}`
 * - `filesDir/vivo_liquid/presets/<id>/{meta.json, photo_*.jpg, subject_*.png, paint_*.png, depth_subject_*.png, draft/}`
 * - `filesDir/vivo_service_target.json`（进程内串行化 + 独立临时文件原子落盘，供 `:vivo_wallpaper` 读取）
 */
object VivoPresetStore {

    /** 模块与 SystemUI 间控制广播签名权限（`AndroidManifest.xml` 声明 `protectionLevel="signature"`）。 */
    const val PERM_VIVO_BRIDGE = BuildConfig.APPLICATION_ID + ".permission.VIVO_BRIDGE"

    const val ACTION_VIVO_RELOAD = BuildConfig.APPLICATION_ID + ".ACTION_VIVO_RELOAD"
    const val ACTION_VIVO_COEXIST = BuildConfig.APPLICATION_ID + ".ACTION_VIVO_COEXIST"
    const val ACTION_VIVO_COEXIST_QUERY = BuildConfig.APPLICATION_ID + ".ACTION_VIVO_COEXIST_QUERY"
    const val EXTRA_MUSIC_COVER = "music_cover"
    const val ACTION_VIVO_SYNC_REQUEST = BuildConfig.APPLICATION_ID + ".ACTION_VIVO_SYNC_REQUEST"

    const val ACTION_VIVO_AOD_CONFIG = BuildConfig.APPLICATION_ID + ".ACTION_VIVO_AOD_CONFIG"
    const val EXTRA_VIVO_AOD_ACTIVE = "vivo_aod_active"
    const val EXTRA_VIVO_AOD_BRIGHTNESS = "vivo_aod_brightness"

    const val ACTION_VIVO_LIQUID_TOUCH_MAP = BuildConfig.APPLICATION_ID + ".ACTION_VIVO_LIQUID_TOUCH_MAP"
    const val EXTRA_LIQUID_ACTIVE = "liquid_active"
    const val EXTRA_LIQUID_TOUCH_MAP = "liquid_touch_map"
    const val EXTRA_LIQUID_REVISION = "liquid_revision"

    const val ACTION_VIVO_LIQUID_TAP = BuildConfig.APPLICATION_ID + ".ACTION_VIVO_LIQUID_TAP"
    const val EXTRA_TAP_X = "tap_x"
    const val EXTRA_TAP_Y = "tap_y"
    const val EXTRA_TAP_REVISION = "tap_revision"

    /** 桌面液态壁纸触摸选区同步给 SystemUI（携带原始手势时间与单调序号）。 */
    const val ACTION_VIVO_LIQUID_DESKTOP_TAP = BuildConfig.APPLICATION_ID + ".ACTION_VIVO_LIQUID_DESKTOP_TAP"
    const val EXTRA_DESKTOP_SUPPRESS = "desktop_suppress"
    const val EXTRA_TAP_DOWN_TIME = "tap_down_time"
    const val EXTRA_TAP_EVENT_TIME = "tap_event_time"
    const val EXTRA_DESKTOP_TAP_SEQ = "desktop_tap_seq"

    /** 液态壁纸锁屏景深状态与动画播放状态同步给 SystemUI 独立景深层。 */
    const val ACTION_VIVO_LIQUID_DEPTH_STATE = BuildConfig.APPLICATION_ID + ".ACTION_VIVO_LIQUID_DEPTH_STATE"
    const val EXTRA_DEPTH_ACTIVE = "depth_active"
    const val EXTRA_DEPTH_PRESET_ID = "depth_preset_id"
    const val EXTRA_DEPTH_STAMP = "depth_stamp"
    const val EXTRA_DEPTH_AREA = "depth_area"
    const val EXTRA_DEPTH_CROP_X = "depth_crop_x"
    const val EXTRA_DEPTH_CROP_Y = "depth_crop_y"
    const val EXTRA_DEPTH_CROP_ZOOM = "depth_crop_zoom"
    const val EXTRA_DEPTH_WALLPAPER_ZOOM = "depth_wallpaper_zoom"
    const val EXTRA_DEPTH_ANIMATING = "depth_animating"

    /** 跨进程快照代际与单调序号（防止乱序/旧进程快照覆盖新态）。 */
    const val EXTRA_PROCESS_GEN = "process_gen"
    const val EXTRA_SNAPSHOT_SEQ = "snapshot_seq"

    /** 独立模块「熄屏特效」配置同步广播（复用签名权限 `PERM_VIVO_BRIDGE`）。 */
    const val ACTION_SCREENOFF_CONFIG = BuildConfig.APPLICATION_ID + ".ACTION_SCREENOFF_CONFIG"
    const val EXTRA_SCREENOFF_CFG = "screenoff_cfg"

    const val DRAFT_PREFIX = "draft/"

    private const val TAG = "VivoPresetStore"
    private const val DIR_FLASH = "vivo_flash"
    private const val DIR_LIQUID = "vivo_liquid"
    private const val DIR_PRESETS = "presets"
    private const val DIR_DRAFT = "draft"
    private const val META_NAME = "meta.json"
    private const val SEEDED_MARKER = ".seeded"
    private const val TARGET_FILE = "vivo_service_target.json"
    private const val MAX_IMPORT_EDGE = 2560

    private val targetLock = Any()
    private val localTargetGen = AtomicLong(System.currentTimeMillis())

    private fun familyRoot(ctx: Context, family: Int): File =
        File(ctx.applicationContext.filesDir, if (family == VivoFlashSpec.FAMILY_LIQUID) DIR_LIQUID else DIR_FLASH)

    private fun presetsRoot(ctx: Context, family: Int): File = File(familyRoot(ctx, family), DIR_PRESETS)

    private fun presetDir(ctx: Context, family: Int, id: String): File = File(presetsRoot(ctx, family), id)

    private fun draftDir(ctx: Context, family: Int, id: String): File = File(presetDir(ctx, family, id), DIR_DRAFT)

    private fun targetFile(ctx: Context): File = File(ctx.applicationContext.filesDir, TARGET_FILE)

    // ───────────────────────────── 闪卡壁纸预设 ─────────────────────────────

    fun ensureSeeded(ctx: Context) {
        val root = familyRoot(ctx, VivoFlashSpec.FAMILY_FLASH)
        val marker = File(root, SEEDED_MARKER)
        val pRoot = presetsRoot(ctx, VivoFlashSpec.FAMILY_FLASH)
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
                    area = VivoLiquidSpec.AREA_FULL,
                    pattern = VivoFlashSpec.DEFAULT_PATTERN,
                    photoFile = null,
                    subjectFile = null,
                    paintFile = null,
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

    fun list(ctx: Context, order: List<String> = emptyList()): List<VivoFlashPreset> {
        ensureSeeded(ctx)
        val dirs = presetsRoot(ctx, VivoFlashSpec.FAMILY_FLASH).listFiles()?.filter { it.isDirectory }.orEmpty()
        val parsed = dirs.mapNotNull { dir -> readFlashPreset(dir) }
        val rank = order.withIndex().associate { (i, id) -> id to i }
        return parsed.sortedWith(
            compareBy<VivoFlashPreset> { rank[it.id] ?: Int.MAX_VALUE }
                .thenByDescending { it.createdAt },
        )
    }

    fun get(ctx: Context, id: String): VivoFlashPreset? {
        if (id.isEmpty()) return null
        return readFlashPreset(presetDir(ctx, VivoFlashSpec.FAMILY_FLASH, id))
    }

    fun createDraftPreset(style: Int = 1): VivoFlashPreset {
        val now = System.currentTimeMillis()
        val id = "vf_${now}_${UUID.randomUUID().toString().take(6)}"
        return VivoFlashPreset(
            id = id,
            style = VivoFlashSpec.normalizeStyle(style),
            area = VivoLiquidSpec.AREA_FULL,
            pattern = VivoFlashSpec.DEFAULT_PATTERN,
            photoFile = null,
            subjectFile = null,
            paintFile = null,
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

    /** 将草稿目录中被引用的新文件原子提正、写入 `meta.json`，提交后再精确清理失去引用的旧文件与草稿目录。 */
    fun commitPresetDraftAndSave(ctx: Context, preset: VivoFlashPreset): VivoFlashPreset {
        val app = ctx.applicationContext
        val dir = presetDir(app, VivoFlashSpec.FAMILY_FLASH, preset.id).apply { mkdirs() }
        val promotedPhoto = promoteDraftFile(dir, preset.photoFile)
        val promotedSubject = promoteDraftFile(dir, preset.subjectFile)
        val promotedPaint = promoteDraftFile(dir, preset.paintFile)
        val committed = savePreset(
            app,
            preset.copy(
                photoFile = promotedPhoto,
                subjectFile = promotedSubject,
                paintFile = promotedPaint,
            ),
        )
        val keep = setOfNotNull(committed.photoFile, committed.subjectFile, committed.paintFile)
        pruneUnreferencedMedia(dir, keep)
        discardDraft(app, VivoFlashSpec.FAMILY_FLASH, preset.id)
        return committed
    }

    fun savePreset(ctx: Context, preset: VivoFlashPreset): VivoFlashPreset {
        val dir = presetDir(ctx, VivoFlashSpec.FAMILY_FLASH, preset.id).apply { mkdirs() }
        val updated = preset.copy(
            style = VivoFlashSpec.normalizeStyle(preset.style),
            area = VivoLiquidSpec.normalizeArea(preset.area, VivoLiquidSpec.AREA_FULL),
            pattern = VivoFlashSpec.normalizePattern(preset.pattern),
            cropX = preset.cropX.coerceIn(0f, 1f),
            cropY = preset.cropY.coerceIn(0f, 1f),
            cropZoom = preset.cropZoom.coerceIn(1f, 8f),
            sensitivity = preset.sensitivity.coerceIn(VivoFlashSpec.SENSITIVITY_MIN, VivoFlashSpec.SENSITIVITY_MAX),
            applyScope = VivoFlashSpec.normalizeApplyScope(preset.applyScope),
            texStyle = VivoFlashSpec.normalizeTexStyle(preset.texStyle),
            texScope = VivoFlashSpec.normalizeTexScope(preset.texScope),
            updatedAt = System.currentTimeMillis(),
        )
        val json = JSONObject()
            .put("id", updated.id)
            .put("style", updated.style)
            .put("area", updated.area)
            .put("pattern", updated.pattern)
            .put("photoFile", updated.photoFile.orEmpty())
            .put("subjectFile", updated.subjectFile.orEmpty())
            .put("paintFile", updated.paintFile.orEmpty())
            .put("cropX", updated.cropX.toDouble())
            .put("cropY", updated.cropY.toDouble())
            .put("cropZoom", updated.cropZoom.toDouble())
            .put("sensitivity", updated.sensitivity)
            .put("wallpaperZoom", updated.wallpaperZoom)
            .put("aodAnimation", updated.aodAnimation)
            .put("applyScope", updated.applyScope)
            .put("texStyle", updated.texStyle)
            .put("texScope", updated.texScope)
            .put("createdAt", updated.createdAt)
            .put("updatedAt", updated.updatedAt)
        writeAtomicText(File(dir, META_NAME), json.toString())
        return updated
    }

    fun importPhoto(ctx: Context, presetId: String, uri: Uri, toDraft: Boolean = false): String? =
        importPhotoForFamily(ctx, VivoFlashSpec.FAMILY_FLASH, presetId, uri, toDraft)

    fun photoFileOf(ctx: Context, preset: VivoFlashPreset): File? =
        namedFileOf(ctx, VivoFlashSpec.FAMILY_FLASH, preset.id, preset.photoFile)

    fun coverFileOf(ctx: Context, preset: VivoFlashPreset): File? =
        photoFileOf(ctx, preset) ?: VivoFlashSpec.defaultCoverFile(ctx)

    fun deletePreset(ctx: Context, id: String) {
        runCatching { presetDir(ctx, VivoFlashSpec.FAMILY_FLASH, id).deleteRecursively() }
    }

    fun deleteAllPresets(ctx: Context): Int = deleteAllForFamily(ctx, VivoFlashSpec.FAMILY_FLASH)

    // ───────────────────────────── 液态壁纸预设 ─────────────────────────────

    fun ensureLiquidSeeded(ctx: Context) {
        val root = familyRoot(ctx, VivoFlashSpec.FAMILY_LIQUID)
        val marker = File(root, SEEDED_MARKER)
        val pRoot = presetsRoot(ctx, VivoFlashSpec.FAMILY_LIQUID)
        if (marker.isFile) return
        root.mkdirs()
        pRoot.mkdirs()
        val existing = pRoot.listFiles()?.any { it.isDirectory && File(it, META_NAME).isFile } == true
        if (!existing) {
            val now = System.currentTimeMillis()
            saveLiquidPreset(
                ctx,
                VivoLiquidPreset(
                    id = VivoLiquidSpec.DEFAULT_PRESET_ID,
                    style = 1,
                    area = VivoLiquidSpec.AREA_SUBJECT,
                    refraction = 1,
                    photoFile = null,
                    subjectFile = null,
                    paintFile = null,
                    depthSubjectFile = null,
                    depthEnabled = false,
                    cropX = 0.5f,
                    cropY = 0.5f,
                    cropZoom = 1f,
                    sensitivity = 0,
                    liquidAutoMotion = false,
                    wallpaperZoom = true,
                    aodAnimation = true,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }
        runCatching { marker.writeText("1") }
    }

    fun listLiquid(ctx: Context, order: List<String> = emptyList()): List<VivoLiquidPreset> {
        ensureLiquidSeeded(ctx)
        val dirs = presetsRoot(ctx, VivoFlashSpec.FAMILY_LIQUID).listFiles()?.filter { it.isDirectory }.orEmpty()
        val parsed = dirs.mapNotNull { dir -> readLiquidPreset(dir) }
        val rank = order.withIndex().associate { (i, id) -> id to i }
        return parsed.sortedWith(
            compareBy<VivoLiquidPreset> { rank[it.id] ?: Int.MAX_VALUE }
                .thenByDescending { it.createdAt },
        )
    }

    fun getLiquid(ctx: Context, id: String): VivoLiquidPreset? {
        if (id.isEmpty()) return null
        return readLiquidPreset(presetDir(ctx, VivoFlashSpec.FAMILY_LIQUID, id))
    }

    fun createDraftLiquidPreset(style: Int = 1): VivoLiquidPreset {
        val now = System.currentTimeMillis()
        val id = "vl_${now}_${UUID.randomUUID().toString().take(6)}"
        return VivoLiquidPreset(
            id = id,
            style = VivoLiquidSpec.normalizeStyle(style),
            area = VivoLiquidSpec.AREA_SUBJECT,
            refraction = 1,
            photoFile = null,
            subjectFile = null,
            paintFile = null,
            depthSubjectFile = null,
            depthEnabled = false,
            cropX = 0.5f,
            cropY = 0.5f,
            cropZoom = 1f,
            sensitivity = 0,
            liquidAutoMotion = false,
            wallpaperZoom = true,
            aodAnimation = true,
            createdAt = now,
            updatedAt = now,
        )
    }

    /** 将液态草稿目录中被引用的新文件原子提正、写入 `meta.json`，提交后再精确清理失去引用的旧文件与草稿目录。 */
    fun commitLiquidDraftAndSave(ctx: Context, preset: VivoLiquidPreset): VivoLiquidPreset {
        val app = ctx.applicationContext
        val dir = presetDir(app, VivoFlashSpec.FAMILY_LIQUID, preset.id).apply { mkdirs() }
        val promotedPhoto = promoteDraftFile(dir, preset.photoFile)
        val promotedSubject = promoteDraftFile(dir, preset.subjectFile)
        val promotedPaint = promoteDraftFile(dir, preset.paintFile)
        val promotedDepth = promoteDraftFile(dir, preset.depthSubjectFile)
        val effectiveDepthEnabled = preset.depthEnabled && !promotedDepth.isNullOrEmpty()
        val committed = saveLiquidPreset(
            app,
            preset.copy(
                photoFile = promotedPhoto,
                subjectFile = promotedSubject,
                paintFile = promotedPaint,
                depthSubjectFile = promotedDepth,
                depthEnabled = effectiveDepthEnabled,
            ),
        )
        val keep = setOfNotNull(
            committed.photoFile,
            committed.subjectFile,
            committed.paintFile,
            committed.depthSubjectFile,
        )
        pruneUnreferencedMedia(dir, keep)
        discardDraft(app, VivoFlashSpec.FAMILY_LIQUID, preset.id)
        return committed
    }

    fun saveLiquidPreset(ctx: Context, preset: VivoLiquidPreset): VivoLiquidPreset {
        val dir = presetDir(ctx, VivoFlashSpec.FAMILY_LIQUID, preset.id).apply { mkdirs() }
        val effectiveDepthEnabled = preset.depthEnabled && !preset.depthSubjectFile.isNullOrEmpty()
        val updated = preset.copy(
            style = VivoLiquidSpec.normalizeStyle(preset.style),
            area = VivoLiquidSpec.normalizeArea(preset.area, VivoLiquidSpec.AREA_SUBJECT),
            refraction = VivoLiquidSpec.normalizeRefraction(preset.refraction),
            depthEnabled = effectiveDepthEnabled,
            cropX = preset.cropX.coerceIn(0f, 1f),
            cropY = preset.cropY.coerceIn(0f, 1f),
            cropZoom = preset.cropZoom.coerceIn(1f, 8f),
            sensitivity = preset.sensitivity.coerceIn(VivoFlashSpec.SENSITIVITY_MIN, VivoFlashSpec.SENSITIVITY_MAX),
            applyScope = VivoFlashSpec.normalizeApplyScope(preset.applyScope),
            texStyle = VivoFlashSpec.normalizeTexStyle(preset.texStyle),
            texScope = VivoFlashSpec.normalizeTexScope(preset.texScope),
            updatedAt = System.currentTimeMillis(),
        )
        val json = JSONObject()
            .put("id", updated.id)
            .put("style", updated.style)
            .put("area", updated.area)
            .put("refraction", updated.refraction)
            .put("photoFile", updated.photoFile.orEmpty())
            .put("subjectFile", updated.subjectFile.orEmpty())
            .put("paintFile", updated.paintFile.orEmpty())
            .put("depthSubjectFile", updated.depthSubjectFile.orEmpty())
            .put("depthEnabled", updated.depthEnabled)
            .put("cropX", updated.cropX.toDouble())
            .put("cropY", updated.cropY.toDouble())
            .put("cropZoom", updated.cropZoom.toDouble())
            .put("sensitivity", updated.sensitivity)
            .put("liquidAutoMotion", updated.liquidAutoMotion)
            .put("wallpaperZoom", updated.wallpaperZoom)
            .put("aodAnimation", updated.aodAnimation)
            .put("applyScope", updated.applyScope)
            .put("texStyle", updated.texStyle)
            .put("texScope", updated.texScope)
            .put("createdAt", updated.createdAt)
            .put("updatedAt", updated.updatedAt)
        writeAtomicText(File(dir, META_NAME), json.toString())
        return updated
    }

    fun importLiquidPhoto(ctx: Context, presetId: String, uri: Uri, toDraft: Boolean = false): String? =
        importPhotoForFamily(ctx, VivoFlashSpec.FAMILY_LIQUID, presetId, uri, toDraft)

    fun liquidPhotoFileOf(ctx: Context, preset: VivoLiquidPreset): File? =
        namedFileOf(ctx, VivoFlashSpec.FAMILY_LIQUID, preset.id, preset.photoFile)

    fun liquidCoverFileOf(ctx: Context, preset: VivoLiquidPreset): File? =
        liquidPhotoFileOf(ctx, preset) ?: VivoLiquidSpec.defaultCoverFile(ctx)

    fun deleteLiquidPreset(ctx: Context, id: String) {
        runCatching { presetDir(ctx, VivoFlashSpec.FAMILY_LIQUID, id).deleteRecursively() }
    }

    fun deleteAllLiquidPresets(ctx: Context): Int = deleteAllForFamily(ctx, VivoFlashSpec.FAMILY_LIQUID)

    // ───────────────────────────── 共享照片、草稿与蒙版存储 ─────────────────────────────

    fun namedFileOf(ctx: Context, family: Int, presetId: String, fileName: String?): File? {
        val raw = fileName?.takeIf { it.isNotEmpty() } ?: return null
        if (raw.contains("..")) return null
        val file = if (raw.startsWith(DRAFT_PREFIX)) {
            val leaf = raw.removePrefix(DRAFT_PREFIX)
            if (leaf.isEmpty() || leaf.contains('/') || leaf.contains('\\')) return null
            File(draftDir(ctx, family, presetId), leaf)
        } else {
            if (raw.contains('/') || raw.contains('\\')) return null
            File(presetDir(ctx, family, presetId), raw)
        }
        return file.takeIf { it.isFile && it.length() > 0L }
    }

    /** 清理指定预设未提交的草稿目录，绝不动已提交预设文件。 */
    fun discardDraft(ctx: Context, family: Int, presetId: String) {
        if (presetId.isEmpty()) return
        runCatching { draftDir(ctx, family, presetId).deleteRecursively() }
    }

    /** 删除单条过期草稿文件（如过期 AICR 任务产物），绝不删除正式文件。 */
    fun deleteDraftFile(ctx: Context, family: Int, presetId: String, draftRelName: String?) {
        val raw = draftRelName?.takeIf { it.startsWith(DRAFT_PREFIX) } ?: return
        val f = namedFileOf(ctx, family, presetId, raw) ?: return
        runCatching { f.delete() }
    }

    private fun promoteDraftFile(presetRoot: File, name: String?): String? {
        if (name.isNullOrEmpty()) return null
        if (!name.startsWith(DRAFT_PREFIX)) {
            return name.takeIf { File(presetRoot, it).isFile }
        }
        val leaf = name.removePrefix(DRAFT_PREFIX)
        if (leaf.isEmpty() || leaf.contains('/') || leaf.contains('\\') || leaf.contains("..")) return null
        val src = File(File(presetRoot, DIR_DRAFT), leaf)
        if (!src.isFile || src.length() <= 0L) return null
        val dst = File(presetRoot, leaf)
        if (!src.renameTo(dst)) {
            src.copyTo(dst, overwrite = true)
            src.delete()
        }
        return leaf.takeIf { dst.isFile && dst.length() > 0L }
    }

    private fun pruneUnreferencedMedia(dir: File, keep: Set<String>) {
        dir.listFiles()?.forEach { f ->
            if (!f.isFile) return@forEach
            val n = f.name
            val managed = n.startsWith("photo_") ||
                n.startsWith("subject_") ||
                n.startsWith("paint_") ||
                n.startsWith("depth_subject_")
            if (managed && n !in keep) {
                runCatching { f.delete() }
            }
        }
    }

    /** 获取预设当前使用的壁纸原图文件（自选照片/草稿图或解包后的官方默认壁纸），供 AICR 与蒙版编辑器共用。 */
    fun resolvePhotoFile(ctx: Context, family: Int, presetId: String, photoFile: String?): File? {
        val custom = namedFileOf(ctx, family, presetId, photoFile)
        if (custom != null) return custom
        return if (family == VivoFlashSpec.FAMILY_LIQUID) {
            VivoLiquidSpec.defaultCoverFile(ctx)
        } else {
            VivoFlashSpec.defaultCoverFile(ctx)
        }
    }

    /** 保存主体蒙版 (`subject_*.png`) 或涂抹蒙版 (`paint_*.png`) 到预设目录或草稿目录。 */
    fun saveMaskBitmap(
        ctx: Context,
        family: Int,
        presetId: String,
        isPaint: Boolean,
        bitmap: Bitmap,
        toDraft: Boolean = false,
    ): String? = runCatching {
        val dir = if (toDraft) {
            draftDir(ctx.applicationContext, family, presetId).apply { mkdirs() }
        } else {
            presetDir(ctx.applicationContext, family, presetId).apply { mkdirs() }
        }
        val prefix = if (isPaint) "paint_" else "subject_"
        val fileName = "$prefix${System.currentTimeMillis()}.png"
        val outFile = File(dir, fileName)
        val tmp = File.createTempFile("mask_", ".tmp", dir)
        try {
            FileOutputStream(tmp).use { fos ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)) { "PNG 编码失败" }
                fos.fd.sync()
            }
            if (!tmp.renameTo(outFile)) {
                tmp.copyTo(outFile, overwrite = true)
                tmp.delete()
            }
            if (!toDraft) {
                dir.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.startsWith(prefix) && f.name != fileName) {
                        runCatching { f.delete() }
                    }
                }
            }
            if (toDraft) "$DRAFT_PREFIX$fileName" else fileName
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }.onFailure {
        Log.e(TAG, "saveMaskBitmap failed", it)
    }.getOrNull()

    /** 保存液态壁纸锁屏景深 RGBA 前景主体图 (`depth_subject_*.png`) 到预设目录或草稿目录。 */
    fun saveDepthSubjectBitmap(
        ctx: Context,
        presetId: String,
        bitmap: Bitmap,
        toDraft: Boolean = false,
    ): String? = runCatching {
        val dir = if (toDraft) {
            draftDir(ctx.applicationContext, VivoFlashSpec.FAMILY_LIQUID, presetId).apply { mkdirs() }
        } else {
            presetDir(ctx.applicationContext, VivoFlashSpec.FAMILY_LIQUID, presetId).apply { mkdirs() }
        }
        val prefix = "depth_subject_"
        val fileName = "$prefix${System.currentTimeMillis()}.png"
        val outFile = File(dir, fileName)
        val tmp = File.createTempFile("depth_", ".tmp", dir)
        try {
            FileOutputStream(tmp).use { fos ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)) { "PNG 编码失败" }
                fos.fd.sync()
            }
            if (!tmp.renameTo(outFile)) {
                tmp.copyTo(outFile, overwrite = true)
                tmp.delete()
            }
            if (!toDraft) {
                dir.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.startsWith(prefix) && f.name != fileName) {
                        runCatching { f.delete() }
                    }
                }
            }
            if (toDraft) "$DRAFT_PREFIX$fileName" else fileName
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }.onFailure {
        Log.e(TAG, "saveDepthSubjectBitmap failed", it)
    }.getOrNull()

    /** 删除指定液态预设目录下的锁屏景深主体文件。 */
    fun deleteDepthSubjectFiles(ctx: Context, presetId: String) {
        runCatching {
            val dir = presetDir(ctx.applicationContext, VivoFlashSpec.FAMILY_LIQUID, presetId)
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("depth_subject_")) {
                    runCatching { f.delete() }
                }
            }
        }
    }

    /**
     * 为蒙版编辑器加载官方内置壁纸的默认蒙版（从 `assets/vivo/runtime/textures.zip` 读取，无需先初始化 GL 引擎）。
     */
    fun loadFactoryMaskBitmap(ctx: Context, family: Int, isPaint: Boolean): Bitmap? = runCatching {
        val entryName = when {
            family == VivoFlashSpec.FAMILY_LIQUID && !isPaint -> "assets/vivo/default/liquid-mask.png"
            family == VivoFlashSpec.FAMILY_FLASH && !isPaint -> "assets/vivo/default/flash-mask.png"
            family == VivoFlashSpec.FAMILY_FLASH && isPaint -> "assets/vivo/default/flash-doodle.png"
            else -> return@runCatching null
        }
        var decoded: Bitmap? = null
        ctx.applicationContext.assets.open("vivo/runtime/textures.zip").use { raw ->
            ZipInputStream(raw).use { zin ->
                var e = zin.nextEntry
                while (e != null) {
                    if (e.name == entryName) {
                        decoded = BitmapFactory.decodeStream(zin)
                        break
                    }
                    zin.closeEntry()
                    e = zin.nextEntry
                }
            }
        }
        val bmp = decoded ?: return@runCatching null
        if (entryName.endsWith("flash-doodle.png") && bmp.width == 1080 && bmp.height == 3600) {
            val cropped = Bitmap.createBitmap(bmp, 0, 1200, 1080, 2400)
            bmp.recycle()
            return@runCatching cropped
        }
        bmp
    }.getOrNull()

    private fun importPhotoForFamily(
        ctx: Context,
        family: Int,
        presetId: String,
        uri: Uri,
        toDraft: Boolean,
    ): String? = runCatching {
        val app = ctx.applicationContext
        val dir = if (toDraft) {
            draftDir(app, family, presetId).apply { mkdirs() }
        } else {
            presetDir(app, family, presetId).apply { mkdirs() }
        }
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
        val tmp = File.createTempFile("photo_", ".tmp", dir)
        try {
            FileOutputStream(tmp).use { fos ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 94, fos)) { "JPEG 编码失败" }
                fos.fd.sync()
            }
            if (!tmp.renameTo(outFile)) {
                tmp.copyTo(outFile, overwrite = true)
                tmp.delete()
            }
            if (!toDraft) {
                dir.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.startsWith("photo_") && f.name != fileName) {
                        runCatching { f.delete() }
                    }
                }
            }
            if (toDraft) "$DRAFT_PREFIX$fileName" else fileName
        } finally {
            bitmap.recycle()
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }.getOrNull()

    private fun deleteAllForFamily(ctx: Context, family: Int): Int {
        val dirs = presetsRoot(ctx, family).listFiles()?.filter { it.isDirectory }.orEmpty()
        var count = 0
        for (d in dirs) {
            if (runCatching { d.deleteRecursively() }.getOrDefault(false)) count++
        }
        return count
    }

    private fun writeAtomicText(dst: File, text: String) {
        val parent = dst.parentFile ?: throw IllegalStateException("目标目录无效")
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw IllegalStateException("无法创建目录: ${parent.absolutePath}")
        }
        val tmp = File.createTempFile(".${dst.name}.", ".tmp", parent)
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(text.toByteArray(StandardCharsets.UTF_8))
                fos.fd.sync()
            }
            if (!tmp.renameTo(dst)) {
                FileOutputStream(dst).use { fos ->
                    fos.write(text.toByteArray(StandardCharsets.UTF_8))
                    fos.fd.sync()
                }
                tmp.delete()
            }
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    // ───────────────────────────── 跨进程服务目标（串行化 + 独立临时文件原子写） ─────────────────────────────

    fun writeServiceTarget(ctx: Context, preset: VivoFlashPreset, aodBrightness: Float): Result<Unit> {
        val app = ctx.applicationContext
        val photoAbs = photoFileOf(app, preset)?.absolutePath.orEmpty()
        val subjectAbs = namedFileOf(app, VivoFlashSpec.FAMILY_FLASH, preset.id, preset.subjectFile)?.absolutePath.orEmpty()
        val paintAbs = namedFileOf(app, VivoFlashSpec.FAMILY_FLASH, preset.id, preset.paintFile)?.absolutePath.orEmpty()
        val safeBright = if (aodBrightness > 0.01f) aodBrightness.coerceIn(0.25f, 5f) else 0f
        val res = synchronized(targetLock) {
            runCatching {
                val now = System.currentTimeMillis()
                val gen = nextTargetGenLocked(app)
                val json = JSONObject()
                    .put("family", VivoFlashSpec.FAMILY_FLASH)
                    .put("presetId", preset.id)
                    .put("style", VivoFlashSpec.normalizeStyle(preset.style))
                    .put("area", VivoLiquidSpec.normalizeArea(preset.area, VivoLiquidSpec.AREA_FULL))
                    .put("refraction", 1)
                    .put("pattern", VivoFlashSpec.normalizePattern(preset.pattern))
                    .put("photoPath", photoAbs)
                    .put("subjectPath", subjectAbs)
                    .put("paintPath", paintAbs)
                    .put("depthSubjectPath", "")
                    .put("depthEnabled", false)
                    .put("cropX", preset.cropX.toDouble())
                    .put("cropY", preset.cropY.toDouble())
                    .put("cropZoom", preset.cropZoom.toDouble())
                    .put("sensitivity", preset.sensitivity)
                    .put("liquidAutoMotion", false)
                    .put("wallpaperZoom", preset.wallpaperZoom)
                    .put("aodAnimation", preset.aodAnimation)
                    .put("aodBrightness", safeBright.toDouble())
                    .put("applyScope", VivoFlashSpec.normalizeApplyScope(preset.applyScope))
                    .put("texStyle", VivoFlashSpec.normalizeTexStyle(preset.texStyle))
                    .put("texScope", VivoFlashSpec.normalizeTexScope(preset.texScope))
                    .put("stamp", now)
                    .put("targetGen", gen)
                writeAtomicText(targetFile(app), json.toString())
            }
        }
        if (res.isFailure) {
            Log.e(TAG, "writeServiceTarget failed", res.exceptionOrNull())
            return res
        }
        // 不再提前向 SystemUI 广播 aodActive=true；由实际承载锁屏的 `:vivo_wallpaper` Engine 就绪后发布。
        notifyServiceReload(app)
        return Result.success(Unit)
    }

    fun writeLiquidServiceTarget(ctx: Context, preset: VivoLiquidPreset, aodBrightness: Float): Result<Unit> {
        val app = ctx.applicationContext
        val photoAbs = liquidPhotoFileOf(app, preset)?.absolutePath.orEmpty()
        val subjectAbs = namedFileOf(app, VivoFlashSpec.FAMILY_LIQUID, preset.id, preset.subjectFile)?.absolutePath.orEmpty()
        val paintAbs = namedFileOf(app, VivoFlashSpec.FAMILY_LIQUID, preset.id, preset.paintFile)?.absolutePath.orEmpty()
        val depthAbs = namedFileOf(app, VivoFlashSpec.FAMILY_LIQUID, preset.id, preset.depthSubjectFile)?.absolutePath.orEmpty()
        val depthOn = preset.depthEnabled && depthAbs.isNotEmpty()
        val safeBright = if (aodBrightness > 0.01f) aodBrightness.coerceIn(0.25f, 5f) else 0f
        val res = synchronized(targetLock) {
            runCatching {
                val now = System.currentTimeMillis()
                val gen = nextTargetGenLocked(app)
                val json = JSONObject()
                    .put("family", VivoFlashSpec.FAMILY_LIQUID)
                    .put("presetId", preset.id)
                    .put("style", VivoLiquidSpec.normalizeStyle(preset.style))
                    .put("area", VivoLiquidSpec.normalizeArea(preset.area, VivoLiquidSpec.AREA_SUBJECT))
                    .put("refraction", VivoLiquidSpec.normalizeRefraction(preset.refraction))
                    .put("pattern", VivoFlashSpec.DEFAULT_PATTERN)
                    .put("photoPath", photoAbs)
                    .put("subjectPath", subjectAbs)
                    .put("paintPath", paintAbs)
                    .put("depthSubjectPath", depthAbs)
                    .put("depthEnabled", depthOn)
                    .put("cropX", preset.cropX.toDouble())
                    .put("cropY", preset.cropY.toDouble())
                    .put("cropZoom", preset.cropZoom.toDouble())
                    .put("sensitivity", preset.sensitivity)
                    .put("liquidAutoMotion", preset.liquidAutoMotion)
                    .put("wallpaperZoom", preset.wallpaperZoom)
                    .put("aodAnimation", preset.aodAnimation)
                    .put("aodBrightness", safeBright.toDouble())
                    .put("applyScope", VivoFlashSpec.normalizeApplyScope(preset.applyScope))
                    .put("texStyle", VivoFlashSpec.normalizeTexStyle(preset.texStyle))
                    .put("texScope", VivoFlashSpec.normalizeTexScope(preset.texScope))
                    .put("stamp", now)
                    .put("targetGen", gen)
                writeAtomicText(targetFile(app), json.toString())
            }
        }
        if (res.isFailure) {
            Log.e(TAG, "writeLiquidServiceTarget failed", res.exceptionOrNull())
            return res
        }
        notifyServiceReload(app)
        return Result.success(Unit)
    }

    /** 串行化更新当前运行目标的息屏亮度（校验家族与目标代际，写失败保留旧文件并中止广播）。 */
    fun updateActiveAodBrightness(ctx: Context, expectedFamily: Int, aodBrightness: Float): Boolean {
        val app = ctx.applicationContext
        val safeBright = if (aodBrightness > 0.01f) aodBrightness.coerceIn(0.25f, 5f) else 0f
        val ok = synchronized(targetLock) {
            val current = readServiceTargetLocked(app) ?: return@synchronized false
            if (current.family != expectedFamily) return@synchronized false
            val expectedGen = current.targetGen
            runCatching {
                val recheck = readServiceTargetLocked(app) ?: return@runCatching false
                if (recheck.family != expectedFamily || recheck.targetGen != expectedGen) return@runCatching false
                val now = System.currentTimeMillis()
                val nextGen = nextTargetGenLocked(app)
                val json = JSONObject()
                    .put("family", recheck.family)
                    .put("presetId", recheck.presetId)
                    .put("style", recheck.style)
                    .put("area", recheck.area)
                    .put("refraction", recheck.refraction)
                    .put("pattern", recheck.pattern)
                    .put("photoPath", recheck.photoPath)
                    .put("subjectPath", recheck.subjectPath)
                    .put("paintPath", recheck.paintPath)
                    .put("depthSubjectPath", recheck.depthSubjectPath)
                    .put("depthEnabled", recheck.depthEnabled)
                    .put("cropX", recheck.cropX.toDouble())
                    .put("cropY", recheck.cropY.toDouble())
                    .put("cropZoom", recheck.cropZoom.toDouble())
                    .put("sensitivity", recheck.sensitivity)
                    .put("liquidAutoMotion", recheck.liquidAutoMotion)
                    .put("wallpaperZoom", recheck.wallpaperZoom)
                    .put("aodAnimation", recheck.aodAnimation)
                    .put("aodBrightness", safeBright.toDouble())
                    .put("applyScope", recheck.applyScope)
                    .put("texStyle", recheck.texStyle)
                    .put("texScope", recheck.texScope)
                    .put("stamp", now)
                    .put("targetGen", nextGen)
                writeAtomicText(targetFile(app), json.toString())
                true
            }.onFailure {
                Log.e(TAG, "updateActiveAodBrightness failed", it)
            }.getOrDefault(false)
        }
        if (ok) {
            notifyServiceReload(app)
        }
        return ok
    }

    private fun nextTargetGenLocked(app: Context): Long {
        val diskGen = readServiceTargetLocked(app)?.targetGen ?: 0L
        val candidate = maxOf(System.currentTimeMillis(), diskGen + 1L)
        return localTargetGen.updateAndGet { prev -> maxOf(prev + 1L, candidate) }
    }

    fun clearServiceTarget(ctx: Context) {
        val app = ctx.applicationContext
        val gen = synchronized(targetLock) {
            val nextGen = nextTargetGenLocked(app)
            runCatching {
                targetFile(app).delete()
            }
            nextGen
        }
        notifySystemUiAodConfig(app, active = false, aodBrightness = 0f, processGen = gen, seq = 1L)
        notifySystemUiTouchMap(app, map = null, revision = gen, processGen = gen, seq = 1L)
        notifySystemUiDesktopTap(app, suppress = false, downTime = 0L, eventTime = 0L, tapSeq = 0L, processGen = gen, seq = 1L)
        notifySystemUiLiquidDepth(app, active = false, processGen = gen, seq = 1L)
    }

    fun readServiceTarget(ctx: Context): VivoServiceTarget? = synchronized(targetLock) {
        readServiceTargetLocked(ctx)
    }

    private fun readServiceTargetLocked(ctx: Context): VivoServiceTarget? = runCatching {
        val f = targetFile(ctx)
        if (!f.isFile) return null
        val j = JSONObject(f.readText())
        val fam = j.optInt("family", VivoFlashSpec.FAMILY_FLASH)
        val defaultArea = if (fam == VivoFlashSpec.FAMILY_LIQUID) {
            VivoLiquidSpec.AREA_SUBJECT
        } else {
            VivoLiquidSpec.AREA_FULL
        }
        val normStyle = if (fam == VivoFlashSpec.FAMILY_LIQUID) {
            VivoLiquidSpec.normalizeStyle(j.optInt("style", 1))
        } else {
            VivoFlashSpec.normalizeStyle(j.optInt("style", 1))
        }
        val depthPath = j.optString("depthSubjectPath", "")
        val depthEnabled = if (j.has("depthEnabled")) {
            j.optBoolean("depthEnabled", false) && depthPath.isNotEmpty()
        } else {
            depthPath.isNotEmpty()
        }
        VivoServiceTarget(
            family = fam,
            presetId = j.optString(
                "presetId",
                if (fam == VivoFlashSpec.FAMILY_LIQUID) VivoLiquidSpec.DEFAULT_PRESET_ID else VivoFlashSpec.DEFAULT_PRESET_ID,
            ),
            style = normStyle,
            area = VivoLiquidSpec.normalizeArea(j.optInt("area", defaultArea), defaultArea),
            refraction = VivoLiquidSpec.normalizeRefraction(j.optInt("refraction", 1)),
            pattern = VivoFlashSpec.normalizePattern(j.optString("pattern", VivoFlashSpec.DEFAULT_PATTERN)),
            photoPath = j.optString("photoPath", ""),
            subjectPath = j.optString("subjectPath", ""),
            paintPath = j.optString("paintPath", ""),
            depthSubjectPath = depthPath,
            depthEnabled = depthEnabled,
            cropX = j.optDouble("cropX", 0.5).toFloat().coerceIn(0f, 1f),
            cropY = j.optDouble("cropY", 0.5).toFloat().coerceIn(0f, 1f),
            cropZoom = j.optDouble("cropZoom", 1.0).toFloat().coerceIn(1f, 8f),
            sensitivity = j.optInt("sensitivity", 0)
                .coerceIn(VivoFlashSpec.SENSITIVITY_MIN, VivoFlashSpec.SENSITIVITY_MAX),
            liquidAutoMotion = j.optBoolean("liquidAutoMotion", false),
            wallpaperZoom = j.optBoolean("wallpaperZoom", true),
            aodAnimation = j.optBoolean("aodAnimation", true),
            aodBrightness = j.optDouble("aodBrightness", 0.0).toFloat().coerceIn(0f, 5f),
            applyScope = VivoFlashSpec.normalizeApplyScope(j.optInt("applyScope", VivoFlashSpec.APPLY_SCOPE_BOTH)),
            texStyle = VivoFlashSpec.normalizeTexStyle(j.optInt("texStyle", VivoFlashSpec.TEX_STYLE_NONE)),
            texScope = VivoFlashSpec.normalizeTexScope(j.optInt("texScope", VivoFlashSpec.TEX_SCOPE_DESKTOP)),
            stamp = j.optLong("stamp", f.lastModified()),
            targetGen = j.optLong("targetGen", f.lastModified()),
        )
    }.getOrNull()

    fun targetStamp(ctx: Context): Long = synchronized(targetLock) {
        val f = targetFile(ctx)
        val gen = readServiceTargetLocked(ctx)?.targetGen ?: 0L
        if (gen > 0L) gen else runCatching { f.lastModified() }.getOrDefault(0L)
    }

    fun isFlashTarget(ctx: Context): Boolean {
        val t = readServiceTarget(ctx)
        return t == null || t.family == VivoFlashSpec.FAMILY_FLASH
    }

    fun isLiquidTarget(ctx: Context): Boolean {
        val t = readServiceTarget(ctx)
        return t != null && t.family == VivoFlashSpec.FAMILY_LIQUID
    }

    fun activeCoverFile(ctx: Context): File? {
        val target = readServiceTarget(ctx)
        if (target != null && target.photoPath.isNotEmpty()) {
            val f = File(target.photoPath)
            if (f.isFile && f.length() > 0L) return f
        }
        if (target?.family == VivoFlashSpec.FAMILY_LIQUID) {
            val preset = getLiquid(ctx, target.presetId)
            if (preset != null) return liquidCoverFileOf(ctx, preset)
            return VivoLiquidSpec.defaultCoverFile(ctx)
        }
        val preset = target?.let { get(ctx, it.presetId) }
        if (preset != null) return coverFileOf(ctx, preset)
        return VivoFlashSpec.defaultCoverFile(ctx)
    }

    // ───────────────────────────── 受签名权限保护的跨进程控制广播 ─────────────────────────────

    /**
     * 按目标包解析 `sendBroadcast(..., receiverPermission)` 的接收方权限：
     * - 发往 `com.android.systemui`：`receiverPermission` 必须为 `null`！
     *   在 Android 14–17 部分机型（如 HyperOS 4 独立 UID `10231`）上，SystemUI 不跑在 `UID 1000`
     *   且不持有模块自定义签名权限 `PERM_VIVO_BRIDGE`，传 `PERM_VIVO_BRIDGE` 会被 AMS 静默丢弃；
     *   安全性由 `intent.setPackage("com.android.systemui")` + SystemUI 侧 `registerReceiver(..., PERM_VIVO_BRIDGE, ...)`
     *   + API 34+ `BroadcastOptions.setShareIdentityEnabled(true)` & `sentFromPackage` 校验共同保障。
     * - 发往模块自身包（App → `:vivo_wallpaper` 或 SystemUI → 模块 App）：保留 `PERM_VIVO_BRIDGE`。
     */
    internal fun resolveBridgeReceiverPermission(
        targetPackage: String?,
        modulePackage: String = BuildConfig.APPLICATION_ID,
    ): String? = when (targetPackage) {
        "com.android.systemui" -> null
        modulePackage -> PERM_VIVO_BRIDGE
        else -> PERM_VIVO_BRIDGE
    }

    /** 发送跨进程桥接广播，在 API 34+ 显式共享发送方身份以配合接收端 `sentFromPackage/sentFromUid` 校验。 */
    fun sendBridgeBroadcast(ctx: Context, intent: Intent) {
        val app = ctx.applicationContext ?: ctx
        val receiverPermission = resolveBridgeReceiverPermission(intent.`package`, BuildConfig.APPLICATION_ID)
        if (Build.VERSION.SDK_INT >= 34) {
            val opts = BroadcastOptions.makeBasic()
                .setShareIdentityEnabled(true)
                .toBundle()
            app.sendBroadcast(intent, receiverPermission, opts)
        } else {
            app.sendBroadcast(intent, receiverPermission)
        }
    }

    fun notifyServiceReload(ctx: Context) {
        val app = ctx.applicationContext
        runCatching {
            sendBridgeBroadcast(
                app,
                Intent(ACTION_VIVO_RELOAD)
                    .setPackage(app.packageName)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
            )
        }
    }

    fun requestSystemUiCoexistState(ctx: Context) {
        val app = ctx.applicationContext
        runCatching {
            sendBridgeBroadcast(
                app,
                Intent(ACTION_VIVO_COEXIST_QUERY)
                    .setPackage("com.android.systemui")
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
            )
        }
    }

    fun notifySystemUiAodConfig(
        ctx: Context,
        active: Boolean,
        aodBrightness: Float,
        processGen: Long,
        seq: Long,
    ) {
        val app = ctx.applicationContext
        runCatching {
            sendBridgeBroadcast(
                app,
                Intent(ACTION_VIVO_AOD_CONFIG)
                    .setPackage("com.android.systemui")
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra(EXTRA_VIVO_AOD_ACTIVE, active)
                    .putExtra(EXTRA_VIVO_AOD_BRIGHTNESS, aodBrightness)
                    .putExtra(EXTRA_PROCESS_GEN, processGen)
                    .putExtra(EXTRA_SNAPSHOT_SEQ, seq),
            )
        }
    }

    fun notifySystemUiTouchMap(
        ctx: Context,
        map: VivoLiquidTouchMap?,
        revision: Long,
        processGen: Long,
        seq: Long,
    ) {
        val app = ctx.applicationContext
        runCatching {
            val intent = Intent(ACTION_VIVO_LIQUID_TOUCH_MAP)
                .setPackage("com.android.systemui")
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(EXTRA_LIQUID_ACTIVE, map != null)
                .putExtra(EXTRA_LIQUID_REVISION, revision)
                .putExtra(EXTRA_PROCESS_GEN, processGen)
                .putExtra(EXTRA_SNAPSHOT_SEQ, seq)
            if (map != null) {
                intent.putExtra(EXTRA_LIQUID_TOUCH_MAP, map.toBundle())
            }
            sendBridgeBroadcast(app, intent)
        }
    }

    fun notifySystemUiDesktopTap(
        ctx: Context,
        suppress: Boolean,
        downTime: Long,
        eventTime: Long,
        tapSeq: Long,
        processGen: Long,
        seq: Long,
    ) {
        val app = ctx.applicationContext
        runCatching {
            sendBridgeBroadcast(
                app,
                Intent(ACTION_VIVO_LIQUID_DESKTOP_TAP)
                    .setPackage("com.android.systemui")
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra(EXTRA_DESKTOP_SUPPRESS, suppress)
                    .putExtra(EXTRA_TAP_DOWN_TIME, downTime)
                    .putExtra(EXTRA_TAP_EVENT_TIME, eventTime)
                    .putExtra(EXTRA_DESKTOP_TAP_SEQ, tapSeq)
                    .putExtra(EXTRA_PROCESS_GEN, processGen)
                    .putExtra(EXTRA_SNAPSHOT_SEQ, seq),
            )
        }
    }

    fun notifySystemUiLiquidDepth(
        ctx: Context,
        active: Boolean,
        presetId: String = "",
        stamp: Long = 0L,
        area: Int = VivoLiquidSpec.AREA_SUBJECT,
        cropX: Float = 0.5f,
        cropY: Float = 0.5f,
        cropZoom: Float = 1f,
        wallpaperZoom: Boolean = true,
        animating: Boolean = false,
        processGen: Long = 0L,
        seq: Long = 0L,
    ) {
        val app = ctx.applicationContext
        runCatching {
            sendBridgeBroadcast(
                app,
                Intent(ACTION_VIVO_LIQUID_DEPTH_STATE)
                    .setPackage("com.android.systemui")
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra(EXTRA_DEPTH_ACTIVE, active)
                    .putExtra(EXTRA_DEPTH_PRESET_ID, presetId)
                    .putExtra(EXTRA_DEPTH_STAMP, stamp)
                    .putExtra(EXTRA_DEPTH_AREA, area)
                    .putExtra(EXTRA_DEPTH_CROP_X, cropX)
                    .putExtra(EXTRA_DEPTH_CROP_Y, cropY)
                    .putExtra(EXTRA_DEPTH_CROP_ZOOM, cropZoom)
                    .putExtra(EXTRA_DEPTH_WALLPAPER_ZOOM, wallpaperZoom)
                    .putExtra(EXTRA_DEPTH_ANIMATING, animating)
                    .putExtra(EXTRA_PROCESS_GEN, processGen)
                    .putExtra(EXTRA_SNAPSHOT_SEQ, seq),
            )
        }
    }

    private fun readFlashPreset(dir: File): VivoFlashPreset? = runCatching {
        val meta = File(dir, META_NAME)
        if (!meta.isFile) return null
        val j = JSONObject(meta.readText())
        val id = j.optString("id", dir.name).ifEmpty { dir.name }
        val photo = j.optString("photoFile", "").takeIf { it.isNotEmpty() && File(dir, it).isFile }
        val subject = j.optString("subjectFile", "").takeIf { it.isNotEmpty() && File(dir, it).isFile }
        val paint = j.optString("paintFile", "").takeIf { it.isNotEmpty() && File(dir, it).isFile }
        VivoFlashPreset(
            id = id,
            style = VivoFlashSpec.normalizeStyle(j.optInt("style", 1)),
            area = VivoLiquidSpec.normalizeArea(j.optInt("area", VivoLiquidSpec.AREA_FULL), VivoLiquidSpec.AREA_FULL),
            pattern = VivoFlashSpec.normalizePattern(j.optString("pattern", VivoFlashSpec.DEFAULT_PATTERN)),
            photoFile = photo,
            subjectFile = subject,
            paintFile = paint,
            cropX = j.optDouble("cropX", 0.5).toFloat().coerceIn(0f, 1f),
            cropY = j.optDouble("cropY", 0.5).toFloat().coerceIn(0f, 1f),
            cropZoom = j.optDouble("cropZoom", 1.0).toFloat().coerceIn(1f, 8f),
            sensitivity = j.optInt("sensitivity", 0)
                .coerceIn(VivoFlashSpec.SENSITIVITY_MIN, VivoFlashSpec.SENSITIVITY_MAX),
            wallpaperZoom = j.optBoolean("wallpaperZoom", true),
            aodAnimation = j.optBoolean("aodAnimation", true),
            applyScope = VivoFlashSpec.normalizeApplyScope(j.optInt("applyScope", VivoFlashSpec.APPLY_SCOPE_BOTH)),
            texStyle = VivoFlashSpec.normalizeTexStyle(j.optInt("texStyle", VivoFlashSpec.TEX_STYLE_NONE)),
            texScope = VivoFlashSpec.normalizeTexScope(j.optInt("texScope", VivoFlashSpec.TEX_SCOPE_DESKTOP)),
            createdAt = j.optLong("createdAt", meta.lastModified()),
            updatedAt = j.optLong("updatedAt", meta.lastModified()),
        )
    }.getOrNull()

    private fun readLiquidPreset(dir: File): VivoLiquidPreset? = runCatching {
        val meta = File(dir, META_NAME)
        if (!meta.isFile) return null
        val j = JSONObject(meta.readText())
        val id = j.optString("id", dir.name).ifEmpty { dir.name }
        val photo = j.optString("photoFile", "").takeIf { it.isNotEmpty() && File(dir, it).isFile }
        val subject = j.optString("subjectFile", "").takeIf { it.isNotEmpty() && File(dir, it).isFile }
        val paint = j.optString("paintFile", "").takeIf { it.isNotEmpty() && File(dir, it).isFile }
        val depthSubject = j.optString("depthSubjectFile", "").takeIf { it.isNotEmpty() && File(dir, it).isFile }
        val depthEnabled = if (j.has("depthEnabled")) {
            j.optBoolean("depthEnabled", false) && depthSubject != null
        } else {
            depthSubject != null
        }
        VivoLiquidPreset(
            id = id,
            style = VivoLiquidSpec.normalizeStyle(j.optInt("style", 1)),
            area = VivoLiquidSpec.normalizeArea(j.optInt("area", VivoLiquidSpec.AREA_SUBJECT), VivoLiquidSpec.AREA_SUBJECT),
            refraction = VivoLiquidSpec.normalizeRefraction(j.optInt("refraction", 1)),
            photoFile = photo,
            subjectFile = subject,
            paintFile = paint,
            depthSubjectFile = depthSubject,
            depthEnabled = depthEnabled,
            cropX = j.optDouble("cropX", 0.5).toFloat().coerceIn(0f, 1f),
            cropY = j.optDouble("cropY", 0.5).toFloat().coerceIn(0f, 1f),
            cropZoom = j.optDouble("cropZoom", 1.0).toFloat().coerceIn(1f, 8f),
            sensitivity = j.optInt("sensitivity", 0)
                .coerceIn(VivoFlashSpec.SENSITIVITY_MIN, VivoFlashSpec.SENSITIVITY_MAX),
            liquidAutoMotion = j.optBoolean("liquidAutoMotion", false),
            wallpaperZoom = j.optBoolean("wallpaperZoom", true),
            aodAnimation = j.optBoolean("aodAnimation", true),
            applyScope = VivoFlashSpec.normalizeApplyScope(j.optInt("applyScope", VivoFlashSpec.APPLY_SCOPE_BOTH)),
            texStyle = VivoFlashSpec.normalizeTexStyle(j.optInt("texStyle", VivoFlashSpec.TEX_STYLE_NONE)),
            texScope = VivoFlashSpec.normalizeTexScope(j.optInt("texScope", VivoFlashSpec.TEX_SCOPE_DESKTOP)),
            createdAt = j.optLong("createdAt", meta.lastModified()),
            updatedAt = j.optLong("updatedAt", meta.lastModified()),
        )
    }.getOrNull()
}
