package com.ankiride.bridge.service

import com.ankiride.bridge.anki.DesktopAnkiDispatcher
import com.ankiride.bridge.core.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

class DesktopActionRouter(
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob()),
    private val configSupplier: () -> AppConfiguration,
    private val ankiDispatcher: AnkiActionDispatcher,
    private val myWhooshDispatcher: MyWhooshActionDispatcher,
    private val routingEnabled: () -> Boolean = { true },
    private val genericInputDispatcher: GenericInputDispatcher = DesktopGenericInputDispatcher
) {
    private val capabilities = PlatformCapabilities.desktop()
    private val _lastRoutedActionLabel = MutableStateFlow("Ready")
    val lastRoutedActionLabel: StateFlow<String> = _lastRoutedActionLabel.asStateFlow()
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
        _lastRoutedActionLabel.value = "${event.action.label} (hold)"
        DiagnosticLogger.info(
            LogCategory.ROUTER,
            "${event.button.displayName} (HOLD_START) -> ${event.action.label}"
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

        val resolvedConfig = event.resolvedInputConfig
        val actionText = if (event.resolvedAction != null) {
            if (target.isGenericInput && resolvedConfig != null) {
                resolvedConfig.label(target, PlatformKind.DESKTOP)
            } else {
                target.label
            }
        } else {
            activePreset?.let {
                PresetStore.bindingLabel(it, PresetBindingKey(event.button.canonicalButton, event.type), PlatformKind.DESKTOP)
            } ?: target.label
        }
        _lastRoutedActionLabel.value = actionText

        val scopeLabel = event.resolvedPresetName ?: activePreset?.name ?: "Default"
        DiagnosticLogger.info(
            LogCategory.ROUTER,
            "[$scopeLabel] ${event.button.displayName} (${event.type.name}) -> ${target.label}"
        )

        DesktopFeedbackCueManager.triggerCue(target, config)

        if (target.isGenericInput) {
            val key = PresetBindingKey(event.button.canonicalButton, event.type)
            val payload = event.resolvedInputConfig ?: activePreset?.inputConfigs?.get(key)
            synchronized(DesktopGenericInputDispatcher.routingLock) {
                if (!routingEnabled() || payload == null || !capabilities.isValidInputConfig(target, payload) ||
                    !genericInputDispatcher.dispatch(target, payload, event.isRepeat, event.button.canonicalButton)
                ) {
                    val statusHint = DesktopGenericInputDispatcher.inputStatus
                    DiagnosticLogger.warn(LogCategory.ROUTER, "Desktop input is not configured or unavailable ($statusHint)")
                }
            }
        }
        target.ankiAction?.let { ankiAction ->
            if (ankiDispatcher is DesktopAnkiDispatcher) {
                ankiDispatcher.dispatchAsync(ankiAction)
            } else {
                ankiDispatcher.dispatch(ankiAction)
            }
        }

        target.myWhooshAction?.let { mwAction ->
            scope.launch {
                myWhooshDispatcher.dispatch(mwAction, config)
            }
        }
    }
}
