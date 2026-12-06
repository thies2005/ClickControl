package com.ankiride.bridge.service

import com.ankiride.bridge.core.InputConfig
import com.ankiride.bridge.core.MappedTargetAction
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopForegroundClickGuardTest {

    private val originalWayland = DesktopGenericInputDispatcher.isWaylandSupplier
    private val originalProbe = DesktopGenericInputDispatcher.foregroundWindowProbe

    @After
    fun restore() {
        DesktopGenericInputDispatcher.isWaylandSupplier = originalWayland
        DesktopGenericInputDispatcher.foregroundWindowProbe = originalProbe
    }

    @Test
    fun unrestrictedClickAllowedEvenOnWaylandOrUnknownWindow() {
        DesktopGenericInputDispatcher.isWaylandSupplier = { true }
        DesktopGenericInputDispatcher.foregroundWindowProbe = { null }
        val legacy = InputConfig(left = 0.2f, top = 0.2f, width = 0.4f, height = 0.4f)
        assertTrue(DesktopGenericInputDispatcher.checkForegroundGuard(MappedTargetAction.SCREEN_CLICK, legacy))
    }

    @Test
    fun targetedClickAllowedWhenForegroundMatchesAndSkippedWhenMismatched() {
        DesktopGenericInputDispatcher.isWaylandSupplier = { false }
        val guarded = InputConfig(left = 0.2f, top = 0.2f, width = 0.4f, height = 0.4f, targetWindow = "Anki")

        DesktopGenericInputDispatcher.foregroundWindowProbe = {
            ForegroundWindowInfo(title = "Deck - Anki", processName = "anki")
        }
        assertTrue(DesktopGenericInputDispatcher.checkForegroundGuard(MappedTargetAction.SCREEN_CLICK, guarded))

        DesktopGenericInputDispatcher.foregroundWindowProbe = {
            ForegroundWindowInfo(title = "Terminal", processName = "bash")
        }
        assertFalse(DesktopGenericInputDispatcher.checkForegroundGuard(MappedTargetAction.SCREEN_CLICK, guarded))
    }

    @Test
    fun targetedClickSkippedCleanlyOnWayland() {
        DesktopGenericInputDispatcher.isWaylandSupplier = { true }
        var probeCalled = false
        DesktopGenericInputDispatcher.foregroundWindowProbe = {
            probeCalled = true
            ForegroundWindowInfo(title = "Anki", processName = "anki")
        }
        val guarded = InputConfig(left = 0.2f, top = 0.2f, width = 0.4f, height = 0.4f, targetWindow = "Anki")
        assertFalse(DesktopGenericInputDispatcher.checkForegroundGuard(MappedTargetAction.SCREEN_CLICK, guarded))
        assertFalse("Should not invoke X11 probe on Wayland", probeCalled)
    }
}
