package com.frederic22.hyperextreme.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AodGuardTest {

    @Test
    fun alreadyEnabled_doesNotRunRootCommand() {
        val commands = mutableListOf<String>()
        val result = AodGuard.evaluateAndRestore(
            disableScreenOff = { false },
            readDoze = { 1 },
            readUserSet = { 1 },
            runRoot = { cmd ->
                commands.add(cmd)
                true
            },
        )
        assertTrue(result.enabled)
        assertFalse(result.autoRestored)
        assertTrue(commands.isEmpty())
        assertEquals(1, result.beforeDozeAlwaysOn)
        assertEquals(1, result.afterDozeAlwaysOn)
    }

    @Test
    fun disabledWithUserSetOne_restoresOnlyDozeAlwaysOn() {
        var doze = 0
        val commands = mutableListOf<String>()
        val result = AodGuard.evaluateAndRestore(
            disableScreenOff = { true },
            readDoze = { doze },
            readUserSet = { 1 },
            runRoot = { cmd ->
                commands.add(cmd)
                doze = 1
                true
            },
        )
        assertTrue(result.enabled)
        assertTrue(result.autoRestored)
        assertTrue(result.screenOffDisabled)
        assertEquals(listOf("settings put --user current secure doze_always_on 1"), commands)
        assertEquals(0, result.beforeDozeAlwaysOn)
        assertEquals(1, result.afterDozeAlwaysOn)
    }

    @Test
    fun disabledWithUserSetZero_restoresBothKeysWithoutTouchingShowStyle() {
        var doze = 0
        var userSet = 0
        val commands = mutableListOf<String>()
        val result = AodGuard.evaluateAndRestore(
            disableScreenOff = { false },
            readDoze = { doze },
            readUserSet = { userSet },
            readFullScreen = { 0 },
            readShowStyle = { 0 },
            runRoot = { cmd ->
                commands.add(cmd)
                doze = 1
                userSet = 1
                true
            },
        )
        assertTrue(result.enabled)
        assertTrue(result.autoRestored)
        assertEquals(
            listOf("settings put --user current secure doze_always_on 1; settings put --user current secure aod_mode_user_set 1"),
            commands,
        )
        assertFalse(commands.single().contains("aod_show_style"))
        assertEquals(0, result.beforeUserSet)
        assertEquals(1, result.afterUserSet)
        assertEquals(0, result.fullScreenAodOn)
        assertEquals(0, result.aodShowStyle)
    }

    @Test
    fun rootFailure_returnsNotEnabledAndDoesNotDisableScreenOff() {
        var screenOffDisableCalled = false
        val result = AodGuard.evaluateAndRestore(
            disableScreenOff = {
                screenOffDisableCalled = true
                true
            },
            readDoze = { 0 },
            readUserSet = { -1 },
            runRoot = { false },
        )
        assertFalse(result.enabled)
        assertFalse(result.autoRestored)
        assertFalse(result.screenOffDisabled)
        assertFalse("ScreenOff FX must not be disabled when AOD restore fails", screenOffDisableCalled)
        assertEquals(0, result.afterDozeAlwaysOn)
    }

    @Test
    fun readError_doesNotBlindlyWriteRootOrDisableScreenOff() {
        val commands = mutableListOf<String>()
        var screenOffDisableCalled = false
        val result = AodGuard.evaluateAndRestore(
            disableScreenOff = {
                screenOffDisableCalled = true
                true
            },
            readDoze = { null },
            readUserSet = { null },
            runRoot = { cmd ->
                commands.add(cmd)
                true
            },
        )
        assertFalse(result.enabled)
        assertFalse(result.autoRestored)
        assertTrue(result.readError)
        assertTrue("Read error must not blindly run settings put", commands.isEmpty())
        assertFalse("Read error must not disable ScreenOff FX", screenOffDisableCalled)
        assertEquals(-1, result.beforeDozeAlwaysOn)
        assertEquals(-1, result.afterDozeAlwaysOn)
    }
}
