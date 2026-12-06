package com.frederic22.hyperextreme.hook.screenoff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerKeyScreenOffHookTest {

    private class FakePwmApi37 {
        @Suppress("unused")
        fun powerPress(eventTime: Long, count: Int, displayId: Int) = Unit

        @Suppress("unused")
        fun goToSleep(eventTime: Long, reason: Int, flags: Int) = Unit

        @Suppress("unused")
        fun startedGoingToSleep(displayGroupId: Int, why: Int) = Unit
    }

    private class FakePwmApi33 {
        @Suppress("unused")
        fun powerPress(eventTime: Long, count: Int, beganFromNonInteractive: Boolean) = Unit

        @Suppress("unused")
        fun sleepDefaultDisplay(eventTime: Long, reason: Int, flags: Int) = Unit

        @Suppress("unused")
        fun startedGoingToSleep(displayGroupId: Int, why: Int) = Unit
    }

    private class FakePwmFromPowerButton {
        @Suppress("unused")
        fun powerPress(eventTime: Long, count: Int, displayId: Int) = Unit

        @Suppress("unused", "FunctionOnlyReturningConstant")
        fun sleepDefaultDisplayFromPowerButton(eventTime: Long, flags: Int): Boolean = false

        @Suppress("unused")
        fun startedGoingToSleep(displayGroupId: Int, why: Int) = Unit
    }

    private class FakePwmVoidSleepPlusBooleanOuter {
        @Suppress("unused")
        fun powerPress(eventTime: Long, count: Int, displayId: Int) = Unit

        @Suppress("unused")
        fun goToSleep(eventTime: Long, reason: Int, flags: Int) = Unit

        @Suppress("unused", "FunctionOnlyReturningConstant")
        fun sleepDefaultDisplayFromPowerButton(eventTime: Long, flags: Int): Boolean = false

        @Suppress("unused")
        fun startedGoingToSleep(displayGroupId: Int, why: Int) = Unit
    }

    private class FakePwmApi33SingleStartedSleep {
        @Suppress("unused")
        fun powerPress(eventTime: Long, count: Int, beganFromNonInteractive: Boolean) = Unit

        @Suppress("unused")
        fun goToSleep(eventTime: Long, reason: Int, flags: Int) = Unit

        @Suppress("unused")
        fun startedGoingToSleep(reason: Int) = Unit
    }

    private class FakePwmIncompleteNoSleep {
        @Suppress("unused")
        fun powerPress(eventTime: Long, count: Int, displayId: Int) = Unit

        @Suppress("unused")
        fun startedGoingToSleep(displayGroupId: Int, why: Int) = Unit
    }

    private class FakePwmIncompleteNoStartedSleep {
        @Suppress("unused")
        fun powerPress(eventTime: Long, count: Int, displayId: Int) = Unit

        @Suppress("unused")
        fun goToSleep(eventTime: Long, reason: Int, flags: Int) = Unit
    }

    @Test
    fun signatureResolverMatchesApi33To37PairsAndRejectsIncompleteHosts() {
        val spec37 = PowerKeySignatureResolver.resolve(FakePwmApi37::class.java)
        assertTrue(spec37.isComplete())
        assertEquals(1, spec37.powerPressMethods.size)
        assertEquals(1, spec37.sleepMethods.size)
        assertEquals(SleepSignatureKind.TIME_REASON_FLAGS, spec37.sleepMethods[0].kind)

        val spec33 = PowerKeySignatureResolver.resolve(FakePwmApi33::class.java)
        assertTrue(spec33.isComplete())
        assertEquals(1, spec33.powerPressMethods.size)
        assertEquals("sleepDefaultDisplay", spec33.sleepMethods[0].method.name)

        val specPb = PowerKeySignatureResolver.resolve(FakePwmFromPowerButton::class.java)
        assertFalse(
            "boolean sleepDefaultDisplayFromPowerButton must not be taken over",
            specPb.isComplete(),
        )
        assertTrue(specPb.sleepMethods.isEmpty())

        val specMixed = PowerKeySignatureResolver.resolve(FakePwmVoidSleepPlusBooleanOuter::class.java)
        assertTrue(specMixed.isComplete())
        assertEquals(1, specMixed.sleepMethods.size)
        assertEquals("goToSleep", specMixed.sleepMethods[0].method.name)
        assertEquals(Void.TYPE, specMixed.sleepMethods[0].method.returnType)

        val spec33Single = PowerKeySignatureResolver.resolve(FakePwmApi33SingleStartedSleep::class.java)
        assertTrue(spec33Single.isComplete())
        assertEquals(1, spec33Single.startedGoingToSleepMethods.size)
        assertEquals(1, spec33Single.startedGoingToSleepMethods[0].parameterCount)

        assertFalse(PowerKeySignatureResolver.resolve(FakePwmIncompleteNoSleep::class.java).isComplete())
        assertFalse(PowerKeySignatureResolver.resolve(FakePwmIncompleteNoStartedSleep::class.java).isComplete())
    }

    @Test
    fun dualPointCoordinationOnlyInterceptsShortPressReasonPowerButtonWhenEnabled() {
        var enabled = true
        val now = 1000L
        val dispatched = mutableListOf<Triple<Long, Long, Int>>()
        var ackWatchdogScheduled = 0
        val fallbacks = mutableListOf<Pair<Long, Int>>()

        val sm = PowerKeyHandoffStateMachine(
            isEnabled = { enabled },
            nowUptimeMs = { now },
            scheduleWatchdog = { _, _, isFinal, _ ->
                if (!isFinal) ackWatchdogScheduled++
                {}
            },
            dispatchSleepToSystemUi = { id, et, fl ->
                dispatched.add(Triple(id, et, fl))
                true
            },
            dispatchCancelToSystemUi = {},
            executeFallbackSleep = { et, fl -> fallbacks.add(et to fl) },
        )

        // 1. Outside powerPress(count=1) (e.g. powerLongPress) -> must NOT intercept
        assertFalse(sm.onGoToSleepIntercept(1000L, PowerKeyBridgeProtocol.GO_TO_SLEEP_REASON_POWER_BUTTON, 0))

        // 2. Multi-press (count=2) -> must NOT intercept
        val multi = sm.enterShortPowerPress(count = 2)
        assertFalse(multi)
        assertFalse(sm.onGoToSleepIntercept(1010L, PowerKeyBridgeProtocol.GO_TO_SLEEP_REASON_POWER_BUTTON, 0))
        sm.exitShortPowerPress(multi)

        // 3. Short press (count=1) but non-power reason -> must NOT intercept
        val short1 = sm.enterShortPowerPress(count = 1)
        assertTrue(short1)
        assertFalse(sm.onGoToSleepIntercept(1020L, /* timeout */ 2, 0))
        sm.exitShortPowerPress(short1)

        // 4. Short press (count=1) + reason=4 but gate disabled -> must NOT intercept
        enabled = false
        val short2 = sm.enterShortPowerPress(count = 1)
        assertFalse(sm.onGoToSleepIntercept(1030L, PowerKeyBridgeProtocol.GO_TO_SLEEP_REASON_POWER_BUTTON, 0))
        sm.exitShortPowerPress(short2)

        // 5. Short press (count=1) + reason=4 + gate enabled -> intercepts and dispatches
        enabled = true
        val short3 = sm.enterShortPowerPress(count = 1)
        assertTrue(sm.onGoToSleepIntercept(1040L, PowerKeyBridgeProtocol.GO_TO_SLEEP_REASON_POWER_BUTTON, 1))
        sm.exitShortPowerPress(short3)

        assertEquals(1, dispatched.size)
        assertEquals(1040L, dispatched[0].second)
        assertEquals(1, dispatched[0].third)
        assertEquals(1, ackWatchdogScheduled)
        assertTrue(fallbacks.isEmpty())
    }

    @Test
    fun ackWatchdogSwitchesToFinalSleepWatchdogAndFiresFallbackIfSystemNeverSleeps() {
        val now = 2000L
        var ackCallback: (() -> Unit)? = null
        var finalCallback: (() -> Unit)? = null
        var lastFinalDelay = -1L
        var ackCancelledCount = 0
        var finalCancelledCount = 0
        val fallbacks = mutableListOf<Pair<Long, Int>>()
        val sentIds = mutableListOf<Long>()

        val sm = PowerKeyHandoffStateMachine(
            isEnabled = { true },
            nowUptimeMs = { now },
            scheduleWatchdog = { _, delayMs, isFinal, onTimeout ->
                if (!isFinal) {
                    assertEquals(PowerKeyBridgeProtocol.WATCHDOG_TIMEOUT_MS, delayMs)
                    ackCallback = onTimeout
                    { ackCancelledCount++ }
                } else {
                    lastFinalDelay = delayMs
                    finalCallback = onTimeout
                    { finalCancelledCount++ }
                }
            },
            dispatchSleepToSystemUi = { id, _, _ ->
                sentIds.add(id)
                true
            },
            dispatchCancelToSystemUi = {},
            executeFallbackSleep = { et, fl -> fallbacks.add(et to fl) },
        )

        // Case A: 300ms ACK watchdog expires -> executes fallback sleep once
        val e1 = sm.enterShortPowerPress(1)
        assertTrue(sm.onGoToSleepIntercept(2010L, PowerKeyBridgeProtocol.GO_TO_SLEEP_REASON_POWER_BUTTON, 0))
        sm.exitShortPowerPress(e1)
        ackCallback!!.invoke()
        assertEquals(listOf(2010L to 0), fallbacks)
        assertFalse(sm.hasPendingHandoff())

        // Case B: SystemUI NACK (accepted=false) -> cancels ACK watchdog & executes fallback immediately
        fallbacks.clear()
        val e2 = sm.enterShortPowerPress(1)
        assertTrue(sm.onGoToSleepIntercept(2500L, PowerKeyBridgeProtocol.GO_TO_SLEEP_REASON_POWER_BUTTON, 2))
        sm.exitShortPowerPress(e2)
        sm.onSystemUiAck(sentIds.last(), accepted = false)
        assertEquals(1, ackCancelledCount)
        assertEquals(listOf(2500L to 2), fallbacks)
        assertFalse(sm.hasPendingHandoff())

        // Case C: SystemUI ACK (accepted=true, dur=1500ms) -> cancels ACK watchdog AND arms 2300ms final sleep watchdog
        fallbacks.clear()
        val e3 = sm.enterShortPowerPress(1)
        assertTrue(sm.onGoToSleepIntercept(3000L, PowerKeyBridgeProtocol.GO_TO_SLEEP_REASON_POWER_BUTTON, 0))
        sm.exitShortPowerPress(e3)
        sm.onSystemUiAck(sentIds.last(), accepted = true, animDurationMs = 1500L)
        assertEquals(2, ackCancelledCount)
        assertEquals(2300L, lastFinalDelay)
        assertTrue(sm.isAwaitingFinalSleep())
        assertTrue(fallbacks.isEmpty())

        // Stale ACK watchdog firing after ACK is ignored
        ackCallback!!.invoke()
        assertTrue(fallbacks.isEmpty())

        // If SystemUI hangs and system never enters sleep, final sleep watchdog fires fallback once!
        finalCallback!!.invoke()
        assertEquals(listOf(3000L to 0), fallbacks)
        assertFalse(sm.hasPendingHandoff())

        // Case D: Normal completion -> startedGoingToSleep() cancels final sleep watchdog without fallback
        fallbacks.clear()
        val e4 = sm.enterShortPowerPress(1)
        assertTrue(sm.onGoToSleepIntercept(6000L, PowerKeyBridgeProtocol.GO_TO_SLEEP_REASON_POWER_BUTTON, 0))
        sm.exitShortPowerPress(e4)
        sm.onSystemUiAck(sentIds.last(), accepted = true, animDurationMs = 1200L)
        assertEquals(2000L, lastFinalDelay)
        sm.onStartedGoingToSleep()
        assertEquals(1, finalCancelledCount)
        assertFalse(sm.hasPendingHandoff())
        // Stale final watchdog firing after sleep started must be ignored
        finalCallback!!.invoke()
        assertTrue(fallbacks.isEmpty())
    }

    @Test
    fun confirmedSecondShortPowerPressCancelsBothWatchdogsWithoutInterferingWithMultiPress() {
        var now = 5000L
        var ackCancelled = false
        var finalCancelled = false
        val cancels = mutableListOf<Long>()
        val fallbacks = mutableListOf<Pair<Long, Int>>()
        val sentIds = mutableListOf<Long>()

        val sm = PowerKeyHandoffStateMachine(
            isEnabled = { true },
            nowUptimeMs = { now },
            scheduleWatchdog = { _, _, isFinal, _ ->
                if (isFinal) {
                    { finalCancelled = true }
                } else {
                    { ackCancelled = true }
                }
            },
            dispatchSleepToSystemUi = { id, _, _ ->
                sentIds.add(id)
                true
            },
            dispatchCancelToSystemUi = { id -> cancels.add(id) },
            executeFallbackSleep = { et, fl -> fallbacks.add(et to fl) },
        )

        val entered = sm.enterShortPowerPress(1)
        assertTrue(sm.onGoToSleepIntercept(5000L, PowerKeyBridgeProtocol.GO_TO_SLEEP_REASON_POWER_BUTTON, 0))
        sm.exitShortPowerPress(entered)
        sm.onSystemUiAck(sentIds.single(), accepted = true, animDurationMs = 1500L)
        assertTrue(ackCancelled)

        // Multi-press (count=2, e.g. double-press camera / SOS) must NOT be consumed as cancel
        now = 5150L
        assertFalse(sm.tryCancelPendingOnShortPowerPress(count = 2))
        assertTrue(sm.hasPendingHandoff())

        // Confirmed second ordinary short press (count=1) cancels final watchdog & sends matching reqId cancel
        now = 5220L
        assertTrue(sm.tryCancelPendingOnShortPowerPress(count = 1))
        assertTrue(finalCancelled)
        assertEquals(listOf(sentIds.single()), cancels)
        assertTrue("Cancelling mid-animation must never trigger fallback sleep", fallbacks.isEmpty())
        assertFalse(sm.hasPendingHandoff())

        // Subsequent short press when idle is NOT consumed as cancel
        assertFalse(sm.tryCancelPendingOnShortPowerPress(count = 1))
    }

    @Test
    fun secondaryDisplayPowerPressAndDisplayGroupSleepAreIgnored() {
        // API 34-37 powerPress(eventTime, count, displayId): only DEFAULT_DISPLAY (0) is eligible
        assertTrue(PowerKeyScreenOffHook.isDefaultDisplayPowerPress(0))
        // API 33 powerPress(eventTime, count, beganFromNonInteractive): Boolean 3rd arg is eligible
        assertTrue(PowerKeyScreenOffHook.isDefaultDisplayPowerPress(false))
        assertTrue(PowerKeyScreenOffHook.isDefaultDisplayPowerPress(true))
        assertTrue(PowerKeyScreenOffHook.isDefaultDisplayPowerPress(null))
        // Secondary / rear / external displays must be bypassed
        assertFalse(PowerKeyScreenOffHook.isDefaultDisplayPowerPress(1))
        assertFalse(PowerKeyScreenOffHook.isDefaultDisplayPowerPress(2))
        assertFalse(PowerKeyScreenOffHook.isDefaultDisplayPowerPress(-1))

        // API 33 startedGoingToSleep(int reason): global completion, reason=4 is not a display group filter
        assertTrue(PowerKeyScreenOffHook.isDefaultDisplayGroupSleep(paramCount = 1, firstArg = 4))
        assertTrue(PowerKeyScreenOffHook.isDefaultDisplayGroupSleep(paramCount = 1, firstArg = 0))

        // startedGoingToSleep(displayGroupId, why): only DEFAULT_DISPLAY_GROUP (0) cancels main watchdogs
        assertTrue(PowerKeyScreenOffHook.isDefaultDisplayGroupSleep(0))
        assertTrue(PowerKeyScreenOffHook.isDefaultDisplayGroupSleep(null))
        assertFalse(PowerKeyScreenOffHook.isDefaultDisplayGroupSleep(1))
        assertFalse(PowerKeyScreenOffHook.isDefaultDisplayGroupSleep(2))
        assertFalse(PowerKeyScreenOffHook.isDefaultDisplayGroupSleep(-1))

        // End-to-end guard check: a secondary display group sleep event must NOT clear main handoff
        var finalCancelled = false
        val sm = PowerKeyHandoffStateMachine(
            isEnabled = { true },
            nowUptimeMs = { 9000L },
            scheduleWatchdog = { _, _, isFinal, _ ->
                if (isFinal) {
                    { finalCancelled = true }
                } else {
                    {}
                }
            },
            dispatchSleepToSystemUi = { _, _, _ -> true },
            dispatchCancelToSystemUi = {},
            executeFallbackSleep = { _, _ -> },
        )
        val entered = sm.enterShortPowerPress(1)
        assertTrue(sm.onGoToSleepIntercept(9000L, PowerKeyBridgeProtocol.GO_TO_SLEEP_REASON_POWER_BUTTON, 0))
        sm.exitShortPowerPress(entered)
        sm.onSystemUiAck(1L, accepted = true, animDurationMs = 1000L)
        assertTrue(sm.isAwaitingFinalSleep())

        // Simulate startedGoingToSleep(displayGroupId = 1): guard rejects -> state machine stays armed
        if (PowerKeyScreenOffHook.isDefaultDisplayGroupSleep(1)) {
            sm.onStartedGoingToSleep()
        }
        assertFalse(finalCancelled)
        assertTrue(sm.isAwaitingFinalSleep())

        // Simulate startedGoingToSleep(displayGroupId = 0): guard passes -> final watchdog cancelled
        if (PowerKeyScreenOffHook.isDefaultDisplayGroupSleep(0)) {
            sm.onStartedGoingToSleep()
        }
        assertTrue(finalCancelled)
        assertFalse(sm.hasPendingHandoff())
    }
}
