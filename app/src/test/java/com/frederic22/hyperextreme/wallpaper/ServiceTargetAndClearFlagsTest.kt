package com.frederic22.hyperextreme.wallpaper

import android.app.WallpaperManager
import com.frederic22.hyperextreme.ui.ParallaxDisableOutcome
import com.frederic22.hyperextreme.ui.RasterApplySeq
import com.frederic22.hyperextreme.ui.WallpaperConflict
import com.frederic22.hyperextreme.ui.executeParallaxDisableFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ServiceTargetAndClearFlagsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun writeAtomicallyReplacesTargetAndRemovesTmpOnSuccess() {
        val dir = tempFolder.newFolder("target-ok")
        val target = File(dir, "service_target.json")
        val tmp = File(dir, "service_target.json.tmp")
        target.writeText("""{"key":"0000000000000001"}""")

        val ok = SpatialServiceTarget.writeAtomically(
            target = target,
            tmp = tmp,
            content = """{"key":"0000000000000002"}""",
        )

        assertTrue("Atomic rename should succeed", ok)
        assertEquals("""{"key":"0000000000000002"}""", target.readText())
        assertFalse("Temp file must not remain after successful atomic rename", tmp.exists())
    }

    @Test
    fun writeAtomicallyPreservesOldTargetAndCleansTmpWhenRenameFails() {
        val dir = tempFolder.newFolder("target-rename-fail")
        val target = File(dir, "service_target.json")
        val tmp = File(dir, "service_target.json.tmp")
        target.writeText("""{"key":"1111111111111111"}""")

        val ok = SpatialServiceTarget.writeAtomically(
            target = target,
            tmp = tmp,
            content = """{"key":"2222222222222222"}""",
            renameOp = { _, _ -> false },
        )

        assertFalse("Failed rename must report false instead of overwriting formally", ok)
        assertEquals("Previous target must stay intact", """{"key":"1111111111111111"}""", target.readText())
        assertFalse("Temp file must be deleted on rename failure", tmp.exists())
    }

    @Test
    fun writeAtomicallyPreservesOldTargetAndCleansTmpWhenRenameThrows() {
        val dir = tempFolder.newFolder("target-rename-throw")
        val target = File(dir, "service_target.json")
        val tmp = File(dir, "service_target.json.tmp")
        target.writeText("""{"key":"aaaaaaaaaaaaaaaa"}""")

        val ok = SpatialServiceTarget.writeAtomically(
            target = target,
            tmp = tmp,
            content = """{"key":"bbbbbbbbbbbbbbbb"}""",
            renameOp = { _, _ -> throw SecurityException("simulated rename error") },
        )

        assertFalse("Exception during rename must return false", ok)
        assertEquals("Previous target must remain untouched", """{"key":"aaaaaaaaaaaaaaaa"}""", target.readText())
        assertFalse("Temp file must be cleaned up after exception", tmp.exists())
    }

    @Test
    fun computeClearFlagsOnlyIncludesComponentOwnedSlots() {
        assertEquals(0, SpatialServiceMode.computeClearFlagsForComponent(sysMatches = false, lockMatches = false))
        assertEquals(
            WallpaperManager.FLAG_SYSTEM,
            SpatialServiceMode.computeClearFlagsForComponent(sysMatches = true, lockMatches = false),
        )
        assertEquals(
            WallpaperManager.FLAG_LOCK,
            SpatialServiceMode.computeClearFlagsForComponent(sysMatches = false, lockMatches = true),
        )
        assertEquals(
            WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK,
            SpatialServiceMode.computeClearFlagsForComponent(sysMatches = true, lockMatches = true),
        )
    }

    @Test
    fun executeDisableOnApi33ClearsOnlySystemAndNeverTouchesLockOrTarget() {
        var sysOurs = true
        val clearedFlags = mutableListOf<Int>()
        var targetCleared = false

        val ok = SpatialServiceMode.executeDisable(
            sdkInt = 33,
            querySystem = { sysOurs },
            queryLock = { true },
            clearFlags = { flags ->
                clearedFlags.add(flags)
                if ((flags and WallpaperManager.FLAG_SYSTEM) != 0) sysOurs = false
            },
            clearTarget = { targetCleared = true },
        )

        assertFalse("API 33 cannot verify lockscreen ownership; must abort dual-side auto-switch", ok)
        assertEquals(listOf(WallpaperManager.FLAG_SYSTEM), clearedFlags)
        assertFalse("Target must be preserved on API 33 when lockscreen ownership is unverified", targetCleared)
    }

    @Test
    fun executeDisableOnApi34DistinguishesStoppedRunningAndQueryError() {
        // 1. Desktop-only owned -> clears FLAG_SYSTEM only, confirmed STOPPED -> deletes target
        var sysOurs = true
        var lockOurs = false
        val cleared = mutableListOf<Int>()
        var targetCleared = false
        val ok = SpatialServiceMode.executeDisable(
            sdkInt = 34,
            querySystem = { sysOurs },
            queryLock = { lockOurs },
            clearFlags = { flags ->
                cleared.add(flags)
                if ((flags and WallpaperManager.FLAG_SYSTEM) != 0) sysOurs = false
                if ((flags and WallpaperManager.FLAG_LOCK) != 0) lockOurs = false
            },
            clearTarget = { targetCleared = true },
        )
        assertTrue(ok)
        assertEquals(listOf(WallpaperManager.FLAG_SYSTEM), cleared)
        assertTrue(targetCleared)

        // 2. Recheck query throws SecurityException -> UNKNOWN, must keep target & return false
        var calls = 0
        var targetClearedOnErr = false
        val okErr = SpatialServiceMode.executeDisable(
            sdkInt = 34,
            querySystem = {
                calls++
                if (calls == 1) true else throw SecurityException("simulated query failure")
            },
            queryLock = { false },
            clearFlags = { },
            clearTarget = { targetClearedOnErr = true },
        )
        assertFalse("Query error during recheck must not fold into STOPPED", okErr)
        assertFalse("Target must stay intact on query error", targetClearedOnErr)

        // 3. RunningState helper directly maps exceptions to UNKNOWN
        val stateOnErr = SpatialServiceMode.queryRunningState(
            sdkInt = 34,
            querySystem = { throw IllegalStateException("binder dead") },
            queryLock = { false },
        )
        assertEquals(SpatialServiceMode.RunningState.UNKNOWN, stateOnErr)
    }

    @Test
    fun parallaxDisableFlowPropagatesFailuresAndRestoresRetryableState() = runBlocking {
        // 1. ACK timeout -> restores state, does not kill wallpaper process
        var restored1 = false
        var killed1 = false
        val r1 = executeParallaxDisableFlow(
            needReloadWallpaperProc = true,
            prepareDisable = { 42L },
            awaitAck = { false },
            killAndAwaitWallpaperProc = {
                killed1 = true
                true
            },
            restoreRetryableState = { restored1 = true },
        )
        assertEquals(ParallaxDisableOutcome.ACK_TIMEOUT, r1)
        assertTrue(restored1)
        assertFalse(killed1)

        // 2. Wallpaper proc reload failure -> restores state
        var restored2 = false
        val r2 = executeParallaxDisableFlow(
            needReloadWallpaperProc = true,
            prepareDisable = { 43L },
            awaitAck = { true },
            killAndAwaitWallpaperProc = { false },
            restoreRetryableState = { restored2 = true },
        )
        assertEquals(ParallaxDisableOutcome.RELOAD_FAILED, r2)
        assertTrue(restored2)

        // 3. Full success -> does not restore
        var restored3 = false
        val r3 = executeParallaxDisableFlow(
            needReloadWallpaperProc = true,
            prepareDisable = { 44L },
            awaitAck = { true },
            killAndAwaitWallpaperProc = { true },
            restoreRetryableState = { restored3 = true },
        )
        assertEquals(ParallaxDisableOutcome.SUCCESS, r3)
        assertFalse(restored3)

        // 4. Coroutine cancellation during awaitAck -> restores retryable state via finally & rethrows CancellationException
        var restored4 = false
        var caughtCancel = false
        try {
            executeParallaxDisableFlow(
                needReloadWallpaperProc = true,
                prepareDisable = { 45L },
                awaitAck = { throw CancellationException("scope cancelled") },
                killAndAwaitWallpaperProc = { true },
                restoreRetryableState = { restored4 = true },
            )
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue("CancellationException must propagate", caughtCancel)
        assertTrue("Retryable state must be restored on coroutine cancellation", restored4)
    }

    @Test
    fun wallpaperConflictRetainsBlockingStateWhenServiceQueryIsUnknownWithTarget() {
        assertTrue(WallpaperConflict.isServiceBlocking(SpatialServiceMode.RunningState.RUNNING, hasTarget = false))
        assertTrue(WallpaperConflict.isServiceBlocking(SpatialServiceMode.RunningState.RUNNING, hasTarget = true))
        assertFalse(WallpaperConflict.isServiceBlocking(SpatialServiceMode.RunningState.STOPPED, hasTarget = true))
        assertFalse(WallpaperConflict.isServiceBlocking(SpatialServiceMode.RunningState.STOPPED, hasTarget = false))
        assertTrue(
            "UNKNOWN with existing target must keep blocking auto-switch until STOPPED is confirmed",
            WallpaperConflict.isServiceBlocking(SpatialServiceMode.RunningState.UNKNOWN, hasTarget = true),
        )
        assertFalse(
            "UNKNOWN without target does not falsely block",
            WallpaperConflict.isServiceBlocking(SpatialServiceMode.RunningState.UNKNOWN, hasTarget = false),
        )
    }

    @Test
    fun rasterApplySeqIsMonotonicAcrossInvalidations() {
        val s1 = RasterApplySeq.next()
        assertEquals(s1, RasterApplySeq.current())
        val s2 = RasterApplySeq.invalidate()
        assertTrue(s2 > s1)
        assertFalse(RasterApplySeq.current() == s1)
    }
}
