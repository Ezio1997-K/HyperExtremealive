package com.frederic22.hyperextreme.screenoff

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.util.Log
import com.frederic22.hyperextreme.data.MaskPrefs
import com.frederic22.hyperextreme.data.RootShell
import com.frederic22.hyperextreme.hook.screenoff.PowerKeyBridgeProtocol
import com.frederic22.hyperextreme.vivo.VivoPresetStore
import java.util.concurrent.Executors

/**
 * 熄屏特效配置持久化与 SystemUI 同步通道（免 Root）：
 *
 * 1. 配置落盘在模块私有 `SharedPreferences("screen_off_fx")`；
 * 2. 所有 `(gen, seq, encoded)` 读写、保存、自动停用与冷启补推在同一临界区内严格串行化与原子提交，
 *    避免并发读写产生乱序或撕裂快照；
 * 3. 冷启补推沿用快照原序号（不自增 `seq`），避免覆盖更新的变更；
 * 4. SystemUI 重启或冷启动时可通过 `MaskProvider.METHOD_SCREENOFF_CONFIG` 原子拉取同一快照。
 */
object ScreenOffPrefs {
    private const val PREF_NAME = "screen_off_fx"
    private const val KEY_ENCODED = "config_encoded"
    private const val KEY_GEN = "config_gen"
    private const val SYSTEM_UI_PACKAGE = "com.android.systemui"

    private val syncLock = Any()
    private var cachedSnapshot: Snapshot? = null
    private val propSyncExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "he-screenoff-prop").apply { isDaemon = true }
    }

    data class Snapshot(
        val encoded: String,
        val gen: Long,
        val seq: Long,
    )

    private fun ensureSnapshotLocked(app: Context): Snapshot {
        cachedSnapshot?.let { return it }
        val prefs = app.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val encoded = ScreenOffConfig.decode(prefs.getString(KEY_ENCODED, null)).encode()
        val prevGen = prefs.getLong(KEY_GEN, 0L)
        val nextGen = maxOf(prevGen + 1L, System.currentTimeMillis())
        prefs.edit().putLong(KEY_GEN, nextGen).commit()
        return Snapshot(encoded = encoded, gen = nextGen, seq = 1L).also {
            cachedSnapshot = it
        }
    }

    fun load(ctx: Context): ScreenOffConfig =
        ScreenOffConfig.decode(readSnapshot(ctx).encoded)

    fun registerOnChangeListener(
        ctx: Context,
        listener: SharedPreferences.OnSharedPreferenceChangeListener,
    ): SharedPreferences {
        val prefs = (ctx.applicationContext ?: ctx).getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return prefs
    }

    fun readSnapshot(ctx: Context): Snapshot {
        val app = ctx.applicationContext ?: ctx
        synchronized(syncLock) {
            return ensureSnapshotLocked(app)
        }
    }

    fun saveAndSync(ctx: Context, config: ScreenOffConfig): ScreenOffConfig {
        val app = ctx.applicationContext ?: ctx
        val clean = config.sanitized()
        val encoded = clean.encode()
        synchronized(syncLock) {
            val prev = ensureSnapshotLocked(app)
            val nextSeq = prev.seq + 1L
            app.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ENCODED, encoded)
                .putLong(KEY_GEN, prev.gen)
                .commit()
            val snap = Snapshot(encoded = encoded, gen = prev.gen, seq = nextSeq)
            cachedSnapshot = snap
            sendToSystemUi(app, snap.encoded, snap.gen, snap.seq)
        }
        syncPowerKeyProp(app, clean)
        return clean
    }

    /**
     * 仅在熄屏特效处于已应用态时自动关闭并立即同步至 SystemUI（临界区内原子读-改-写，幂等）。
     * 用于应用 Alive 照片 / Alive 动态 / Infinity 壁纸时的平级互斥联动。
     */
    fun disableIfEnabled(ctx: Context): Boolean {
        val app = ctx.applicationContext ?: ctx
        var disabledConfig: ScreenOffConfig? = null
        synchronized(syncLock) {
            val prev = ensureSnapshotLocked(app)
            val current = ScreenOffConfig.decode(prev.encoded)
            if (!current.enabled) return false
            val next = current.copy(enabled = false).sanitized()
            val encoded = next.encode()
            val nextSeq = prev.seq + 1L
            app.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ENCODED, encoded)
                .putLong(KEY_GEN, prev.gen)
                .commit()
            val snap = Snapshot(encoded = encoded, gen = prev.gen, seq = nextSeq)
            cachedSnapshot = snap
            sendToSystemUi(app, snap.encoded, snap.gen, snap.seq)
            disabledConfig = next
        }
        disabledConfig?.let { syncPowerKeyProp(app, it) }
        return true
    }

    /**
     * 互斥停用分流入口：
     * - 当「兼容动态壁纸」关闭（默认）时，自动关闭熄屏特效并返回 `true`；
     * - 当「兼容动态壁纸」开启时，保留熄屏特效并刷新 `debug.hyperextreme.screenoff_power`，返回 `false`。
     */
    fun disableIfEnabledUnlessCompat(ctx: Context): Boolean {
        val app = ctx.applicationContext ?: ctx
        var updatedConfig: ScreenOffConfig? = null
        var disabled = false
        synchronized(syncLock) {
            val prev = ensureSnapshotLocked(app)
            val current = ScreenOffConfig.decode(prev.encoded)
            if (!current.enabled) {
                updatedConfig = current
            } else if (current.compatDynamicWallpaper) {
                updatedConfig = current
            } else {
                val next = current.copy(enabled = false).sanitized()
                val encoded = next.encode()
                val nextSeq = prev.seq + 1L
                app.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_ENCODED, encoded)
                    .putLong(KEY_GEN, prev.gen)
                    .commit()
                val snap = Snapshot(encoded = encoded, gen = prev.gen, seq = nextSeq)
                cachedSnapshot = snap
                sendToSystemUi(app, snap.encoded, snap.gen, snap.seq)
                updatedConfig = next
                disabled = true
            }
        }
        updatedConfig?.let { syncPowerKeyProp(app, it) }
        return disabled
    }

    /** 冷启补推：沿用当前快照的原 `(gen, seq)`，不额外推进序号，避免与并发保存乱序。 */
    fun pushToSystemUi(ctx: Context) {
        val app = ctx.applicationContext ?: ctx
        val snap = synchronized(syncLock) {
            ensureSnapshotLocked(app).also {
                sendToSystemUi(app, it.encoded, it.gen, it.seq)
            }
        }
        syncPowerKeyProp(app, ScreenOffConfig.decode(snap.encoded))
    }

    internal fun shouldEnablePowerKeyTakeover(
        config: ScreenOffConfig,
        hasConflictingDynamicWallpaper: Boolean,
    ): Boolean = config.enabled && (config.compatDynamicWallpaper || !hasConflictingDynamicWallpaper)

    /**
     * 单线程串行同步 `debug.hyperextreme.screenoff_power` 供 `system_server` 零开销门控读取：
     * 每次实际执行 `setprop` 前均重新读取最新内存/磁盘配置与冲突态，并校验 `RootShell` 返回码，
     * 彻底消除并发线程乱序回写。
     */
    fun syncPowerKeyProp(ctx: Context, @Suppress("UNUSED_PARAMETER") config: ScreenOffConfig = load(ctx)) {
        val app = ctx.applicationContext ?: ctx
        propSyncExecutor.execute {
            runCatching {
                val latestConfig = load(app)
                val hasConflict = hasConflictingDynamicWallpaper(app)
                val want = if (shouldEnablePowerKeyTakeover(latestConfig, hasConflict)) "1" else "0"
                val result = RootShell.run("setprop ${PowerKeyBridgeProtocol.PROP_POWER_KEY_ENABLED} $want")
                if (!result.ok) {
                    runCatching {
                        Log.w(
                            "MaskSwapHook",
                            "ScreenOff(app): setprop ${PowerKeyBridgeProtocol.PROP_POWER_KEY_ENABLED}=$want 失败(rc=${result.exitCode}): ${result.output}",
                        )
                    }
                }
            }.onFailure { err ->
                runCatching {
                    Log.w(
                        "MaskSwapHook",
                        "ScreenOff(app): 同步 ${PowerKeyBridgeProtocol.PROP_POWER_KEY_ENABLED} 异常 ${err.javaClass.simpleName}:${err.message}",
                    )
                }
            }
        }
    }

    private fun hasConflictingDynamicWallpaper(app: Context): Boolean {
        val prefs = MaskPrefs(app)
        return prefs.aliveActiveId.isNotEmpty() ||
            prefs.adynActiveVariant > 0 ||
            prefs.infinityActiveVariant > 0
    }

    internal fun resetMemoryCacheForTest() {
        synchronized(syncLock) {
            cachedSnapshot = null
        }
    }

    private fun sendToSystemUi(ctx: Context, encoded: String, gen: Long, seq: Long) {
        runCatching {
            VivoPresetStore.sendBridgeBroadcast(
                ctx,
                Intent(VivoPresetStore.ACTION_SCREENOFF_CONFIG)
                    .setPackage(SYSTEM_UI_PACKAGE)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra(VivoPresetStore.EXTRA_SCREENOFF_CFG, encoded)
                    .putExtra(VivoPresetStore.EXTRA_PROCESS_GEN, gen)
                    .putExtra(VivoPresetStore.EXTRA_SNAPSHOT_SEQ, seq),
            )
        }
    }
}
