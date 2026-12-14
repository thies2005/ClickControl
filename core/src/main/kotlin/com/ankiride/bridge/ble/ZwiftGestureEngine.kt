package com.ankiride.bridge.ble

import com.ankiride.bridge.core.AnkiTarget
import com.ankiride.bridge.core.ButtonGestureEvent
import com.ankiride.bridge.core.ClickButton
import com.ankiride.bridge.core.GestureTimingConfig
import com.ankiride.bridge.core.InputConfig
import com.ankiride.bridge.core.MappedTargetAction
import com.ankiride.bridge.core.PressType
import java.util.EnumMap

/**
 * Snapshot of a button's active configuration captured at button-down so mid-press
 * preset switches or config edits cannot corrupt release, double-tap, or hold handling.
 */
data class ButtonPressProfile(
    val repeatEnabled: Boolean = false,
    val hasDoubleTap: Boolean = false,
    val holdAction: MappedTargetAction? = null,
    val longPressHoldAction: MappedTargetAction? = null,
    val singleAction: MappedTargetAction? = null,
    val longPressAction: MappedTargetAction? = null,
    val doubleTapAction: MappedTargetAction? = null,
    val singleInputConfig: InputConfig? = null,
    val longPressInputConfig: InputConfig? = null,
    val doubleTapInputConfig: InputConfig? = null,
    val presetId: String? = null,
    val presetName: String? = null,
    val ankiTarget: AnkiTarget? = null,
    val timing: GestureTimingConfig = GestureTimingConfig()
) {
    fun actionFor(pressType: PressType): MappedTargetAction? = when (pressType) {
        PressType.SINGLE_CLICK -> singleAction
        PressType.LONG_PRESS -> longPressAction
        PressType.DOUBLE_TAP -> doubleTapAction
    }

    fun inputConfigFor(pressType: PressType): InputConfig? = when (pressType) {
        PressType.SINGLE_CLICK -> singleInputConfig
        PressType.LONG_PRESS -> longPressInputConfig
        PressType.DOUBLE_TAP -> doubleTapInputConfig
    }
}

/**
 * Stateful gesture engine for Zwift Click / Ride buttons.
 *
 * Monotonic timing, press-start config snapshots, optional double-tap deferral,
 * continuous hold lifecycle, and held-button suppression on reset are adapted from
 * `PressRouter` in benoitzelsmann/swift-click at e517a2dc28b7a6a2ba568389f2964a8e3ccee5a9
 * (GPL-3.0), while preserving ClickControl's snappy threshold-firing long press.
 */
class ZwiftGestureEngine @JvmOverloads constructor(
    private val isRepeatEnabled: (ClickButton) -> Boolean = { false },
    private val onRepeatReleased: ((ClickButton) -> Unit)? = null,
    private val profileProvider: ((ClickButton) -> ButtonPressProfile)? = null,
    private val onHoldStarted: ((ClickButton, MappedTargetAction) -> Unit)? = null,
    private val onHoldReleased: ((ClickButton) -> Unit)? = null,
    private val clockMs: () -> Long = ::defaultMonotonicClockMs,
    private val onGestureDetected: (ButtonGestureEvent) -> Unit
) {
    companion object {
        const val LONG_PRESS_THRESHOLD_MS = 450L
        const val DOUBLE_TAP_WINDOW_MS = 300L
        const val HOLD_THRESHOLD_MS = 650L
        const val DEBOUNCE_WINDOW_MS = 120L
        const val REPEAT_INTERVAL_MS = 120L

        fun defaultMonotonicClockMs(): Long = System.nanoTime() / 1_000_000L
    }

    private class ButtonStateTracker {
        var isPressed: Boolean = false
        var suppressedUntilRelease: Boolean = false
        var pressStartTime: Long = 0L
        var longPressTriggered: Boolean = false
        var holdActive: Boolean = false
        var repeatModeActive: Boolean = false
        var hasEmitted: Boolean = false
        var lastEmittedTime: Long = 0L
        var activeProfile: ButtonPressProfile = ButtonPressProfile()
        var pendingSingleTap: Boolean = false
        var pendingSingleTapDeadlineMs: Long = 0L
        var pendingSingleTapProfile: ButtonPressProfile? = null
    }

    private val trackers = EnumMap<ClickButton, ButtonStateTracker>(ClickButton::class.java).apply {
        ClickButton.entries.forEach { put(it, ButtonStateTracker()) }
    }

    @Synchronized
    fun hasPendingWork(): Boolean = trackers.values.any { it.isPressed || it.pendingSingleTap }

    @Synchronized
    fun reset(suppressHeld: Boolean = true) {
        clearDisconnectedButtons(remainingMask = 0, suppressHeld = suppressHeld)
    }

    @Synchronized
    @JvmOverloads
    fun clearDisconnectedButtons(remainingMask: Int, suppressHeld: Boolean = false) {
        trackers.forEach { (button, tracker) ->
            if ((remainingMask and button.bitmask) != 0) return@forEach
            val wasPressed = tracker.isPressed
            if (tracker.repeatModeActive) onRepeatReleased?.invoke(button)
            if (tracker.holdActive) onHoldReleased?.invoke(button)
            tracker.isPressed = false
            tracker.suppressedUntilRelease = suppressHeld && wasPressed
            tracker.longPressTriggered = false
            tracker.holdActive = false
            tracker.repeatModeActive = false
            tracker.hasEmitted = false
            tracker.lastEmittedTime = 0L
            tracker.pendingSingleTap = false
            tracker.pendingSingleTapDeadlineMs = 0L
            tracker.pendingSingleTapProfile = null
        }
    }

    @Synchronized
    fun tick(nowMs: Long = clockMs()) {
        val heldStates = trackers.entries
            .filter { it.value.isPressed }
            .associate { it.key to true }
        processButtonStates(heldStates, nowMs)
    }

    @Synchronized
    fun processButtonStates(states: Map<ClickButton, Boolean>, nowMs: Long = clockMs()) {
        states.forEach { (button, isPressed) ->
            val tracker = trackers[button] ?: return@forEach

            if (isPressed && !tracker.isPressed) {
                if (tracker.suppressedUntilRelease) return@forEach

                var flushedExpiredPendingTap = false
                if (tracker.pendingSingleTap) {
                    val pendingProfile = tracker.pendingSingleTapProfile
                    val deadline = tracker.pendingSingleTapDeadlineMs
                    tracker.pendingSingleTap = false
                    tracker.pendingSingleTapDeadlineMs = 0L
                    tracker.pendingSingleTapProfile = null

                    if (nowMs <= deadline) {
                        val resolvedProfile = pendingProfile ?: snapshotProfile(button)
                        tracker.isPressed = true
                        tracker.pressStartTime = nowMs
                        tracker.longPressTriggered = true
                        tracker.holdActive = false
                        tracker.repeatModeActive = false
                        tracker.activeProfile = resolvedProfile
                        recordAndEmit(tracker, button, PressType.DOUBLE_TAP, nowMs, isRepeat = false, profile = resolvedProfile)
                        return@forEach
                    } else if (canEmit(tracker, nowMs)) {
                        recordAndEmit(tracker, button, PressType.SINGLE_CLICK, nowMs, isRepeat = false, profile = pendingProfile)
                        flushedExpiredPendingTap = true
                    }
                }

                val profile = snapshotProfile(button)
                tracker.isPressed = true
                tracker.pressStartTime = nowMs
                tracker.longPressTriggered = false
                tracker.holdActive = false
                tracker.activeProfile = profile
                tracker.repeatModeActive = profile.repeatEnabled
                if (tracker.repeatModeActive && (flushedExpiredPendingTap || canEmit(tracker, nowMs))) {
                    recordAndEmit(tracker, button, PressType.SINGLE_CLICK, nowMs, isRepeat = false, profile = profile)
                }
            } else if (isPressed && tracker.isPressed) {
                val profile = tracker.activeProfile
                val elapsed = nowMs - tracker.pressStartTime
                if (tracker.repeatModeActive) {
                    val repeatInterval = profile.timing.repeatIntervalMs
                    if (elapsed >= profile.timing.longPressMs &&
                        (!tracker.hasEmitted || (nowMs - tracker.lastEmittedTime) >= repeatInterval)
                    ) {
                        tracker.longPressTriggered = true
                        recordAndEmit(tracker, button, PressType.SINGLE_CLICK, nowMs, isRepeat = true, profile = profile)
                    }
                } else if (profile.holdAction != null) {
                    // When a continuous hold action (e.g. steering) is bound on Single Press,
                    // suppress LONG_PRESS so holding to steer never fires an unintended long press.
                    if (!tracker.holdActive && elapsed >= profile.timing.holdMs) {
                        tracker.holdActive = true
                        tracker.longPressTriggered = true
                        onHoldStarted?.invoke(button, profile.holdAction)
                    }
                } else if (profile.longPressHoldAction != null && !tracker.holdActive && elapsed >= profile.timing.longPressMs) {
                    tracker.holdActive = true
                    tracker.longPressTriggered = true
                    onHoldStarted?.invoke(button, profile.longPressHoldAction)
                } else if (!tracker.longPressTriggered && elapsed >= profile.timing.longPressMs) {
                    tracker.longPressTriggered = true
                    if (canEmit(tracker, nowMs)) {
                        recordAndEmit(tracker, button, PressType.LONG_PRESS, nowMs, isRepeat = false, profile = profile)
                    }
                }
            } else if (!isPressed && tracker.isPressed) {
                val profile = tracker.activeProfile
                val wasRepeat = tracker.repeatModeActive
                val wasHold = tracker.holdActive
                tracker.isPressed = false
                tracker.repeatModeActive = false
                tracker.holdActive = false
                if (wasHold) {
                    onHoldReleased?.invoke(button)
                } else if (wasRepeat) {
                    onRepeatReleased?.invoke(button)
                } else {
                    val holdDuration = nowMs - tracker.pressStartTime
                    if (profile.holdAction != null) {
                        if (!tracker.longPressTriggered) {
                            if (profile.hasDoubleTap) {
                                tracker.pendingSingleTap = true
                                tracker.pendingSingleTapDeadlineMs = nowMs + profile.timing.doubleTapMs
                                tracker.pendingSingleTapProfile = profile
                            } else if (canEmit(tracker, nowMs)) {
                                recordAndEmit(tracker, button, PressType.SINGLE_CLICK, nowMs, isRepeat = false, profile = profile)
                            }
                        }
                    } else if (!tracker.longPressTriggered && holdDuration >= profile.timing.longPressMs &&
                        canEmit(tracker, nowMs)
                    ) {
                        recordAndEmit(tracker, button, PressType.LONG_PRESS, nowMs, isRepeat = false, profile = profile)
                    } else if (!tracker.longPressTriggered && holdDuration < profile.timing.longPressMs) {
                        if (profile.hasDoubleTap) {
                            tracker.pendingSingleTap = true
                            tracker.pendingSingleTapDeadlineMs = nowMs + profile.timing.doubleTapMs
                            tracker.pendingSingleTapProfile = profile
                        } else if (canEmit(tracker, nowMs)) {
                            recordAndEmit(tracker, button, PressType.SINGLE_CLICK, nowMs, isRepeat = false, profile = profile)
                        }
                    }
                }
            } else {
                // !isPressed && !tracker.isPressed
                if (tracker.suppressedUntilRelease) {
                    tracker.suppressedUntilRelease = false
                }
            }
        }

        // Resolve any pending double-tap windows whose deadline has elapsed.
        trackers.forEach { (button, tracker) ->
            if (tracker.pendingSingleTap && !tracker.isPressed && nowMs >= tracker.pendingSingleTapDeadlineMs) {
                val profile = tracker.pendingSingleTapProfile
                tracker.pendingSingleTap = false
                tracker.pendingSingleTapDeadlineMs = 0L
                tracker.pendingSingleTapProfile = null
                if (canEmit(tracker, nowMs)) {
                    recordAndEmit(tracker, button, PressType.SINGLE_CLICK, nowMs, isRepeat = false, profile = profile)
                }
            }
        }
    }

    private fun snapshotProfile(button: ClickButton): ButtonPressProfile {
        val provided = profileProvider?.invoke(button)
        if (provided != null) {
            return provided.copy(timing = provided.timing.sanitized())
        }
        return ButtonPressProfile(repeatEnabled = isRepeatEnabled(button))
    }

    private fun canEmit(tracker: ButtonStateTracker, nowMs: Long): Boolean =
        !tracker.hasEmitted || (nowMs - tracker.lastEmittedTime) >= DEBOUNCE_WINDOW_MS

    private fun recordAndEmit(
        tracker: ButtonStateTracker,
        button: ClickButton,
        type: PressType,
        nowMs: Long,
        isRepeat: Boolean,
        profile: ButtonPressProfile?
    ) {
        tracker.hasEmitted = true
        tracker.lastEmittedTime = nowMs
        onGestureDetected(
            ButtonGestureEvent(
                button = button,
                type = type,
                timestampMs = nowMs,
                isRepeat = isRepeat,
                resolvedAction = profile?.actionFor(type),
                resolvedInputConfig = profile?.inputConfigFor(type),
                resolvedPresetName = profile?.presetName,
                resolvedAnkiTarget = profile?.ankiTarget
            )
        )
    }
}
