package com.ankiride.bridge.ble

import com.ankiride.bridge.core.ButtonGestureEvent
import com.ankiride.bridge.core.ClickButton
import com.ankiride.bridge.core.PressType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZwiftGestureEngineCoreTest {

    @Test
    fun disconnectCancelsOnlyLostButtonsWithoutReplayingHeldButtons() {
        val events = mutableListOf<ButtonGestureEvent>()
        val releasedButtons = mutableListOf<ClickButton>()
        val engine = ZwiftGestureEngine(
            isRepeatEnabled = { true },
            onRepeatReleased = { releasedButtons.add(it) }
        ) { events.add(it) }

        engine.processButtonStates(mapOf(ClickButton.B to true, ClickButton.UP to true), nowMs = 1000L)
        engine.clearDisconnectedButtons(ClickButton.UP.bitmask)
        engine.processButtonStates(mapOf(ClickButton.B to false, ClickButton.UP to true), nowMs = 1100L)
        engine.processButtonStates(mapOf(ClickButton.UP to true), nowMs = 1500L)

        assertEquals(listOf(ClickButton.B), releasedButtons)
        assertEquals(1, events.count { it.button == ClickButton.UP && !it.isRepeat })
        assertEquals(1, events.count { it.button == ClickButton.UP && it.isRepeat })

        engine.reset()
        assertEquals(listOf(ClickButton.B, ClickButton.UP), releasedButtons)
    }

    @Test
    fun repeatReleaseCallbackFiresAndMarksRepeatTicks() {
        val events = mutableListOf<ButtonGestureEvent>()
        val releasedButtons = mutableListOf<ClickButton>()
        val engine = ZwiftGestureEngine(
            isRepeatEnabled = { it == ClickButton.B },
            onRepeatReleased = { releasedButtons.add(it) }
        ) { events.add(it) }

        // Initial press emits isRepeat = false
        engine.processButtonStates(mapOf(ClickButton.B to true), nowMs = 1000L)
        assertEquals(1, events.size)
        assertFalse(events[0].isRepeat)

        // Past threshold emits repeat ticks with isRepeat = true
        engine.processButtonStates(mapOf(ClickButton.B to true), nowMs = 1500L)
        engine.processButtonStates(mapOf(ClickButton.B to true), nowMs = 1630L)
        assertEquals(3, events.size)
        assertTrue(events[1].isRepeat)
        assertTrue(events[2].isRepeat)

        // Release invokes onRepeatReleased immediately
        engine.processButtonStates(mapOf(ClickButton.B to false), nowMs = 1700L)
        assertEquals(listOf(ClickButton.B), releasedButtons)

        // Non-repeat button release does not trigger onRepeatReleased
        engine.processButtonStates(mapOf(ClickButton.A to true), nowMs = 2000L)
        engine.processButtonStates(mapOf(ClickButton.A to false), nowMs = 2100L)
        assertEquals(listOf(ClickButton.B), releasedButtons)
    }

    @Test
    fun virtualMonotonicClockIgnoresWallClockJumps() {
        var virtualNow = 10_000L
        val events = mutableListOf<ButtonGestureEvent>()
        val engine = ZwiftGestureEngine(
            clockMs = { virtualNow }
        ) { events.add(it) }

        engine.processButtonStates(mapOf(ClickButton.A to true))
        virtualNow += 449L
        engine.processButtonStates(mapOf(ClickButton.A to true))
        assertTrue(events.isEmpty())

        virtualNow += 1L
        engine.processButtonStates(mapOf(ClickButton.A to true))
        assertEquals(1, events.size)
        assertEquals(PressType.LONG_PRESS, events[0].type)
        assertEquals(10_450L, events[0].timestampMs)
    }

    @Test
    fun midPressPresetSwitchUsesPressStartSnapshot() {
        var activeAction = com.ankiride.bridge.core.MappedTargetAction.ANKI_FLIP_OR_GOOD
        var activePresetName = "Preset A"
        val events = mutableListOf<ButtonGestureEvent>()
        val engine = ZwiftGestureEngine(
            profileProvider = {
                ButtonPressProfile(
                    singleAction = activeAction,
                    presetName = activePresetName
                )
            }
        ) { events.add(it) }

        engine.processButtonStates(mapOf(ClickButton.A to true), nowMs = 1000L)
        // Switch preset mid-press before release
        activeAction = com.ankiride.bridge.core.MappedTargetAction.MW_SHIFT_UP
        activePresetName = "Preset B"

        engine.processButtonStates(mapOf(ClickButton.A to false), nowMs = 1150L)
        assertEquals(1, events.size)
        assertEquals(com.ankiride.bridge.core.MappedTargetAction.ANKI_FLIP_OR_GOOD, events[0].resolvedAction)
        assertEquals("Preset A", events[0].resolvedPresetName)
    }

    @Test
    fun zeroLatencyWhenDoubleTapUnboundAndDeferredResolutionWhenBound() {
        var doubleTapBound = false
        val events = mutableListOf<ButtonGestureEvent>()
        val engine = ZwiftGestureEngine(
            profileProvider = {
                ButtonPressProfile(
                    hasDoubleTap = doubleTapBound,
                    singleAction = com.ankiride.bridge.core.MappedTargetAction.ANKI_FLIP_OR_GOOD,
                    doubleTapAction = if (doubleTapBound) com.ankiride.bridge.core.MappedTargetAction.ANKI_UNDO else com.ankiride.bridge.core.MappedTargetAction.NONE,
                    timing = com.ankiride.bridge.core.GestureTimingConfig(doubleTapMs = 300L)
                )
            }
        ) { events.add(it) }

        // Unbound double-tap -> immediate SINGLE_CLICK on release
        engine.processButtonStates(mapOf(ClickButton.A to true), nowMs = 1000L)
        engine.processButtonStates(mapOf(ClickButton.A to false), nowMs = 1080L)
        assertEquals(1, events.size)
        assertEquals(PressType.SINGLE_CLICK, events[0].type)
        assertEquals(1080L, events[0].timestampMs)
        assertFalse(engine.hasPendingWork())

        // Bound double-tap -> deferred until doubleTapMs expires
        doubleTapBound = true
        engine.processButtonStates(mapOf(ClickButton.A to true), nowMs = 2000L)
        engine.processButtonStates(mapOf(ClickButton.A to false), nowMs = 2080L)
        assertEquals(1, events.size)
        assertTrue(engine.hasPendingWork())

        engine.tick(nowMs = 2379L)
        assertEquals(1, events.size)
        engine.tick(nowMs = 2380L)
        assertEquals(2, events.size)
        assertEquals(PressType.SINGLE_CLICK, events[1].type)
        assertFalse(engine.hasPendingWork())

        // Second tap within 300ms -> emits DOUBLE_TAP and suppresses release single click
        engine.processButtonStates(mapOf(ClickButton.A to true), nowMs = 3000L)
        engine.processButtonStates(mapOf(ClickButton.A to false), nowMs = 3060L)
        engine.processButtonStates(mapOf(ClickButton.A to true), nowMs = 3200L)
        engine.processButtonStates(mapOf(ClickButton.A to false), nowMs = 3260L)
        assertEquals(3, events.size)
        assertEquals(PressType.DOUBLE_TAP, events[2].type)
        assertEquals(com.ankiride.bridge.core.MappedTargetAction.ANKI_UNDO, events[2].resolvedAction)
    }

    @Test
    fun holdableActionSuppressesLongPressAndStartsContinuousHoldAtHoldMs() {
        val events = mutableListOf<ButtonGestureEvent>()
        val startedHolds = mutableListOf<Pair<ClickButton, com.ankiride.bridge.core.MappedTargetAction>>()
        val releasedHolds = mutableListOf<ClickButton>()
        val engine = ZwiftGestureEngine(
            profileProvider = {
                ButtonPressProfile(
                    holdAction = com.ankiride.bridge.core.MappedTargetAction.MW_STEER_LEFT,
                    singleAction = com.ankiride.bridge.core.MappedTargetAction.MW_STEER_LEFT,
                    longPressAction = com.ankiride.bridge.core.MappedTargetAction.MW_CAMERA,
                    timing = com.ankiride.bridge.core.GestureTimingConfig(longPressMs = 450L, holdMs = 650L)
                )
            },
            onHoldStarted = { btn, action -> startedHolds.add(btn to action) },
            onHoldReleased = { btn -> releasedHolds.add(btn) }
        ) { events.add(it) }

        // Hold past 450ms (longPressMs) -> LONG_PRESS MUST be suppressed!
        engine.processButtonStates(mapOf(ClickButton.LEFT to true), nowMs = 1000L)
        engine.processButtonStates(mapOf(ClickButton.LEFT to true), nowMs = 1500L)
        assertTrue(events.isEmpty())
        assertTrue(startedHolds.isEmpty())

        // Reach 650ms (holdMs) -> starts continuous hold
        engine.processButtonStates(mapOf(ClickButton.LEFT to true), nowMs = 1650L)
        assertTrue(events.isEmpty())
        assertEquals(listOf(ClickButton.LEFT to com.ankiride.bridge.core.MappedTargetAction.MW_STEER_LEFT), startedHolds)

        // Release -> invokes onHoldReleased without emitting SINGLE_CLICK or LONG_PRESS
        engine.processButtonStates(mapOf(ClickButton.LEFT to false), nowMs = 2500L)
        assertEquals(listOf(ClickButton.LEFT), releasedHolds)
        assertTrue(events.isEmpty())

        // Quick tap (< 650ms) -> emits SINGLE_CLICK pulse
        engine.processButtonStates(mapOf(ClickButton.LEFT to true), nowMs = 3000L)
        engine.processButtonStates(mapOf(ClickButton.LEFT to false), nowMs = 3200L)
        assertEquals(1, events.size)
        assertEquals(PressType.SINGLE_CLICK, events[0].type)
    }

    @Test
    fun holdableActionBoundToLongPressStartsContinuousHoldAtLongPressMs() {
        val events = mutableListOf<ButtonGestureEvent>()
        val startedHolds = mutableListOf<Pair<ClickButton, com.ankiride.bridge.core.MappedTargetAction>>()
        val releasedHolds = mutableListOf<ClickButton>()
        val engine = ZwiftGestureEngine(
            profileProvider = {
                ButtonPressProfile(
                    singleAction = com.ankiride.bridge.core.MappedTargetAction.MW_SHIFT_DOWN,
                    longPressAction = com.ankiride.bridge.core.MappedTargetAction.MW_STEER_LEFT,
                    longPressHoldAction = com.ankiride.bridge.core.MappedTargetAction.MW_STEER_LEFT,
                    timing = com.ankiride.bridge.core.GestureTimingConfig(longPressMs = 450L)
                )
            },
            onHoldStarted = { btn, action -> startedHolds.add(btn to action) },
            onHoldReleased = { btn -> releasedHolds.add(btn) }
        ) { events.add(it) }

        // Short tap -> emits SINGLE_CLICK (shift down)
        engine.processButtonStates(mapOf(ClickButton.Z to true), nowMs = 1000L)
        engine.processButtonStates(mapOf(ClickButton.Z to false), nowMs = 1150L)
        assertEquals(1, events.size)
        assertEquals(PressType.SINGLE_CLICK, events[0].type)
        assertTrue(startedHolds.isEmpty())

        // Long press (>= 450ms) -> starts continuous steer hold instead of pulse
        engine.processButtonStates(mapOf(ClickButton.Z to true), nowMs = 2000L)
        engine.processButtonStates(mapOf(ClickButton.Z to true), nowMs = 2450L)
        assertEquals(1, events.size)
        assertEquals(listOf(ClickButton.Z to com.ankiride.bridge.core.MappedTargetAction.MW_STEER_LEFT), startedHolds)

        // Release -> calls onHoldReleased cleanly
        engine.processButtonStates(mapOf(ClickButton.Z to false), nowMs = 3000L)
        assertEquals(listOf(ClickButton.Z), releasedHolds)
        assertEquals(1, events.size)
    }

    @Test
    fun resetWithSuppressHeldIgnoresAlreadyHeldButtonsUntilReleased() {
        val events = mutableListOf<ButtonGestureEvent>()
        val releasedHolds = mutableListOf<ClickButton>()
        val engine = ZwiftGestureEngine(
            profileProvider = {
                ButtonPressProfile(
                    holdAction = com.ankiride.bridge.core.MappedTargetAction.MW_STEER_RIGHT,
                    singleAction = com.ankiride.bridge.core.MappedTargetAction.MW_STEER_RIGHT
                )
            },
            onHoldReleased = { releasedHolds.add(it) }
        ) { events.add(it) }

        engine.processButtonStates(mapOf(ClickButton.RIGHT to true), nowMs = 1000L)
        engine.processButtonStates(mapOf(ClickButton.RIGHT to true), nowMs = 1700L)
        engine.reset(suppressHeld = true)
        assertEquals(listOf(ClickButton.RIGHT), releasedHolds)

        // Still held after reset -> ignored!
        engine.processButtonStates(mapOf(ClickButton.RIGHT to true), nowMs = 1800L)
        engine.processButtonStates(mapOf(ClickButton.RIGHT to true), nowMs = 2600L)
        assertTrue(events.isEmpty())

        // Released -> clears suppression without emitting
        engine.processButtonStates(mapOf(ClickButton.RIGHT to false), nowMs = 2700L)
        assertTrue(events.isEmpty())

        // Next fresh press works normally
        engine.processButtonStates(mapOf(ClickButton.RIGHT to true), nowMs = 3000L)
        engine.processButtonStates(mapOf(ClickButton.RIGHT to false), nowMs = 3100L)
        assertEquals(1, events.size)
        assertEquals(PressType.SINGLE_CLICK, events[0].type)
    }

    @Test
    fun presetStoreDeserializeSkipsUnknownTokensAndPreservesGestureTiming() {
        val customTiming = com.ankiride.bridge.core.GestureTimingConfig(
            longPressMs = 520L,
            doubleTapMs = 260L,
            holdMs = 700L,
            repeatIntervalMs = 100L
        )
        val preset = com.ankiride.bridge.core.MappingPreset(
            id = "p1",
            name = "Custom",
            ankiTarget = com.ankiride.bridge.core.AnkiTarget.ANKICONNECT,
            bindings = mapOf(
                com.ankiride.bridge.core.PresetBindingKey(ClickButton.A, PressType.SINGLE_CLICK) to
                    com.ankiride.bridge.core.MappedTargetAction.ANKI_FLIP_OR_GOOD,
                com.ankiride.bridge.core.PresetBindingKey(ClickButton.A, PressType.DOUBLE_TAP) to
                    com.ankiride.bridge.core.MappedTargetAction.ANKI_UNDO
            ),
            gestureTiming = customTiming
        )
        val serialized = com.ankiride.bridge.core.PresetStore.serialize(listOf(preset), "p1")
        // Inject an unknown button/press/action token into the serialized preset line
        val mutated = serialized.trimEnd() + "|FUTURE_BTN,TRIPLE_TAP,FUTURE_ACTION\n"
        val parsed = com.ankiride.bridge.core.PresetStore.deserialize(mutated)
        assertTrue(parsed != null)
        val loaded = parsed!!.first.single()
        assertEquals("p1", loaded.id)
        assertEquals(customTiming, loaded.gestureTiming)
        assertEquals(
            com.ankiride.bridge.core.MappedTargetAction.ANKI_FLIP_OR_GOOD,
            loaded.bindings[com.ankiride.bridge.core.PresetBindingKey(ClickButton.A, PressType.SINGLE_CLICK)]
        )
        assertEquals(
            com.ankiride.bridge.core.MappedTargetAction.ANKI_UNDO,
            loaded.bindings[com.ankiride.bridge.core.PresetBindingKey(ClickButton.A, PressType.DOUBLE_TAP)]
        )
    }
}
