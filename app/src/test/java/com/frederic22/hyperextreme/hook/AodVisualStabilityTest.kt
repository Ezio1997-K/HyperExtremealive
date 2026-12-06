package com.frederic22.hyperextreme.hook

import com.frederic22.hyperextreme.BuildConfig
import com.frederic22.hyperextreme.hook.vivo.VivoCoexistBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AodVisualStabilityTest {

    @Test
    fun fullAodEnterCurveDoesNotUndershootBeforeBrightnessRetarget() {
        // 模拟真机时间线：T+0ms black=0.5 (targetDim=0.50)，T+176~225ms onBrightnessChanged black=0.3 (targetDim=0.70)
        val dimAt176 = AodDimTiming.stepValue(
            from = 1f,
            target = 0.5f,
            rawT = 176f / AodDimTiming.FULL_AOD_ENTER_MS,
            curve = AodDimCurve.ENTER_SMOOTH,
        )
        val dimAt198 = AodDimTiming.stepValue(
            from = 1f,
            target = 0.5f,
            rawT = 198f / AodDimTiming.FULL_AOD_ENTER_MS,
            curve = AodDimCurve.ENTER_SMOOTH,
        )
        val dimAt225 = AodDimTiming.stepValue(
            from = 1f,
            target = 0.5f,
            rawT = 225f / AodDimTiming.FULL_AOD_ENTER_MS,
            curve = AodDimCurve.ENTER_SMOOTH,
        )
        assertTrue("T+176ms dim=$dimAt176 must remain well above 0.70", dimAt176 > 0.90f)
        assertTrue("T+198ms dim=$dimAt198 must remain well above 0.70", dimAt198 > 0.90f)
        assertTrue("T+225ms dim=$dimAt225 must remain well above 0.70", dimAt225 > 0.90f)

        // T+198ms 收到 black=0.3 (targetDim=0.70) 无缝续接：全程严格单调下降，绝不反向回亮
        var prev = dimAt198
        for (step in 1..20) {
            val cur = AodDimTiming.stepValue(
                from = dimAt198,
                target = 0.7f,
                rawT = step / 20f,
                curve = AodDimCurve.RETARGET_SMOOTH,
            )
            assertTrue("retarget must be monotonic: prev=$prev cur=$cur", cur <= prev + 1e-6f)
            prev = cur
        }
        assertEquals(0.7f, prev, 1e-5f)
    }

    @Test
    fun vivoWallpaperComponentGuardMatchesOnlyModuleVivoService() {
        assertTrue(
            VivoCoexistBridge.isModuleVivoWallpaperComponent(
                BuildConfig.APPLICATION_ID,
                "com.frederic22.hyperextreme.vivo.VivoWallpaperService",
            ),
        )
        assertFalse(
            VivoCoexistBridge.isModuleVivoWallpaperComponent(
                "com.thirdparty.livewallpaper",
                "com.frederic22.hyperextreme.vivo.VivoWallpaperService",
            ),
        )
        assertFalse(
            VivoCoexistBridge.isModuleVivoWallpaperComponent(
                BuildConfig.APPLICATION_ID,
                "com.frederic22.hyperextreme.OtherService",
            ),
        )
        assertFalse(VivoCoexistBridge.isModuleVivoWallpaperComponent(null, null))
    }
}
