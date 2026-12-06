package com.frederic22.hyperextreme.vivo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VivoGlassStateTest {

    @Before
    fun setUp() {
        VivoGlassState.resetSharedForTest()
    }

    @Test
    fun dualEngineAtomicSnapshotConsumesByGenerationWithoutClobbering() {
        val lock = VivoGlassState()
        val desk = VivoGlassState()
        val t0 = 1_000_000_000L

        lock.init(VivoFlashSpec.TEX_STYLE_FLUTED, VivoFlashSpec.TEX_SCOPE_LOCK, 1, t0, true)
        desk.init(VivoFlashSpec.TEX_STYLE_FLUTED, VivoFlashSpec.TEX_SCOPE_LOCK, 2, t0, false)

        val snap1 = VivoGlassState.currentSharedSnapshot()
        assertTrue(snap1.generation > 0L)
        assertEquals(VivoFlashSpec.TEX_STYLE_FLUTED, snap1.texStyle)
        assertEquals(1f, snap1.lockTexProg, 0.001f)

        // 隐藏桌面预热返回 true（确实需要画一帧），再次清回原图返回 true，已干净再清返回 false
        assertTrue(desk.preArmForUnlock())
        assertTrue(desk.clearPreArm())
        assertFalse(desk.clearPreArm())

        // 正常预热并解锁显示 -> 消费 snap1.generation 启动 420ms 溶解，且不清空共享快照
        assertTrue(desk.preArmForUnlock())
        assertTrue(desk.consumePreArmOnDesktopVisible(t0 + 10_000_000L))
        assertTrue(desk.isAnimating())
        // 全局快照仍保留锁屏代际，未被桌面 Engine 破坏
        assertEquals(snap1.generation, VivoGlassState.currentSharedSnapshot().generation)

        // 溶解到终点后收敛为 0 且停帧
        val endProg = desk.sample(t0 + 500_000_000L, 2, false)
        assertEquals(0f, endProg, 0.001f)
        assertFalse(desk.isAnimating())

        // 同一代际不会被桌面重复消费
        assertFalse(desk.consumePreArmOnDesktopVisible(t0 + 600_000_000L))
    }

    @Test
    fun aodForcesZeroAndFrostedDissolveDurationIs650Ms() {
        val single = VivoGlassState()
        val t0 = 2_000_000_000L

        single.init(VivoFlashSpec.TEX_STYLE_FROSTED, VivoFlashSpec.TEX_SCOPE_LOCK, 1, t0, true)
        assertEquals(1f, single.sample(t0, 1, true), 0.001f)

        // 解锁 1 -> 2 触发磨砂 650ms 线性溶解
        single.onModeChanged(2, true, t0, true)
        assertTrue(single.isAnimating())
        val mid = single.sample(t0 + 325_000_000L, 2, true)
        assertEquals(0.5f, mid, 0.02f)

        // 切入 AOD 立即强制 0.0
        single.onModeChanged(0, true, t0 + 350_000_000L, true)
        assertEquals(0f, single.sample(t0 + 350_000_000L, 0, true), 0.001f)
        assertFalse(single.isAnimating())
    }

    @Test
    fun aodDirectFingerprintUnlockToHomeNeverFlashesTexture() {
        val lock = VivoGlassState()
        val desk = VivoGlassState()
        val t0 = 3_000_000_000L

        lock.init(VivoFlashSpec.TEX_STYLE_FROSTED, VivoFlashSpec.TEX_SCOPE_LOCK, 0, t0, true)
        desk.init(VivoFlashSpec.TEX_STYLE_FROSTED, VivoFlashSpec.TEX_SCOPE_LOCK, 0, t0, false)

        // AOD 稳态下共享快照代际为 0
        assertEquals(0L, VivoGlassState.currentSharedSnapshot().generation)

        // 息屏指纹直解：锁屏未真正展示纹理时，桌面禁止盲预刷 1.0 满纹理
        assertFalse(desk.preArmForUnlock())
        assertEquals(0f, desk.currentProg(), 0.001f)

        // 桌面直接显现并切到 mode=2：全程保持 prog=0，绝不触发溶解闪现
        assertFalse(desk.consumePreArmOnDesktopVisible(t0 + 17_000_000L))
        desk.onModeChanged(2, true, t0 + 20_000_000L, false)
        assertFalse(desk.isAnimating())
        assertEquals(0f, desk.sample(t0 + 30_000_000L, 2, false), 0.001f)
    }

    @Test
    fun sleepBounceGuardAndLockWakeDeferralPredicatesWork() {
        // 灭屏期间 system 仍报 STATE_ON -> 禁止把 mode=0 弹回 1/2
        assertTrue(VivoWallpaperService.shouldBlockDisplayBounceWhileSleeping(true, 0, 1))
        assertTrue(VivoWallpaperService.shouldBlockDisplayBounceWhileSleeping(true, 0, 2))
        assertFalse(VivoWallpaperService.shouldBlockDisplayBounceWhileSleeping(true, 0, 0))
        assertFalse(VivoWallpaperService.shouldBlockDisplayBounceWhileSleeping(false, 0, 1))
        assertFalse(VivoWallpaperService.shouldBlockDisplayBounceWhileSleeping(true, 2, 1))

        // 仅锁屏纹理在 0 -> 1 唤醒时启用短确认防抖；全范围/无纹理/直进桌面不延迟
        assertTrue(
            VivoWallpaperService.shouldDeferLockOnlyWakeFromSleep(
                currentMode = 0,
                nextMode = 1,
                texStyle = VivoFlashSpec.TEX_STYLE_FROSTED,
                texScope = VivoFlashSpec.TEX_SCOPE_LOCK,
            ),
        )
        assertFalse(
            VivoWallpaperService.shouldDeferLockOnlyWakeFromSleep(
                currentMode = 0,
                nextMode = 2,
                texStyle = VivoFlashSpec.TEX_STYLE_FROSTED,
                texScope = VivoFlashSpec.TEX_SCOPE_LOCK,
            ),
        )
        assertFalse(
            VivoWallpaperService.shouldDeferLockOnlyWakeFromSleep(
                currentMode = 0,
                nextMode = 1,
                texStyle = VivoFlashSpec.TEX_STYLE_NONE,
                texScope = VivoFlashSpec.TEX_SCOPE_LOCK,
            ),
        )
        assertFalse(
            VivoWallpaperService.shouldDeferLockOnlyWakeFromSleep(
                currentMode = 0,
                nextMode = 1,
                texStyle = VivoFlashSpec.TEX_STYLE_FROSTED,
                texScope = VivoFlashSpec.TEX_SCOPE_GLOBAL,
            ),
        )
    }

    @Test
    fun zoomPauseResetsPreviousTimestampWithoutOvershoot() {
        val zoom = VivoWallpaperZoom()
        zoom.enabled(true, 2, 1_000_000_000L)
        zoom.mode(0, true, 1_000_000_000L)
        zoom.pause()
        assertFalse(zoom.active())
        assertEquals(1.0f, zoom.sample(99_000_000_000L), 0.0001f)
    }
}
