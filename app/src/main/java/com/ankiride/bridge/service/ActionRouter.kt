package com.ankiride.bridge.service

import android.content.Context
import com.ankiride.bridge.core.*
import com.ankiride.bridge.ui.FloatingHudPill
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

class ActionRouter(
    private val context: Context? = null,
    private val scope: CoroutineScope,
    private val configSupplier: () -> AppConfiguration,
    private val ankiDispatcher: AnkiActionDispatcher,
    private val myWhooshDispatcher: MyWhooshActionDispatcher,
    private val routingEnabled: () -> Boolean = { true },
    private val genericInputDispatcher: GenericInputDispatcher = AndroidGenericInputDispatcher
) {
    private val capabilities = PlatformCapabilities.android()
    private val activeHolds = ConcurrentHashMap<ClickButton, CompletableDeferred<Unit>>()

    fun routeHold(event: ButtonHoldEvent) {
        val canonical = event.button.canonicalButton
        if (!event.isStart) {
            activeHolds.remove(canonical)?.complete(Unit)
            return
        }
        if (!routingEnabled()) return
        val mwAction = event.action.myWhooshAction ?: return
        val config = configSupplier()
        activeHolds.remove(canonical)?.complete(Unit)
        val releaseSignal = CompletableDeferred<Unit>()
        activeHolds[canonical] = releaseSignal
        DiagnosticLogger.info(
            LogCategory.ROUTER,
            "${event.button.displayName} (HOLD_START) -> ${event.action.displayLabel(PlatformKind.ANDROID)}"
        )
        scope.launch {
            try {
                myWhooshDispatcher.hold(mwAction, config, releaseSignal)
            } finally {
                activeHolds.remove(canonical, releaseSignal)
            }
        }
    }

    fun releaseAllHolds() {
        val signals = activeHolds.values.toList()
        activeHolds.clear()
        signals.forEach { it.complete(Unit) }
    }

    fun routeGesture(event: ButtonGestureEvent) {
        if (!routingEnabled()) return
        val config = configSupplier()
        val activePreset = PresetStore.active(config)
        val target = event.resolvedAction ?: PresetStore.resolve(config, event.button, event.type) ?: MappedTargetAction.NONE

        val scopeLabel = event.resolvedPresetName ?: activePreset?.name ?: "Default"
        val resolvedAnkiTarget = event.resolvedAnkiTarget ?: activePreset?.ankiTarget ?: AnkiTarget.ANKIDROID
        // Anki actions are dispatched to the preset's target, which can differ from what its name suggests.
        val targetLabel = target.ankiAction?.let {
            " [target=${capabilities.normalizeAnkiTarget(resolvedAnkiTarget).name}]"
        }.orEmpty()
        DiagnosticLogger.info(
            LogCategory.ROUTER,
            "[$scopeLabel] ${event.button.displayName} (${event.type.name}) -> ${target.displayLabel(PlatformKind.ANDROID)}$targetLabel"
        )

        if (context != null) {
            FeedbackCueManager.triggerCue(context, target, config)
        }

        val resolvedConfig = event.resolvedInputConfig
        val actionText = if (event.resolvedAction != null) {
            if (target.isGenericInput && resolvedConfig != null) {
                resolvedConfig.label(target, PlatformKind.ANDROID)
            } else {
                target.displayLabel(PlatformKind.ANDROID)
            }
        } else {
            activePreset?.let {
                PresetStore.bindingLabel(it, PresetBindingKey(event.button.canonicalButton, event.type), PlatformKind.ANDROID)
            } ?: target.displayLabel(PlatformKind.ANDROID)
        }

        FloatingHudPill.notifyActionDispatched(
            service = BridgeAccessibilityService.activeInstance,
            enabled = config.floatingHudPillEnabled,
            bleState = BridgeForegroundService.connectionStateFlow.value,
            presetName = scopeLabel,
            ankiTarget = resolvedAnkiTarget,
            actionText = actionText
        )

        if (target.isGenericInput) {
            val key = PresetBindingKey(event.button.canonicalButton, event.type)
            val payload = event.resolvedInputConfig ?: activePreset?.inputConfigs?.get(key)
            synchronized(AndroidGenericInputDispatcher.routingLock) {
                if (!routingEnabled() || payload == null || !capabilities.isValidInputConfig(target, payload) ||
                    !genericInputDispatcher.dispatch(target, payload, event.isRepeat, event.button.canonicalButton)
                ) {
                    DiagnosticLogger.warn(LogCategory.ROUTER, "Touch action is not configured or Accessibility Service is off")
                }
            }
        }
        target.ankiAction?.let { ankiAction ->
            ankiDispatcher.dispatch(ankiAction)
        }
        target.myWhooshAction?.let { mwAction ->
            scope.launch {
                myWhooshDispatcher.dispatch(mwAction, config)
            }
        }
    }
}
