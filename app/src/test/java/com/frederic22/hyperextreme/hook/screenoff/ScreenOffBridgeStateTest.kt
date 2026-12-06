package com.frederic22.hyperextreme.hook.screenoff

import android.content.Intent
import android.view.Display
import android.view.MotionEvent
import com.frederic22.hyperextreme.hook.EarlyAodExitCoordinator
import com.frederic22.hyperextreme.hook.SpatialAod
import com.frederic22.hyperextreme.screenoff.ScreenOffConfig
import com.frederic22.hyperextreme.screenoff.ScreenOffPrefs
import com.frederic22.hyperextreme.screenoff.ScreenOffThumbnails
import com.frederic22.hyperextreme.vivo.VivoPresetStore
import com.frederic22.hyperextreme.vivo.VivoWallpaperService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ScreenOffBridgeStateTest {

    @Test
    fun snapshotGateRejectsDuplicateAndRegressiveVersions() {
        val gate = ScreenOffSnapshotGate()

        assertTrue(gate.accept(gen = 100L, seq = 1L))
        // 严格拒绝重复 (==)
        assertFalse(gate.accept(gen = 100L, seq = 1L))
        // 严格拒绝倒退 (<)
        assertFalse(gate.accept(gen = 100L, seq = 0L))
        assertFalse(gate.accept(gen = 99L, seq = 999L))
        // 接受同代递增 seq
        assertTrue(gate.accept(gen = 100L, seq = 2L))
        assertFalse(gate.accept(gen = 100L, seq = 2L))
        // 接受新一代 gen（即使 seq 从 1 重新开始）
        assertTrue(gate.accept(gen = 101L, seq = 1L))
        assertFalse(gate.accept(gen = 100L, seq = 3L))
    }

    @Test
    fun onceSleepActionExecutesExactlyOnce() {
        val count = AtomicInteger(0)
        val once = OnceSleepAction { count.incrementAndGet() }

        assertFalse(once.isTriggered())
        assertTrue(once.triggerOnce())
        assertTrue(once.isTriggered())
        assertFalse(once.triggerOnce())
        assertFalse(once.triggerOnce())
        assertEquals(1, count.get())
    }

    @Test
    fun safeInSampleSizeBoundsExtremeAspectRatioImages() {
        // 极宽全景图 20000x300
        val wideSample = ScreenOffThumbnails.computeSafeInSampleSize(20_000, 300)
        assertTrue("Ultra-wide sample=$wideSample should shrink long edge <= 2048", 20_000 / wideSample <= 2048)

        // 极长截图 300x20000
        val tallSample = ScreenOffThumbnails.computeSafeInSampleSize(300, 20_000)
        assertTrue("Ultra-tall sample=$tallSample should shrink long edge <= 2048", 20_000 / tallSample <= 2048)

        // 常规 4K 图 3000x4000（总像素 12M）
        val largeSample = ScreenOffThumbnails.computeSafeInSampleSize(3000, 4000)
        val pixels = (3000L / largeSample) * (4000L / largeSample)
        assertTrue("Decoded pixel count $pixels should stay <= 4_000_000", pixels <= 4_000_000L)
    }

    @Test
    fun doubleTapTrackerMatchesDesktopAndLockscreenAndConsumesOnce() {
        val tracker = DoubleTapTracker(touchSlopPx = 48f, doubleTapSlopPx = 280f)
        val w = 1200
        val h = 2400

        // Desktop double-tap at (300, 1800) -> (0.25, 0.75) with HyperOS ToggleManagerController reason=4
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 295f, 1795f, 1000L, 1000L, 1000L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 298f, 1798f, 1000L, 1045L, 1045L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 302f, 1802f, 1180L, 1180L, 1180L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 300f, 1800f, 1180L, 1220L, 1220L, w, h)
        tracker.markDesktopToggleLock(1228L)

        val res = tracker.consumeDetailed(sleepReason = DoubleTapTracker.REASON_POWER_BUTTON, nowUptimeMs = 1232L)
        assertNotNull("Desktop double-tap with TRIGGER_TOGGLE & reason=4 must resolve tap origin", res.origin)
        assertNull(res.fallbackReason)
        assertEquals(0.25f, res.origin!!.normX, 0.005f)
        assertEquals(0.75f, res.origin!!.normY, 0.005f)

        // One-shot consumption: immediate replay returns null with fallbackReason
        val replay = tracker.consumeDetailed(0, 1235L)
        assertNull("Consumed double-tap must not be reused", replay.origin)
        assertEquals("no-doubletap", replay.fallbackReason)

        // Lockscreen double-tap with duplicate event delivery across two channels
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 900f, 600f, 3000L, 3000L, 3000L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 900f, 600f, 3000L, 3000L, 3000L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 900f, 600f, 3000L, 3040L, 3040L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 900f, 600f, 3000L, 3042L, 3042L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 900f, 600f, 3160L, 3160L, 3160L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 900f, 600f, 3160L, 3200L, 3200L, w, h)
        tracker.markLockscreenTapUp(3200L)

        val lockOrigin = tracker.consumeIfDoubleTap(sleepReason = null, nowUptimeMs = 3205L)
        assertNotNull("Lockscreen double-tap should resolve origin despite duplicate delivery", lockOrigin)
        assertEquals(0.75f, lockOrigin!!.normX, 0.005f)
        assertEquals(0.25f, lockOrigin.normY, 0.005f)
    }

    @Test
    fun doubleTapTrackerRejectsSingleTapDragNonTouchReasonsAndStaleSources() {
        val tracker = DoubleTapTracker(touchSlopPx = 48f, doubleTapSlopPx = 280f)
        val w = 1200
        val h = 2400

        // 1. Single tap (e.g. Control Center lock tile or desktop 1-tap lock widget) -> must return null
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 600f, 1200f, 1000L, 1000L, 1000L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 600f, 1200f, 1000L, 1040L, 1040L, w, h)
        tracker.markDesktopToggleLock(1050L)
        assertNull("Single tap must not trigger follow-tap", tracker.consumeIfDoubleTap(0, 1055L))

        // 2. Drag gesture (> touchSlop) -> must return null
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 600f, 1200f, 2000L, 2000L, 2000L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 600f, 1200f, 2000L, 2030L, 2030L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 600f, 1200f, 2120L, 2120L, 2120L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 720f, 1200f, 2120L, 2160L, 2160L, w, h)
        tracker.markDesktopToggleLock(2165L)
        assertNull("Dragged second tap must be rejected", tracker.consumeIfDoubleTap(0, 2170L))

        // 3. Explicit strict non-touch sleep reasons (timeout=2, lid=3, hdmi=5, sleep_button=6)
        for (reason in intArrayOf(2, 3, 5, 6)) {
            val base = 4000L + reason * 1000L
            tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 500f, 1000f, base, base, base, w, h)
            tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 500f, 1000f, base, base + 35L, base + 35L, w, h)
            tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 500f, 1000f, base + 120L, base + 120L, base + 120L, w, h)
            tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 500f, 1000f, base + 120L, base + 155L, base + 155L, w, h)
            tracker.markDesktopToggleLock(base + 160L)
            val r = tracker.consumeDetailed(reason, base + 165L)
            assertNull("Strict non-touch reason=$reason must fall back to random", r.origin)
            assertEquals("reason($reason)", r.fallbackReason)
        }

        // 3b. Real power button (reason=4 WITHOUT trusted desktop/lockscreen double-tap source) -> rejected
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 500f, 1000f, 10500L, 10500L, 10500L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 500f, 1000f, 10500L, 10535L, 10535L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 500f, 1000f, 10620L, 10620L, 10620L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 500f, 1000f, 10620L, 10655L, 10655L, w, h)
        val powerRes = tracker.consumeDetailed(DoubleTapTracker.REASON_POWER_BUTTON, 10680L)
        assertNull("Unverified power button reason=4 must fall back to random", powerRes.origin)
        assertEquals("reason(4)", powerRes.fallbackReason)

        // 4. Stale double-tap (> 350ms) -> rejected with stale(...)
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 500f, 1000f, 12000L, 12000L, 12000L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 500f, 1000f, 12000L, 12035L, 12035L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 500f, 1000f, 12120L, 12120L, 12120L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 500f, 1000f, 12120L, 12155L, 12155L, w, h)
        tracker.markDesktopToggleLock(12520L)
        val staleRes = tracker.consumeDetailed(0, 12525L)
        assertNull("Double-tap older than 350ms must fall back to random", staleRes.origin)
        assertTrue(staleRes.fallbackReason?.startsWith("stale(") == true)

        // 5. Semi-stale double-tap (251..350ms) with NO desktop/lockscreen source confirmation -> rejected with no-source
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 500f, 1000f, 14000L, 14000L, 14000L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 500f, 1000f, 14000L, 14035L, 14035L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 500f, 1000f, 14120L, 14120L, 14120L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 500f, 1000f, 14120L, 14155L, 14155L, w, h)
        val noSrcRes = tracker.consumeDetailed(0, 14435L)
        assertNull("Double-tap > 250ms without desktop/lockscreen source must fall back", noSrcRes.origin)
        assertEquals("no-source", noSrcRes.fallbackReason)
    }

    @Test
    fun doubleTapTrackerConfirmsImmediatelyOnSecondTapActionDown() {
        val tracker = DoubleTapTracker(touchSlopPx = 48f, doubleTapSlopPx = 280f)
        val w = 1200
        val h = 2400

        // HyperOS 4 desktop double-tap: goToSleep arrives 25ms after 2nd ACTION_DOWN, BEFORE 2nd ACTION_UP
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 360f, 1440f, 1000L, 1000L, 1000L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 362f, 1442f, 1000L, 1075L, 1075L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 360f, 1440f, 1190L, 1190L, 1190L, w, h)
        tracker.markDesktopToggleLock(1205L)

        // Consumed BEFORE 2nd ACTION_UP arrives -> must succeed with exact 2nd DOWN coordinates
        val resWithSrc = tracker.consumeDetailed(DoubleTapTracker.REASON_POWER_BUTTON, 1215L)
        assertNotNull("2nd tap ACTION_DOWN must confirm before ACTION_UP", resWithSrc.origin)
        assertNull(resWithSrc.fallbackReason)
        assertTrue(resWithSrc.desktopSourceOk)
        assertEquals(0.30f, resWithSrc.origin!!.normX, 0.005f)
        assertEquals(0.60f, resWithSrc.origin!!.normY, 0.005f)

        // Late 2nd ACTION_UP arriving after sleep interception must not create a phantom confirmed double-tap
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 360f, 1440f, 1190L, 1250L, 1250L, w, h)
        val afterLateUp = tracker.consumeDetailed(0, 1260L)
        assertNull("Late 2nd ACTION_UP after consumption must not re-confirm", afterLateUp.origin)
        assertEquals("no-doubletap", afterLateUp.fallbackReason)

        // HyperOS 4 direct launcher goToSleep (non-power reason=0, no legacy broadcast, <= 250ms)
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 900f, 1800f, 3000L, 3000L, 3000L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 902f, 1798f, 3000L, 3070L, 3070L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 900f, 1800f, 3190L, 3190L, 3190L, w, h)
        val freshDirectRes = tracker.consumeDetailed(0, 3220L)
        assertNotNull("Fresh (<=250ms) non-power 2nd ACTION_DOWN double-tap must be allowed", freshDirectRes.origin)
        assertNull(freshDirectRes.fallbackReason)
        assertEquals(0.75f, freshDirectRes.origin!!.normX, 0.005f)
        assertEquals(0.75f, freshDirectRes.origin!!.normY, 0.005f)

        // Revocation when 2nd tap turns into multi-touch or ACTION_CANCEL
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 600f, 1200f, 5000L, 5000L, 5000L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 600f, 1200f, 5000L, 5060L, 5060L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 600f, 1200f, 5180L, 5180L, 5180L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_POINTER_DOWN, 2, 610f, 1210f, 5180L, 5190L, 5190L, w, h)
        val multiRes = tracker.consumeDetailed(0, 5200L)
        assertNull("Multi-touch during 2nd tap must revoke confirmation", multiRes.origin)
        assertEquals("no-doubletap", multiRes.fallbackReason)

        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 600f, 1200f, 7000L, 7000L, 7000L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 600f, 1200f, 7000L, 7060L, 7060L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 600f, 1200f, 7180L, 7180L, 7180L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_CANCEL, 1, 600f, 1200f, 7180L, 7190L, 7190L, w, h)
        val cancelRes = tracker.consumeDetailed(0, 7200L)
        assertNull("ACTION_CANCEL during 2nd tap must revoke confirmation", cancelRes.origin)
        assertEquals("no-doubletap", cancelRes.fallbackReason)
    }

    @Test
    fun doubleTapTrackerReturnValueRejectsSingleTapCredentialRefresh() {
        val tracker = DoubleTapTracker(touchSlopPx = 48f, doubleTapSlopPx = 280f)
        val w = 1200
        val h = 2400

        // Single tap DOWN/UP and duplicates from lockscreen must all return false and never grant credential
        assertFalse(tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 500f, 1000f, 1000L, 1000L, 1000L, w, h, fromLockscreen = false))
        assertFalse(tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 500f, 1000f, 1000L, 1000L, 1001L, w, h, fromLockscreen = true))
        assertFalse(tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 502f, 1002f, 1000L, 1040L, 1040L, w, h, fromLockscreen = false))
        assertFalse(tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 502f, 1002f, 1000L, 1041L, 1041L, w, h, fromLockscreen = true))
        val singleRes = tracker.consumeDetailed(DoubleTapTracker.REASON_POWER_BUTTON, 1050L)
        assertNull(singleRes.origin)
        assertFalse("Single tap must never grant lockscreen credential", singleRes.lockscreenSourceOk)

        // Global monitor confirms 2nd tap DOWN (downTime=2180), then lockscreen hook sees same downTime -> credits lockscreen source
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 500f, 1000f, 2000L, 2000L, 2000L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 500f, 1000f, 2000L, 2040L, 2040L, w, h)
        assertTrue(tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 500f, 1000f, 2180L, 2180L, 2180L, w, h, fromLockscreen = false))
        assertTrue(
            "Lockscreen hook must recognize already-confirmed same downTime and credit lockscreen source",
            tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 500f, 1000f, 2180L, 2180L, 2182L, w, h, fromLockscreen = true),
        )
        assertTrue(tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 500f, 1000f, 2180L, 2220L, 2220L, w, h, fromLockscreen = false))
        assertTrue(tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 500f, 1000f, 2180L, 2222L, 2222L, w, h, fromLockscreen = true))
        val creditedRes = tracker.consumeDetailed(DoubleTapTracker.REASON_POWER_BUTTON, 2230L)
        assertNotNull("Credited lockscreen duplicate 2nd tap must succeed", creditedRes.origin)
        assertTrue("Lockscreen source credential must be recorded", creditedRes.lockscreenSourceOk)

        // POINTER_DOWN / ACTION_CANCEL atomically clears confirmed origin, source timestamp, and pairing state
        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 500f, 1000f, 3000L, 3000L, 3000L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 500f, 1000f, 3000L, 3035L, 3035L, w, h)
        assertTrue(tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 500f, 1000f, 3150L, 3150L, 3150L, w, h, fromLockscreen = true))
        assertFalse(tracker.onTouchAction(MotionEvent.ACTION_POINTER_DOWN, 2, 520f, 1010f, 3150L, 3160L, 3160L, w, h, fromLockscreen = true))
        val afterPointerDown = tracker.consumeDetailed(DoubleTapTracker.REASON_POWER_BUTTON, 3170L)
        assertNull("POINTER_DOWN must revoke confirmed origin", afterPointerDown.origin)
        assertFalse("POINTER_DOWN must atomically clear lockscreen source timestamp", afterPointerDown.lockscreenSourceOk)

        tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 500f, 1000f, 4000L, 4000L, 4000L, w, h)
        tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 500f, 1000f, 4000L, 4035L, 4035L, w, h)
        assertTrue(tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 500f, 1000f, 4150L, 4150L, 4150L, w, h, fromLockscreen = true))
        assertFalse(tracker.onTouchAction(MotionEvent.ACTION_CANCEL, 1, 500f, 1000f, 4150L, 4160L, 4160L, w, h, fromLockscreen = true))
        val afterCancel = tracker.consumeDetailed(DoubleTapTracker.REASON_POWER_BUTTON, 4170L)
        assertNull("ACTION_CANCEL must revoke confirmed origin", afterCancel.origin)
        assertFalse("ACTION_CANCEL must atomically clear lockscreen source timestamp", afterCancel.lockscreenSourceOk)

        // Dragged 2nd tap UP returns false and revokes credential
        tracker.clear()
        assertFalse(tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 500f, 1000f, 5000L, 5000L, 5000L, w, h))
        assertFalse(tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 500f, 1000f, 5000L, 5035L, 5035L, w, h))
        assertTrue(tracker.onTouchAction(MotionEvent.ACTION_DOWN, 1, 500f, 1000f, 5150L, 5150L, 5150L, w, h, fromLockscreen = true))
        assertFalse(tracker.onTouchAction(MotionEvent.ACTION_UP, 1, 650f, 1000f, 5150L, 5190L, 5190L, w, h, fromLockscreen = true))
        val afterDrag = tracker.consumeDetailed(DoubleTapTracker.REASON_POWER_BUTTON, 5200L)
        assertNull(afterDrag.origin)
        assertFalse(afterDrag.lockscreenSourceOk)
    }

    @Test
    fun snapshotApplyCoordinatorSerializesColdStartAndBlocksStaleProviderOverwrite() {
        val queue = ArrayDeque<() -> Unit>()
        var latestConfig = "init"
        val applied = mutableListOf<String>()
        val coordinator = SnapshotApplyCoordinator(
            enqueue = { queue.addLast(it) },
            onApply = { encoded, gen, seq, source ->
                latestConfig = encoded
                applied.add("$source:$gen:$seq:$encoded")
            },
        )

        // Broadcast seq=2 (enabled=false) arrives first, then stale provider seq=1 (enabled=true)
        coordinator.submit("enabled=false", gen = 100L, seq = 2L, source = "broadcast")
        coordinator.submit("enabled=true", gen = 100L, seq = 1L, source = "provider")
        while (queue.isNotEmpty()) queue.removeFirst().invoke()

        assertEquals("enabled=false", latestConfig)
        assertEquals(listOf("broadcast:100:2:enabled=false"), applied)
    }

    @Test
    fun desktopToggleSenderSupportsSentFromPackageAndIntentGetSenderFallback() {
        // Without Intent#getSender() fallback, API 33 and null sentFromPackage are still rejected
        assertFalse(ScreenOffBridge.isTrustedDesktopToggleSender(33, "com.miui.home"))
        assertFalse(ScreenOffBridge.isTrustedDesktopToggleSender(33, null))
        assertFalse(ScreenOffBridge.isTrustedDesktopToggleSender(34, null))
        assertFalse(ScreenOffBridge.isTrustedDesktopToggleSender(34, "com.android.settings"))
        assertTrue(ScreenOffBridge.isTrustedDesktopToggleSender(34, "com.miui.home"))
        assertTrue(ScreenOffBridge.isTrustedDesktopToggleSender(37, "com.mi.android.globallauncher"))

        // HyperOS 4 desktop sends TRIGGER_TOGGLE without shareIdentity -> sentFromPackage == null,
        // fallback to AMS-populated Intent#getSender() must ONLY apply on MIUI/HyperOS environments
        assertTrue(ScreenOffBridge.isMiuiOrHyperOs("V816", null))
        assertTrue(ScreenOffBridge.isMiuiOrHyperOs(null, "OS4.0"))
        assertFalse(ScreenOffBridge.isMiuiOrHyperOs(null, null))
        assertFalse(ScreenOffBridge.isMiuiOrHyperOs("", " "))

        assertTrue(
            ScreenOffBridge.isTrustedDesktopToggleSender(
                sdkInt = 37,
                sentFromPackage = null,
                intentSender = "com.miui.home",
                isMiuiHyperOs = true,
            ),
        )
        assertTrue(
            ScreenOffBridge.isTrustedDesktopToggleSender(
                sdkInt = 37,
                sentFromPackage = "",
                intentSender = "com.miui.fliphome",
                isMiuiHyperOs = true,
            ),
        )
        assertFalse(
            "Non-MIUI/HyperOS environments must never fall back to Intent#getSender()",
            ScreenOffBridge.isTrustedDesktopToggleSender(
                sdkInt = 37,
                sentFromPackage = null,
                intentSender = "com.miui.home",
                isMiuiHyperOs = false,
            ),
        )
        assertTrue(
            ScreenOffBridge.isTrustedDesktopToggleSender(
                sdkInt = 33,
                sentFromPackage = null,
                intentSender = "com.miui.home",
                isMiuiHyperOs = true,
            ),
        )
        assertFalse(
            ScreenOffBridge.isTrustedDesktopToggleSender(
                sdkInt = 37,
                sentFromPackage = null,
                intentSender = "com.evil.thirdparty",
                isMiuiHyperOs = true,
            ),
        )
        // If API 34+ sentFromPackage is explicitly non-null and untrusted, NEVER fall back to intentSender
        assertFalse(
            ScreenOffBridge.isTrustedDesktopToggleSender(
                sdkInt = 37,
                sentFromPackage = "com.evil.thirdparty",
                intentSender = "com.miui.home",
                isMiuiHyperOs = true,
            ),
        )
    }

    @Test
    fun sessionGateBindsReqIdIgnoresStaleCancelAndBlocksPostCancelSleep() {
        val gate = ScreenOffSessionGate()
        val t1 = gate.tryBegin(powerKeyReqId = 101L)
        assertNotNull(t1)
        assertTrue(gate.isValid(t1!!))

        // Concurrent session while active is rejected
        assertNull(gate.tryBegin(powerKeyReqId = 102L))

        // Stale / mismatched reqId cancel must NOT touch active session
        assertFalse(gate.cancelMatchingReqId(100L))
        assertFalse(gate.cancelMatchingReqId(0L))
        assertFalse(gate.cancelMatchingReqId(-1L))
        assertTrue(gate.isValid(t1))

        // Matching reqId immediately invalidates session so animation end cannot commit sleepOnce
        assertTrue(gate.cancelMatchingReqId(101L))
        assertFalse(gate.isValid(t1))
        assertFalse(gate.isActive())

        // New session can start cleanly and be cancelled synchronously by wakeup
        val t2 = gate.tryBegin(powerKeyReqId = 102L)
        assertNotNull(t2)
        assertTrue(gate.isValid(t2!!))
        assertTrue(gate.cancelAll())
        assertFalse(gate.isValid(t2))
        assertFalse(gate.cancelMatchingReqId(102L))
    }

    @Test
    fun earlyAodExitCoordinatorDeduplicatesBySessionIdOnlyAfterActualDispatch() {
        val earlyFires = AtomicInteger(0)
        var fireShouldDispatch = true
        var pendingTask: (() -> Unit)? = null
        var scheduledDelay = -1L

        val coord = EarlyAodExitCoordinator(
            scheduleDelayed = { delayMs, task ->
                scheduledDelay = delayMs
                pendingTask = task
                val cancel: () -> Unit = {
                    if (pendingTask === task) pendingTask = null
                }
                cancel
            },
            onEarlyExitFire = {
                if (fireShouldDispatch) {
                    earlyFires.incrementAndGet()
                    true
                } else {
                    false
                }
            },
            earlyDelayMs = 100L,
        )

        // 1. Non-full-AOD / STATE_OFF wake: enters AOD, ACTION_SCREEN_ON schedules early exit at +100ms
        coord.onEnterAod()
        assertTrue(coord.isInAodSession())
        assertTrue(coord.onScreenOn(isNonFullAodOrDisplayOff = true, musicYielding = false))
        assertEquals(100L, scheduledDelay)
        assertNotNull(pendingTask)

        // Fire succeeds -> marks this session as dispatched
        pendingTask?.invoke()
        pendingTask = null
        assertEquals(1, earlyFires.get())
        assertFalse(coord.isInAodSession())

        // Late native doWallpaperBlackAnim(show=true) for SAME session -> deduplicated!
        assertFalse("Late native exit for already-dispatched session must be skipped", coord.onNativeExitAod())
        // Subsequent native call without a new early dispatch is allowed
        assertTrue(coord.onNativeExitAod())

        // 2. If early fire returned false (e.g. music yield intervened / no renderer ran), native exit MUST still run
        fireShouldDispatch = false
        coord.onEnterAod()
        assertTrue(coord.onScreenOn(isNonFullAodOrDisplayOff = true))
        pendingTask?.invoke()
        pendingTask = null
        assertEquals(1, earlyFires.get())
        assertTrue("Undispatched early fire must NOT suppress native exit", coord.onNativeExitAod())
        fireShouldDispatch = true

        // 3. Native exit arrives BEFORE 100ms delay -> cancels early timer, allows native exit once
        coord.onEnterAod()
        assertTrue(coord.onScreenOn(isNonFullAodOrDisplayOff = true))
        assertTrue("Early native exit must be allowed", coord.onNativeExitAod())
        assertNull("Pending early timer must be cancelled on native exit", pendingTask)
        assertEquals(1, earlyFires.get())

        // 4. Full AOD vs non-full AOD + conservative null fallback on Settings read failure
        assertFalse(SpatialAod.isNonFullAodWake(Display.STATE_DOZE_SUSPEND, fullAodSettingOn = true))
        assertFalse(
            "Settings read failure (null) when not STATE_OFF must fall back to native exit",
            SpatialAod.isNonFullAodWake(Display.STATE_DOZE_SUSPEND, fullAodSettingOn = null),
        )
        assertTrue(SpatialAod.isNonFullAodWake(Display.STATE_OFF, fullAodSettingOn = null))
        assertTrue(SpatialAod.isNonFullAodWake(Display.STATE_DOZE_SUSPEND, fullAodSettingOn = false))

        coord.onEnterAod()
        assertFalse(coord.onScreenOn(isNonFullAodOrDisplayOff = false))
        assertTrue(coord.onNativeExitAod())

        // 5. Unlock or immediate re-sleep before 100ms delay cancels early exit cleanly
        coord.onEnterAod()
        assertTrue(coord.onScreenOn(isNonFullAodOrDisplayOff = true))
        coord.onUnlockOrUserPresent()
        assertNull("Unlock must cancel pending early exit", pendingTask)
        assertEquals(1, earlyFires.get())

        coord.onEnterAod()
        assertTrue(coord.onScreenOn(isNonFullAodOrDisplayOff = true))
        coord.onScreenOff()
        assertNull("Screen-off must cancel pending early exit", pendingTask)
        assertEquals(1, earlyFires.get())
    }

    @Test
    fun compatDynamicWallpaperSplitsExclusionAndPowerKeyGate() {
        // Default config: compatDynamicWallpaper is OFF (skipWhenAliveActive == true)
        val defaultCfg = ScreenOffConfig(enabled = true)
        assertFalse(defaultCfg.compatDynamicWallpaper)
        assertFalse(
            "Default non-compat mode must block ScreenOff when Alive is active",
            ScreenOffBridge.isEffectAllowedForConfig(defaultCfg, isPowerSaveMode = false, musicCoverOn = false, activeDynamicChain = "Alive"),
        )
        assertTrue(
            "Default non-compat mode allows ScreenOff when no dynamic wallpaper is active",
            ScreenOffBridge.isEffectAllowedForConfig(defaultCfg, isPowerSaveMode = false, musicCoverOn = false, activeDynamicChain = null),
        )

        // Compat mode ON: encodes/decodes cleanly and allows Alive / AliveDynamic / Infinity
        val compatCfg = defaultCfg.withCompatDynamicWallpaper(true)
        assertTrue(compatCfg.compatDynamicWallpaper)
        assertTrue(ScreenOffConfig.decode(compatCfg.encode()).compatDynamicWallpaper)

        for (chain in listOf("Alive", "AliveDynamic", "Infinity")) {
            val allowed = ScreenOffBridge.isEffectAllowedForConfig(
                compatCfg,
                isPowerSaveMode = false,
                musicCoverOn = false,
                activeDynamicChain = chain,
            )
            assertTrue("Compat mode must allow ScreenOff alongside $chain", allowed)
        }

        // LPM and music cover still block ScreenOff even in compat mode
        assertFalse(
            ScreenOffBridge.isEffectAllowedForConfig(compatCfg, isPowerSaveMode = true, musicCoverOn = false, activeDynamicChain = "Alive"),
        )
        assertFalse(
            ScreenOffBridge.isEffectAllowedForConfig(compatCfg, isPowerSaveMode = false, musicCoverOn = true, activeDynamicChain = "Infinity"),
        )

        // Power-key system_server gate property helper
        assertFalse(ScreenOffPrefs.shouldEnablePowerKeyTakeover(ScreenOffConfig(enabled = false), hasConflictingDynamicWallpaper = false))
        assertFalse(ScreenOffPrefs.shouldEnablePowerKeyTakeover(defaultCfg, hasConflictingDynamicWallpaper = true))
        assertTrue(ScreenOffPrefs.shouldEnablePowerKeyTakeover(defaultCfg, hasConflictingDynamicWallpaper = false))
        assertTrue(ScreenOffPrefs.shouldEnablePowerKeyTakeover(compatCfg, hasConflictingDynamicWallpaper = true))
    }

    @Test
    fun postSleepDismissPolicyHandlesOffNormalFullAodAndSettingsError() {
        // 1. 关 AOD (doze_always_on = 0)：无论静态还是动态壁纸均在 ACTION_SCREEN_OFF / STATE_OFF 立即硬撤
        val offStatic = ScreenOffBridge.resolvePostSleepDismissPolicy(
            dozeAlwaysOn = false,
            fullScreenAodOn = false,
            activeCompatChain = null,
        )
        assertEquals(PostSleepDismissMode.IMMEDIATE_ON_SCREEN_OFF, offStatic.mode)
        assertEquals(0L, offStatic.coverDelayMs)
        assertFalse(offStatic.allowEarlyFinishHook)

        val offDynamic = ScreenOffBridge.resolvePostSleepDismissPolicy(
            dozeAlwaysOn = false,
            fullScreenAodOn = true,
            activeCompatChain = "Alive",
        )
        assertEquals(PostSleepDismissMode.IMMEDIATE_ON_SCREEN_OFF, offDynamic.mode)

        // 2. 普通 AOD (doze_always_on = 1, full_screen_aod_on = 0)：
        //    静态 / Infinity / AliveDynamic 进 DOZE 立即 220ms 淡出；Alive 照片遮盖 350ms 且支持早期收口
        val normalStatic = ScreenOffBridge.resolvePostSleepDismissPolicy(
            dozeAlwaysOn = true,
            fullScreenAodOn = false,
            activeCompatChain = null,
        )
        assertEquals(PostSleepDismissMode.WAIT_DOZE_THEN_FADE, normalStatic.mode)
        assertEquals(0L, normalStatic.coverDelayMs)
        assertFalse(normalStatic.allowEarlyFinishHook)

        val normalInf = ScreenOffBridge.resolvePostSleepDismissPolicy(
            dozeAlwaysOn = true,
            fullScreenAodOn = false,
            activeCompatChain = "Infinity",
        )
        assertEquals(PostSleepDismissMode.WAIT_DOZE_THEN_FADE, normalInf.mode)
        assertEquals(0L, normalInf.coverDelayMs)

        val normalAlive = ScreenOffBridge.resolvePostSleepDismissPolicy(
            dozeAlwaysOn = true,
            fullScreenAodOn = false,
            activeCompatChain = "Alive",
        )
        assertEquals(PostSleepDismissMode.WAIT_DOZE_THEN_FADE, normalAlive.mode)
        assertEquals(350L, normalAlive.coverDelayMs)
        assertTrue(normalAlive.allowEarlyFinishHook)

        // 3. 全屏 AOD (doze_always_on = 1, full_screen_aod_on = 1)：
        //    静态与动态壁纸统一等待 DOZE 并至少遮盖 900ms。提前收口不得打断这段遮盖。
        for (chain in listOf(null, "Alive", "AliveDynamic", "Infinity")) {
            val fullPolicy = ScreenOffBridge.resolvePostSleepDismissPolicy(
                dozeAlwaysOn = true,
                fullScreenAodOn = true,
                activeCompatChain = chain,
            )
            assertEquals(PostSleepDismissMode.WAIT_DOZE_THEN_FADE, fullPolicy.mode)
            assertEquals(900L, fullPolicy.coverDelayMs)
            assertTrue(fullPolicy.allowEarlyFinishHook)
        }

        // 4. Settings 读取异常 (dozeAlwaysOn == null)：保守走 WAIT_DOZE_THEN_FADE + 超时保险丝，不盲目硬撤闪屏
        val errStatic = ScreenOffBridge.resolvePostSleepDismissPolicy(
            dozeAlwaysOn = null,
            fullScreenAodOn = null,
            activeCompatChain = null,
        )
        assertEquals(PostSleepDismissMode.WAIT_DOZE_THEN_FADE, errStatic.mode)
        assertEquals(0L, errStatic.coverDelayMs)
        assertFalse(errStatic.allowEarlyFinishHook)

        val errAlive = ScreenOffBridge.resolvePostSleepDismissPolicy(
            dozeAlwaysOn = null,
            fullScreenAodOn = null,
            activeCompatChain = "Alive",
        )
        assertEquals(PostSleepDismissMode.WAIT_DOZE_THEN_FADE, errAlive.mode)
        assertEquals(350L, errAlive.coverDelayMs)
        assertTrue(errAlive.allowEarlyFinishHook)
    }

    @Test
    fun tapMonitorCoordinatorSerializesRapidScreenOffOnAndUnavailableState() {
        val queue = ArrayDeque<() -> Unit>()
        var desired = true
        var startResult = true
        val startCount = AtomicInteger(0)
        val disposeCount = AtomicInteger(0)
        val clearCount = AtomicInteger(0)

        val coordinator = TapMonitorCoordinator(
            enqueue = { queue.addLast(it) },
            isDesiredActive = { desired },
            onStart = {
                startCount.incrementAndGet()
                startResult
            },
            onDispose = { disposeCount.incrementAndGet() },
            onClearTracker = { clearCount.incrementAndGet() },
        )

        // 1. Initial start
        coordinator.requestSync()
        while (queue.isNotEmpty()) queue.removeFirst().invoke()
        assertTrue(coordinator.isActive())
        assertEquals(1, startCount.get())
        assertEquals(0, disposeCount.get())

        // 2. Rapid screen-off followed by screen-on before handler drains -> stays active, no dispose clobber
        desired = false
        coordinator.requestSync(clearIfInactive = true)
        desired = true
        coordinator.requestSync(clearIfInactive = false)
        while (queue.isNotEmpty()) queue.removeFirst().invoke()
        assertTrue("Rapid off->on must converge to active", coordinator.isActive())
        assertEquals(1, startCount.get())
        assertEquals(0, disposeCount.get())
        assertEquals(0, clearCount.get())

        // 3. Real screen-off drains cleanly and clears tracker
        desired = false
        coordinator.requestSync(clearIfInactive = true)
        while (queue.isNotEmpty()) queue.removeFirst().invoke()
        assertFalse(coordinator.isActive())
        assertEquals(1, disposeCount.get())
        assertEquals(1, clearCount.get())

        // 4. Subsequent start failure marks unavailable and stops retrying
        desired = true
        startResult = false
        coordinator.requestSync()
        coordinator.requestSync()
        while (queue.isNotEmpty()) queue.removeFirst().invoke()
        assertFalse(coordinator.isActive())
        assertTrue(coordinator.isUnavailable())
        assertEquals(2, startCount.get())
    }

    @Test
    fun bridgeBroadcastPermissionsSupportNonSystemUidSystemUiBidirectionally() {
        val modulePkg = "com.xtg.hyperextremealive"

        // 1. 模块 App -> com.android.systemui（独立 UID 10231 不持有 PERM_VIVO_BRIDGE）：receiverPermission 必须为 null
        assertNull(
            "Broadcast to com.android.systemui must NOT require PERM_VIVO_BRIDGE on receiver",
            VivoPresetStore.resolveBridgeReceiverPermission("com.android.systemui", modulePkg),
        )

        // 2. App/SystemUI -> 模块自身（如 :vivo_wallpaper）：receiverPermission 保持 PERM_VIVO_BRIDGE
        assertEquals(
            VivoPresetStore.PERM_VIVO_BRIDGE,
            VivoPresetStore.resolveBridgeReceiverPermission(modulePkg, modulePkg),
        )

        // 3. SystemUI (UID 10231) -> VivoWallpaperService 反向回执：接收端不得要求 PERM_VIVO_BRIDGE，改用 STATUS_BAR_SERVICE
        assertEquals(
            PowerKeyBridgeProtocol.PERM_SYSTEM_UI_BRIDGE,
            VivoWallpaperService.resolveSystemUiSenderPermission(),
        )
        assertTrue(
            VivoWallpaperService.resolveSystemUiSenderPermission() != VivoPresetStore.PERM_VIVO_BRIDGE,
        )
        assertEquals(
            VivoPresetStore.PERM_VIVO_BRIDGE,
            VivoWallpaperService.resolveModuleSenderPermission(),
        )
        // 校验独立 UID 10231 的 SystemUI 身份被放行，第三方伪造包被拒绝
        assertTrue(
            VivoWallpaperService.isTrustedSystemUiBridgeSender(
                sentFromUid = 10231,
                sentFromPackage = "com.android.systemui",
                intentSender = null,
            ),
        )
        assertTrue(
            VivoWallpaperService.isTrustedSystemUiBridgeSender(
                sentFromUid = 10231,
                sentFromPackage = null,
                intentSender = "com.android.systemui",
            ),
        )
        assertFalse(
            VivoWallpaperService.isTrustedSystemUiBridgeSender(
                sentFromUid = 10555,
                sentFromPackage = "com.evil.fake",
                intentSender = "com.evil.fake",
            ),
        )
        assertTrue(
            VivoWallpaperService.isTrustedModuleBridgeSender(
                sentFromUid = 10400,
                myUid = 10400,
                sentFromPackage = null,
                modulePackage = modulePkg,
            ),
        )
        assertFalse(
            VivoWallpaperService.isTrustedModuleBridgeSender(
                sentFromUid = 10555,
                myUid = 10400,
                sentFromPackage = "com.evil.fake",
                modulePackage = modulePkg,
            ),
        )

        // 4. system_server <-> com.android.systemui：绝不使用 PERM_VIVO_BRIDGE，校验 UID 1000 / android / systemui
        assertTrue(PowerKeyBridgeProtocol.PERM_SYSTEM_UI_BRIDGE != VivoPresetStore.PERM_VIVO_BRIDGE)
        assertEquals("android.permission.STATUS_BAR_SERVICE", PowerKeyBridgeProtocol.PERM_SYSTEM_UI_BRIDGE)
        assertTrue(PowerKeyBridgeProtocol.isTrustedSystemServerSender(sentFromUid = 1000, sentFromPackage = null))
        assertTrue(PowerKeyBridgeProtocol.isTrustedSystemServerSender(sentFromUid = -1, sentFromPackage = "android"))
        assertFalse(PowerKeyBridgeProtocol.isTrustedSystemServerSender(sentFromUid = 10231, sentFromPackage = "com.evil.fake"))
        assertTrue(PowerKeyBridgeProtocol.isTrustedSystemUiSender("com.android.systemui"))
        assertFalse(PowerKeyBridgeProtocol.isTrustedSystemUiSender("com.evil.fake"))
    }

    @Test
    fun initialConfigPullTriggersOnUserUnlockedAndThrottlesFailureLogs() {
        assertTrue(ScreenOffBridge.shouldTriggerInitialPullOnSystemAction(Intent.ACTION_USER_UNLOCKED))
        assertTrue(ScreenOffBridge.shouldTriggerInitialPullOnSystemAction(Intent.ACTION_SCREEN_ON))
        assertTrue(ScreenOffBridge.shouldTriggerInitialPullOnSystemAction(Intent.ACTION_USER_PRESENT))
        assertFalse(ScreenOffBridge.shouldTriggerInitialPullOnSystemAction(Intent.ACTION_SCREEN_OFF))
        assertFalse(ScreenOffBridge.shouldTriggerInitialPullOnSystemAction(null))

        val throttle = PullFailureLogThrottle(minIntervalMs = 15_000L)
        assertTrue("First failure must log immediately", throttle.shouldLog(10_000L))
        assertFalse("Repeat failure inside 15s window must be suppressed", throttle.shouldLog(20_000L))
        assertFalse("Boundary at 14999ms must still be suppressed", throttle.shouldLog(24_999L))
        assertTrue("Failure after 15s window must log again", throttle.shouldLog(25_000L))
        throttle.reset()
        assertTrue("Reset after success allows immediate logging if needed again", throttle.shouldLog(25_100L))
    }

    @Test
    fun waitDozeHoldTrackerDismissesSilentlyOnStableStateOffAndResetsOnBounce() {
        // Case 1: Transient STATE_OFF (< 700ms) followed by STATE_DOZE -> enters smooth DOZE fade
        val normalAod = WaitDozeHoldTracker(holdStartUptimeMs = 1000L, stableOffThresholdMs = 700L, maxHoldMs = 2200L)
        assertEquals(WaitDozeHoldAction.KEEP_WAITING, normalAod.evaluate(Display.STATE_ON, 1060L))
        assertEquals(WaitDozeHoldAction.KEEP_WAITING, normalAod.evaluate(Display.STATE_OFF, 1100L))
        assertEquals(WaitDozeHoldAction.KEEP_WAITING, normalAod.evaluate(Display.STATE_OFF, 1450L))
        assertEquals(WaitDozeHoldAction.ENTER_DOZE_FADE, normalAod.evaluate(Display.STATE_DOZE, 1500L))

        // Case 2: Pocket proximity / tap-to-show AOD stays continuously in STATE_OFF >= 700ms -> early silent dismiss
        val pocketOff = WaitDozeHoldTracker(holdStartUptimeMs = 2000L, stableOffThresholdMs = 700L, maxHoldMs = 2200L)
        assertEquals(WaitDozeHoldAction.KEEP_WAITING, pocketOff.evaluate(Display.STATE_OFF, 2060L))
        assertEquals(WaitDozeHoldAction.KEEP_WAITING, pocketOff.evaluate(Display.STATE_OFF, 2759L))
        assertEquals(WaitDozeHoldAction.SILENT_DISMISS_STABLE_OFF, pocketOff.evaluate(Display.STATE_OFF, 2760L))

        // Case 3: STATE_OFF interrupted by STATE_ON / null resets continuous counter
        val bounce = WaitDozeHoldTracker(holdStartUptimeMs = 3000L, stableOffThresholdMs = 700L, maxHoldMs = 2200L)
        assertEquals(WaitDozeHoldAction.KEEP_WAITING, bounce.evaluate(Display.STATE_OFF, 3100L))
        assertEquals(WaitDozeHoldAction.KEEP_WAITING, bounce.evaluate(Display.STATE_OFF, 3600L))
        assertEquals(WaitDozeHoldAction.KEEP_WAITING, bounce.evaluate(Display.STATE_ON, 3650L))
        assertEquals(WaitDozeHoldAction.KEEP_WAITING, bounce.evaluate(Display.STATE_OFF, 3700L))
        assertEquals(WaitDozeHoldAction.KEEP_WAITING, bounce.evaluate(Display.STATE_OFF, 4399L))
        assertEquals(WaitDozeHoldAction.SILENT_DISMISS_STABLE_OFF, bounce.evaluate(Display.STATE_OFF, 4400L))

        // Case 4: Never enters DOZE or stable STATE_OFF -> falls back to TIMEOUT_FADE at 2200ms
        val stuckOn = WaitDozeHoldTracker(holdStartUptimeMs = 5000L, stableOffThresholdMs = 700L, maxHoldMs = 2200L)
        assertEquals(WaitDozeHoldAction.KEEP_WAITING, stuckOn.evaluate(Display.STATE_ON, 7199L))
        assertEquals(WaitDozeHoldAction.TIMEOUT_FADE, stuckOn.evaluate(Display.STATE_ON, 7200L))
    }
}
