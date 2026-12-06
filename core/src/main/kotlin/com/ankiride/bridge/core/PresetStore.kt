package com.ankiride.bridge.core

import java.util.Base64
import java.util.UUID

enum class PresetTemplate(val label: String, val description: String) {
    PRESENTATION("Presentations", "Next and previous slide, start slideshow, and exit"),
    DOCUMENT_SCROLL("Document Scrolling", "Smooth hold-to-scroll for web pages and documents"),
    ANKI_LOCAL("Anki", "Flip, grade (Again, Hard, Good, Easy), and undo cards"),
    ANKI_LAN("Anki Desktop (LAN)", "Study with AnkiConnect on your desktop"),
    ANKI_WEB("AnkiWeb", "Study flashcards directly in your web browser"),
    MYWHOOSH_SHIFTING("Ride Only", "Virtual gears, camera angles, and HUD for MyWhoosh"),
    RIDE_WEB_SLIDES("Ride + Docs", "Shift gears in MyWhoosh while scrolling documents"),
    RIDE_AND_ANKI("Ride + Anki", "Anki flashcards on one hand, MyWhoosh shifting on the other"),
    BLANK("Custom Preset", "Start with an empty button layout");

    fun displayName(capabilities: PlatformCapabilities): String = when (this) {
        ANKI_LOCAL -> if (capabilities.platform == PlatformKind.DESKTOP) "Anki Desktop" else "AnkiDroid"
        RIDE_AND_ANKI -> if (capabilities.platform == PlatformKind.ANDROID) "Ride + AnkiDroid" else label
        MYWHOOSH_SHIFTING -> if (capabilities.platform == PlatformKind.ANDROID) "Ride Only (MyWhoosh)" else "Ride Only (Phone)"
        PRESENTATION -> if (capabilities.platform == PlatformKind.ANDROID) "Presentations (Swipe)" else "Presentations"
        else -> label
    }

    fun description(capabilities: PlatformCapabilities): String =
        if (this == PRESENTATION && capabilities.platform == PlatformKind.ANDROID) {
            "Swipe left or right between slides in presentation or PDF apps"
        } else {
            description
        }
}

/** Stable, versioned representation; old settings remain untouched for recovery. */
object PresetStore {
    private fun encode(value: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))
    private fun decode(value: String) = String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8)

    fun serialize(presets: List<MappingPreset>, active: String?): String = buildString {
        append("3|").append(active.orEmpty()).append('\n')
        presets.forEach { preset ->
            append(preset.id).append('|').append(encode(preset.name)).append('|').append(preset.ankiTarget.name)
            val timing = preset.gestureTiming.sanitized()
            if (timing != GestureTimingConfig()) {
                append("|TIMING,").append(timing.longPressMs)
                    .append(',').append(timing.doubleTapMs)
                    .append(',').append(timing.holdMs)
                    .append(',').append(timing.repeatIntervalMs)
            }
            preset.bindings.forEach { (key, action) ->
                append('|').append(key.button.name).append(',').append(key.pressType.name).append(',').append(action.name)
                preset.inputConfigs[key]?.let { c ->
                    append(',').append(
                        encode(
                            listOf(
                                c.left, c.top, c.width, c.height,
                                c.key?.name ?: "", c.ctrl, c.alt, c.shift, c.meta,
                                c.clickAtPointer, c.scrollDirection.name, c.scrollAmount, c.repeatWhileHeld,
                                encode(c.targetWindow.orEmpty()), encode(c.targetPackage.orEmpty())
                            ).joinToString(";")
                        )
                    )
                }
            }
            append('\n')
        }
    }

    fun deserialize(raw: String?): Pair<List<MappingPreset>, String?>? {
        return try {
            val lines = raw?.lines() ?: return null
            val header = lines.first().split('|')
            if (header.firstOrNull() !in listOf("1", "2", "3")) return null
            val presets = lines.drop(1).filter { it.isNotBlank() }.mapNotNull { line ->
                val parts = line.split('|')
                if (parts.size < 3) return@mapNotNull null
                val presetName = try { decode(parts[1]) } catch (_: Exception) { return@mapNotNull null }
                val ankiTarget = try { AnkiTarget.valueOf(parts[2]) } catch (_: Exception) { return@mapNotNull null }
                val bindings = mutableMapOf<PresetBindingKey, MappedTargetAction>()
                val configs = mutableMapOf<PresetBindingKey, InputConfig>()
                var gestureTiming = GestureTimingConfig()
                parts.drop(3).forEach { entry ->
                    val values = entry.split(',')
                    if (values.firstOrNull() == "TIMING") {
                        try {
                            gestureTiming = GestureTimingConfig(
                                longPressMs = values.getOrNull(1)?.toLongOrNull() ?: GestureTimingConfig().longPressMs,
                                doubleTapMs = values.getOrNull(2)?.toLongOrNull() ?: GestureTimingConfig().doubleTapMs,
                                holdMs = values.getOrNull(3)?.toLongOrNull() ?: GestureTimingConfig().holdMs,
                                repeatIntervalMs = values.getOrNull(4)?.toLongOrNull() ?: GestureTimingConfig().repeatIntervalMs
                            ).sanitized()
                        } catch (_: Exception) { /* Keep default timing on malformed metadata. */ }
                        return@forEach
                    }
                    if (values.size < 3) return@forEach
                    val key = try {
                        PresetBindingKey(ClickButton.valueOf(values[0]), PressType.valueOf(values[1]))
                    } catch (_: Exception) {
                        return@forEach // Skip unrecognized button/press token without wiping the preset.
                    }
                    val action = try {
                        MappedTargetAction.valueOf(values[2])
                    } catch (_: Exception) {
                        return@forEach // Skip unrecognized action token without wiping the preset.
                    }
                    bindings[key] = action
                    if (values.size > 3) try {
                        val c = decode(values[3]).split(';')
                        val payload = InputConfig(
                            left = c[0].toFloat(), top = c[1].toFloat(), width = c[2].toFloat(), height = c[3].toFloat(),
                            key = c[4].takeIf { it.isNotEmpty() }?.let(PortableKey::valueOf),
                            ctrl = c[5].toBooleanStrict(), alt = c[6].toBooleanStrict(), shift = c[7].toBooleanStrict(), meta = c[8].toBooleanStrict(),
                            clickAtPointer = c.getOrNull(9)?.toBooleanStrict() ?: false,
                            scrollDirection = c.getOrNull(10)?.takeIf { it.isNotEmpty() }?.let(ScrollDirection::valueOf) ?: ScrollDirection.DOWN,
                            scrollAmount = c.getOrNull(11)?.toIntOrNull() ?: 3,
                            repeatWhileHeld = c.getOrNull(12)?.toBooleanStrict() ?: false,
                            targetWindow = c.getOrNull(13)?.takeIf { it.isNotEmpty() }?.let(::decode)?.takeIf { it.isNotBlank() },
                            targetPackage = c.getOrNull(14)?.takeIf { it.isNotEmpty() }?.let(::decode)?.takeIf { it.isNotBlank() }
                        )
                        configs[key] = payload
                    } catch (_: Exception) { /* A bad payload disables only this binding. */ }
                }
                MappingPreset(parts[0], presetName, ankiTarget, bindings, configs, gestureTiming)
            }
            if (presets.isEmpty() || presets.map { it.id }.distinct().size != presets.size) return null
            presets to header.getOrNull(1)?.takeIf { id -> presets.any { it.id == id } }
        } catch (_: Exception) {
            null
        }
    }

    fun bindingLabel(
        preset: MappingPreset,
        key: PresetBindingKey,
        platform: PlatformKind = PlatformKind.DESKTOP
    ): String {
        val action = preset.bindings[key] ?: MappedTargetAction.NONE
        if (platform == PlatformKind.ANDROID && action == MappedTargetAction.KEYBOARD_INPUT) {
            return "Not available on Android"
        }
        if (!action.isGenericInput) return action.label
        val capabilities = if (platform == PlatformKind.ANDROID) PlatformCapabilities.android() else PlatformCapabilities.desktop()
        val payload = preset.inputConfigs[key]
        if (payload == null || !capabilities.isValidInputConfig(action, payload)) {
            return "${action.displayLabel(platform)} (not configured)"
        }
        return payload.label(action, platform)
    }

    /**
     * Concise, prefix-free action label for HUD legends and compact preset cards.
     * Returns null for [MappedTargetAction.NONE] so Control cards never show "Disabled (No Action)".
     */
    fun shortActionLabel(
        preset: MappingPreset,
        key: PresetBindingKey,
        config: AppConfiguration? = null,
        platform: PlatformKind = PlatformKind.DESKTOP
    ): String? {
        val action = if (config != null) effectiveAction(preset, key, config) else (preset.bindings[key] ?: MappedTargetAction.NONE)
        if (action == MappedTargetAction.NONE) return null
        return when (action) {
            MappedTargetAction.NONE -> null
            MappedTargetAction.ANKI_FLIP_OR_AGAIN -> "Again"
            MappedTargetAction.ANKI_FLIP_OR_HARD -> "Hard"
            MappedTargetAction.ANKI_FLIP_OR_GOOD -> "Good"
            MappedTargetAction.ANKI_FLIP_OR_EASY -> "Easy"
            MappedTargetAction.ANKI_FLIP_ONLY -> "Flip"
            MappedTargetAction.ANKI_UNDO -> "Undo"
            MappedTargetAction.ANKI_BURY -> "Bury"
            MappedTargetAction.MW_SHIFT_UP -> "Shift +"
            MappedTargetAction.MW_SHIFT_DOWN -> "Shift –"
            MappedTargetAction.MW_STEER_LEFT -> "Steer ←"
            MappedTargetAction.MW_STEER_RIGHT -> "Steer →"
            MappedTargetAction.MW_CAMERA -> "Camera"
            MappedTargetAction.MW_EMOTE -> "Emote"
            MappedTargetAction.MW_HUD -> "HUD"
            MappedTargetAction.MW_CONFIRM -> "Select"
            MappedTargetAction.MW_BACK -> "Back"
            MappedTargetAction.MW_POWERUP -> "Power-Up"
            MappedTargetAction.SCREEN_CLICK -> if (platform == PlatformKind.ANDROID) "Tap" else "Click"
            MappedTargetAction.SCREEN_SCROLL -> when (preset.inputConfigs[key]?.scrollDirection) {
                ScrollDirection.UP -> "Scroll ↑"
                ScrollDirection.DOWN -> "Scroll ↓"
                ScrollDirection.LEFT -> "Prev ←"
                ScrollDirection.RIGHT -> "Next →"
                null -> if (platform == PlatformKind.ANDROID) "Swipe" else "Scroll"
            }
            MappedTargetAction.KEYBOARD_INPUT -> {
                if (platform == PlatformKind.ANDROID) return null
                val cfg = preset.inputConfigs[key]
                val keyName = when (cfg?.key) {
                    PortableKey.UP -> "↑"
                    PortableKey.DOWN -> "↓"
                    PortableKey.LEFT -> "←"
                    PortableKey.RIGHT -> "→"
                    PortableKey.PAGE_UP -> "PgUp"
                    PortableKey.PAGE_DOWN -> "PgDn"
                    PortableKey.ESCAPE -> "Esc"
                    PortableKey.SPACE -> "Space"
                    PortableKey.ENTER -> "Enter"
                    PortableKey.BACKSPACE -> "Bksp"
                    PortableKey.DELETE -> "Del"
                    null -> "Key"
                    else -> cfg.key.name.removePrefix("DIGIT_")
                }
                val mods = listOfNotNull(
                    "Ctrl".takeIf { cfg?.ctrl == true },
                    "Alt".takeIf { cfg?.alt == true },
                    "Shift".takeIf { cfg?.shift == true },
                    "Meta".takeIf { cfg?.meta == true }
                )
                if (mods.isEmpty()) keyName else "${mods.joinToString("+")}+$keyName"
            }
        }
    }

    /** Single concise monospace summary line for compact preset switcher cards (e.g. "Again · Good · Shift – / Shift +"). */
    fun presetSummaryLine(
        preset: MappingPreset,
        config: AppConfiguration,
        platform: PlatformKind = PlatformKind.DESKTOP
    ): String {
        val y = shortActionLabel(preset, PresetBindingKey(ClickButton.Y, PressType.SINGLE_CLICK), config, platform)
        val b = shortActionLabel(preset, PresetBindingKey(ClickButton.B, PressType.SINGLE_CLICK), config, platform)
        val z = shortActionLabel(preset, PresetBindingKey(ClickButton.Z, PressType.SINGLE_CLICK), config, platform)
        val a = shortActionLabel(preset, PresetBindingKey(ClickButton.A, PressType.SINGLE_CLICK), config, platform)
        val plus = shortActionLabel(preset, PresetBindingKey(ClickButton.SHIFT_UP_RIGHT, PressType.SINGLE_CLICK), config, platform)
        val parts = buildList {
            if (y != null) add(y)
            if (b != null) add(b)
            when {
                z != null && a != null -> add("$z / $a")
                z != null -> add(z)
                a != null -> add(a)
            }
            if (isEmpty() && plus != null) add(plus)
        }
        return if (parts.isEmpty()) "Custom empty layout" else parts.joinToString(" · ")
    }

    /** Concise Android capability badge for preset cards. */
    fun androidCapabilityBadge(preset: MappingPreset, config: AppConfiguration): String {
        val actions = preset.bindings.values
        val usesBike = actions.any { it.myWhooshAction != null }
        val usesAnki = actions.any { it.ankiAction != null }
        val usesGeneric = actions.any { it.isGenericInput }
        val needsA11y = requiresAccessibilityOnAndroid(preset, config)
        val a11yPrefix = if (needsA11y) "Accessibility" else "Zero Accessibility"
        val targets = buildList {
            if (usesAnki) {
                add(
                    when (preset.ankiTarget) {
                        AnkiTarget.ANKIDROID -> if (config.ankiDroidDeliveryMode == AnkiDroidDeliveryMode.NATIVE_VIEWER) {
                            "Built-In Viewer"
                        } else {
                            "Official AnkiDroid"
                        }
                        AnkiTarget.ANKICONNECT -> "AnkiConnect LAN"
                        AnkiTarget.ANKIWEB -> "AnkiWeb"
                    }
                )
            }
            if (usesBike) add("OpenBikeControl")
            if (usesGeneric && !usesAnki && !usesBike) add("Touch Swipes")
        }
        return if (targets.isEmpty()) a11yPrefix else "$a11yPrefix · ${targets.joinToString(" + ")}"
    }

    fun isRepeatEnabled(config: AppConfiguration, button: ClickButton): Boolean {
        val preset = active(config) ?: return false
        val key = PresetBindingKey(button.canonicalButton, PressType.SINGLE_CLICK)
        val action = preset.bindings[key] ?: return false
        if (!action.isGenericInput) return false
        val payload = preset.inputConfigs[key] ?: return false
        return payload.validFor(action) && payload.repeatWhileHeld
    }

    fun buttonPressProfile(
        config: AppConfiguration,
        button: ClickButton
    ): com.ankiride.bridge.ble.ButtonPressProfile {
        val preset = active(config) ?: return com.ankiride.bridge.ble.ButtonPressProfile()
        val canonical = button.canonicalButton
        val singleKey = PresetBindingKey(canonical, PressType.SINGLE_CLICK)
        val longKey = PresetBindingKey(canonical, PressType.LONG_PRESS)
        val doubleKey = PresetBindingKey(canonical, PressType.DOUBLE_TAP)
        val singleAction = effectiveAction(preset, singleKey, config)
        val longAction = effectiveAction(preset, longKey, config)
        val doubleAction = effectiveAction(preset, doubleKey, config)
        val singleConfig = preset.inputConfigs[singleKey]
        val repeatEnabled = singleAction.isGenericInput &&
            singleConfig != null &&
            singleConfig.validFor(singleAction) &&
            singleConfig.repeatWhileHeld
        return com.ankiride.bridge.ble.ButtonPressProfile(
            repeatEnabled = repeatEnabled,
            hasDoubleTap = doubleAction != MappedTargetAction.NONE,
            holdAction = singleAction.takeIf { it.isHoldable },
            longPressHoldAction = longAction.takeIf { it.isHoldable },
            singleAction = singleAction,
            longPressAction = longAction,
            doubleTapAction = doubleAction,
            singleInputConfig = singleConfig,
            longPressInputConfig = preset.inputConfigs[longKey],
            doubleTapInputConfig = preset.inputConfigs[doubleKey],
            presetId = preset.id,
            presetName = preset.name,
            ankiTarget = preset.ankiTarget,
            timing = preset.gestureTiming.sanitized()
        )
    }

    fun activePresetName(config: AppConfiguration): String = active(config)?.name ?: "Default"

    fun standardBindings(): Map<PresetBindingKey, MappedTargetAction> = snapshot("Standard", AnkiTarget.ANKICONNECT) { button, press ->
        if (press == PressType.DOUBLE_TAP) return@snapshot MappedTargetAction.NONE
        when (button) {
            ClickButton.Y, ClickButton.SHIFT_DOWN_RIGHT -> if (press == PressType.LONG_PRESS) MappedTargetAction.ANKI_UNDO else MappedTargetAction.ANKI_FLIP_OR_AGAIN
            ClickButton.Z -> if (press == PressType.LONG_PRESS) MappedTargetAction.ANKI_UNDO else MappedTargetAction.ANKI_FLIP_OR_HARD
            ClickButton.A -> if (press == PressType.LONG_PRESS) MappedTargetAction.ANKI_FLIP_OR_EASY else MappedTargetAction.ANKI_FLIP_OR_GOOD
            ClickButton.B -> if (press == PressType.LONG_PRESS) MappedTargetAction.ANKI_UNDO else MappedTargetAction.ANKI_FLIP_OR_GOOD
            ClickButton.SHIFT_UP_RIGHT -> if (press == PressType.LONG_PRESS) MappedTargetAction.ANKI_UNDO else MappedTargetAction.ANKI_FLIP_ONLY
            ClickButton.SHIFT_UP_LEFT -> MappedTargetAction.MW_SHIFT_UP
            ClickButton.SHIFT_DOWN_LEFT -> if (press == PressType.LONG_PRESS) MappedTargetAction.MW_SHIFT_UP else MappedTargetAction.MW_SHIFT_DOWN
            ClickButton.UP -> MappedTargetAction.MW_SHIFT_UP
            ClickButton.DOWN -> MappedTargetAction.MW_SHIFT_DOWN
            ClickButton.LEFT -> MappedTargetAction.MW_CAMERA
            ClickButton.RIGHT -> MappedTargetAction.MW_HUD
            else -> MappedTargetAction.NONE
        }
    }.bindings

    fun createFromTemplate(
        template: PresetTemplate,
        capabilities: PlatformCapabilities,
        nameOverride: String? = null
    ): MappingPreset {
        val name = nameOverride?.trim()?.ifBlank { null } ?: template.displayName(capabilities)
        val blank = snapshot(name, capabilities.defaultAnkiTarget) { _, _ -> MappedTargetAction.NONE }
        if (template == PresetTemplate.BLANK) return blank

        val bindings = blank.bindings.toMutableMap()
        val inputConfigs = mutableMapOf<PresetBindingKey, InputConfig>()

        fun setGeneric(button: ClickButton, press: PressType, action: MappedTargetAction, config: InputConfig) {
            val key = PresetBindingKey(button.canonicalButton, press)
            bindings[key] = action
            inputConfigs[key] = config
        }

        fun setAction(button: ClickButton, press: PressType, action: MappedTargetAction) {
            bindings[PresetBindingKey(button.canonicalButton, press)] = action
        }

        val single = PressType.SINGLE_CLICK
        val long = PressType.LONG_PRESS
        val plus = ClickButton.SHIFT_UP_RIGHT
        val desktop = capabilities.platform == PlatformKind.DESKTOP
        fun key(button: ClickButton, key: PortableKey, press: PressType = single, repeat: Boolean = false) =
            setGeneric(button, press, MappedTargetAction.KEYBOARD_INPUT, InputConfig(key = key, repeatWhileHeld = repeat))

        fun scroll(button: ClickButton, direction: ScrollDirection, press: PressType = single, repeat: Boolean = false, amount: Int = 4) =
            setGeneric(button, press, MappedTargetAction.SCREEN_SCROLL, InputConfig(
                left = 0.2f, top = 0.2f, width = 0.6f, height = 0.6f,
                scrollDirection = direction, scrollAmount = amount, repeatWhileHeld = repeat
            ))

        fun docs(ride: Boolean) {
            val vertical = listOf(ClickButton.Y, ClickButton.UP) to listOf(ClickButton.B, ClickButton.DOWN)
            vertical.first.forEach { if (desktop) key(it, PortableKey.UP, repeat = true) else scroll(it, ScrollDirection.UP, repeat = true) }
            vertical.second.forEach { if (desktop) key(it, PortableKey.DOWN, repeat = true) else scroll(it, ScrollDirection.DOWN, repeat = true) }
            (listOf(ClickButton.LEFT) + listOfNotNull(ClickButton.Z.takeUnless { ride })).forEach {
                if (desktop) key(it, PortableKey.LEFT, repeat = true) else scroll(it, ScrollDirection.LEFT)
            }
            (listOf(ClickButton.RIGHT) + listOfNotNull(ClickButton.A.takeUnless { ride })).forEach {
                if (desktop) key(it, PortableKey.RIGHT, repeat = true) else scroll(it, ScrollDirection.RIGHT)
            }
            if (ride) {
                setAction(ClickButton.Z, single, MappedTargetAction.MW_SHIFT_DOWN)
                setAction(ClickButton.A, single, MappedTargetAction.MW_SHIFT_UP)
                setAction(plus, single, MappedTargetAction.MW_CAMERA)
                setAction(ClickButton.SHIFT_DOWN_LEFT, single, MappedTargetAction.MW_SHIFT_DOWN)
            } else if (desktop) {
                key(plus, PortableKey.PAGE_DOWN)
                key(plus, PortableKey.HOME, long)
                key(ClickButton.SHIFT_DOWN_LEFT, PortableKey.HOME)
            } else {
                scroll(plus, ScrollDirection.DOWN, amount = 8)
                scroll(plus, ScrollDirection.UP, long, amount = 8)
                scroll(ClickButton.SHIFT_DOWN_LEFT, ScrollDirection.UP, amount = 8)
            }
        }

        val target = when (template) {
            PresetTemplate.PRESENTATION -> {
                for ((button, direction) in listOf(
                    ClickButton.Z to ScrollDirection.LEFT, ClickButton.LEFT to ScrollDirection.LEFT,
                    ClickButton.A to ScrollDirection.RIGHT, ClickButton.RIGHT to ScrollDirection.RIGHT,
                    ClickButton.Y to ScrollDirection.UP, ClickButton.UP to ScrollDirection.UP,
                    ClickButton.B to ScrollDirection.DOWN, ClickButton.DOWN to ScrollDirection.DOWN
                )) {
                    if (desktop) key(button, when (direction) {
                        ScrollDirection.UP -> PortableKey.PAGE_UP
                        ScrollDirection.DOWN -> PortableKey.PAGE_DOWN
                        ScrollDirection.LEFT -> PortableKey.LEFT
                        ScrollDirection.RIGHT -> PortableKey.RIGHT
                    }) else scroll(button, direction)
                }
                if (desktop) {
                    key(plus, PortableKey.F5)
                    key(plus, PortableKey.ESCAPE, long)
                    key(ClickButton.SHIFT_DOWN_LEFT, PortableKey.ESCAPE)
                } else {
                    scroll(plus, ScrollDirection.RIGHT)
                    scroll(ClickButton.SHIFT_DOWN_LEFT, ScrollDirection.LEFT)
                }
                capabilities.defaultAnkiTarget
            }

            PresetTemplate.DOCUMENT_SCROLL, PresetTemplate.RIDE_WEB_SLIDES -> {
                docs(template == PresetTemplate.RIDE_WEB_SLIDES)
                capabilities.defaultAnkiTarget
            }

            PresetTemplate.ANKI_LOCAL, PresetTemplate.ANKI_LAN, PresetTemplate.ANKI_WEB, PresetTemplate.RIDE_AND_ANKI -> {
                val ride = template == PresetTemplate.RIDE_AND_ANKI
                val web = template == PresetTemplate.ANKI_WEB
                setAction(ClickButton.Y, single, MappedTargetAction.ANKI_FLIP_OR_AGAIN)
                setAction(ClickButton.B, single, MappedTargetAction.ANKI_FLIP_OR_GOOD)
                setAction(ClickButton.Z, single, if (ride) MappedTargetAction.MW_SHIFT_DOWN else MappedTargetAction.ANKI_FLIP_OR_HARD)
                setAction(ClickButton.A, single, if (ride) MappedTargetAction.MW_SHIFT_UP else MappedTargetAction.ANKI_FLIP_OR_EASY)
                setAction(plus, single, MappedTargetAction.ANKI_FLIP_ONLY)
                setAction(ClickButton.UP, single, MappedTargetAction.ANKI_FLIP_OR_GOOD)
                setAction(ClickButton.DOWN, single, MappedTargetAction.ANKI_FLIP_OR_HARD)
                setAction(ClickButton.LEFT, single, MappedTargetAction.ANKI_FLIP_OR_AGAIN)
                setAction(ClickButton.RIGHT, single, MappedTargetAction.ANKI_FLIP_OR_EASY)
                setAction(ClickButton.SHIFT_DOWN_LEFT, single, MappedTargetAction.ANKI_FLIP_ONLY)
                if (!web) {
                    setAction(ClickButton.Y, long, MappedTargetAction.ANKI_UNDO)
                    setAction(ClickButton.SHIFT_DOWN_LEFT, single, MappedTargetAction.ANKI_UNDO)
                    setAction(ClickButton.SHIFT_DOWN_LEFT, long, MappedTargetAction.ANKI_BURY)
                }
                when (template) {
                    PresetTemplate.ANKI_WEB -> AnkiTarget.ANKIWEB
                    PresetTemplate.ANKI_LAN -> AnkiTarget.ANKICONNECT
                    else -> capabilities.defaultAnkiTarget
                }
            }

            PresetTemplate.MYWHOOSH_SHIFTING -> {
                for (button in listOf(ClickButton.Y, ClickButton.UP, ClickButton.SHIFT_UP_LEFT)) {
                    setAction(button, single, MappedTargetAction.MW_SHIFT_UP)
                }
                for (button in listOf(ClickButton.B, ClickButton.DOWN, ClickButton.SHIFT_DOWN_LEFT, ClickButton.SHIFT_DOWN_RIGHT)) {
                    setAction(button, single, MappedTargetAction.MW_SHIFT_DOWN)
                }
                setAction(ClickButton.Z, single, MappedTargetAction.MW_STEER_LEFT)
                setAction(ClickButton.LEFT, single, MappedTargetAction.MW_STEER_LEFT)
                setAction(ClickButton.A, single, MappedTargetAction.MW_STEER_RIGHT)
                setAction(ClickButton.RIGHT, single, MappedTargetAction.MW_STEER_RIGHT)
                setAction(plus, single, MappedTargetAction.MW_CAMERA)
                setAction(plus, long, MappedTargetAction.MW_HUD)
                capabilities.defaultAnkiTarget
            }

            PresetTemplate.BLANK -> capabilities.defaultAnkiTarget
        }
        val timing = if (desktop && template in setOf(PresetTemplate.DOCUMENT_SCROLL, PresetTemplate.RIDE_WEB_SLIDES))
            GestureTimingConfig(repeatIntervalMs = 75L) else GestureTimingConfig()
        return blank.copy(ankiTarget = capabilities.normalizeAnkiTarget(target), bindings = bindings, inputConfigs = inputConfigs, gestureTiming = timing)
    }

    fun templates(capabilities: PlatformCapabilities): List<PresetTemplate> =
        if (capabilities.platform == PlatformKind.DESKTOP) PresetTemplate.entries.filter { it != PresetTemplate.ANKI_LAN }
        else PresetTemplate.entries

    fun defaultStarterPresets(capabilities: PlatformCapabilities): Pair<List<MappingPreset>, String> {
        val list = listOf(
            PresetTemplate.MYWHOOSH_SHIFTING,
            PresetTemplate.ANKI_LOCAL,
            if (capabilities.platform == PlatformKind.ANDROID) PresetTemplate.ANKI_LAN else PresetTemplate.PRESENTATION,
            PresetTemplate.DOCUMENT_SCROLL,
            PresetTemplate.ANKI_WEB,
            PresetTemplate.RIDE_WEB_SLIDES,
            PresetTemplate.RIDE_AND_ANKI
        ).map { createFromTemplate(it, capabilities) }
        return list to list.first().id
    }

    fun requiresAccessibilityOnAndroid(preset: MappingPreset?, config: AppConfiguration): Boolean {
        if (preset == null) return false
        return preset.bindings.values.any {
            it == MappedTargetAction.SCREEN_SCROLL || it == MappedTargetAction.SCREEN_CLICK ||
                (it.ankiAction != null && (preset.ankiTarget == AnkiTarget.ANKIWEB ||
                    (preset.ankiTarget == AnkiTarget.ANKIDROID && config.ankiDroidDeliveryMode == AnkiDroidDeliveryMode.ACCESSIBILITY_APP)))
        }
    }

    fun effectiveAction(preset: MappingPreset, key: PresetBindingKey, config: AppConfiguration): MappedTargetAction {
        val action = preset.bindings[key] ?: MappedTargetAction.NONE
        return if (preset.ankiTarget == AnkiTarget.ANKIDROID &&
            config.ankiDroidDeliveryMode == AnkiDroidDeliveryMode.NATIVE_VIEWER &&
            action == MappedTargetAction.ANKI_UNDO
        ) MappedTargetAction.NONE else action
    }

    fun targetLabel(preset: MappingPreset, config: AppConfiguration, platform: PlatformKind): String {
        val actions = preset.bindings.values
        val targets = buildList {
            if (actions.any { it.myWhooshAction != null }) {
                add(if (platform == PlatformKind.DESKTOP) "Phone · OpenBikeControl" else "OpenBikeControl")
            }
            if (actions.any { it.ankiAction != null }) add(when (preset.ankiTarget) {
                AnkiTarget.ANKICONNECT -> "AnkiConnect"
                AnkiTarget.ANKIWEB -> if (platform == PlatformKind.ANDROID) "AnkiWeb · Accessibility" else "AnkiWeb"
                AnkiTarget.ANKIDROID -> when (config.ankiDroidDeliveryMode) {
                    AnkiDroidDeliveryMode.ACCESSIBILITY_APP -> "AnkiDroid · Accessibility"
                    AnkiDroidDeliveryMode.NATIVE_VIEWER -> "AnkiDroid · Built-In Viewer"
                }
            })
            if (actions.any { it.isGenericInput }) add(when {
                platform == PlatformKind.ANDROID -> "Accessibility"
                preset.inputConfigs.values.any { it.key in setOf(PortableKey.UP, PortableKey.DOWN, PortableKey.LEFT, PortableKey.RIGHT) } -> "Arrow Keys"
                else -> "Desktop Input"
            })
        }
        return targets.joinToString(" + ")
    }

    fun newId(): String = UUID.randomUUID().toString()
    fun active(config: AppConfiguration): MappingPreset? = config.presets.firstOrNull { it.id == config.activePresetId } ?: config.presets.firstOrNull()
    fun resolve(config: AppConfiguration, button: ClickButton, press: PressType): MappedTargetAction? =
        active(config)?.let { effectiveAction(it, PresetBindingKey(button.canonicalButton, press), config) }

    fun activePresetUsesMyWhoosh(config: AppConfiguration): Boolean =
        active(config)?.bindings?.values?.any { it.myWhooshAction != null } == true

    fun activePresetUsesAnki(config: AppConfiguration): Boolean =
        active(config)?.bindings?.values?.any { it.ankiAction != null } == true

    fun applyStartupDefaultPreset(config: AppConfiguration): AppConfiguration {
        if (config.presets.isEmpty()) return config
        val startupId = config.defaultPresetId?.takeIf { id -> config.presets.any { it.id == id } }
        val resolvedId = startupId
            ?: config.activePresetId?.takeIf { id -> config.presets.any { it.id == id } }
            ?: config.presets.first().id
        return if (resolvedId == config.activePresetId) config else config.copy(activePresetId = resolvedId)
    }

    fun snapshot(name: String, target: AnkiTarget, resolve: (ClickButton, PressType) -> MappedTargetAction): MappingPreset =
        MappingPreset(
            newId(),
            name,
            target,
            ClickButton.entries.map { it.canonicalButton }.distinct().flatMap { button ->
                PressType.entries.map { press -> PresetBindingKey(button, press) to resolve(button, press) }
            }.toMap()
        )
}
