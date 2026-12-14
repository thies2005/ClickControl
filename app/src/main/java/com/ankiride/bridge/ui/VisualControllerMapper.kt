package com.ankiride.bridge.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ankiride.bridge.core.*
import com.ankiride.bridge.service.AndroidGenericInputDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

fun ClickButton.friendlyName(): String = when (this) {
    ClickButton.UP -> "Up Arrow (^)"
    ClickButton.DOWN -> "Down Arrow (v)"
    ClickButton.LEFT -> "Left Arrow (<)"
    ClickButton.RIGHT -> "Right Arrow (>)"
    ClickButton.SHIFT_DOWN_LEFT -> "Minus Button (–)"
    ClickButton.Y -> "Top Button (Y)"
    ClickButton.Z -> "Left Button (Z)"
    ClickButton.A -> "Right Button (A)"
    ClickButton.B -> "Bottom Button (B)"
    ClickButton.SHIFT_UP_RIGHT -> "Plus Button (+)"
    else -> displayName
}

fun shortActionLabel(preset: MappingPreset, button: ClickButton, press: PressType = PressType.SINGLE_CLICK): String {
    val key = PresetBindingKey(button.canonicalButton, press)
    val action = preset.bindings[key] ?: MappedTargetAction.NONE
    return when (action) {
        MappedTargetAction.NONE -> "Off"
        MappedTargetAction.ANKI_FLIP_OR_AGAIN -> "Again"
        MappedTargetAction.ANKI_FLIP_OR_HARD -> "Hard"
        MappedTargetAction.ANKI_FLIP_OR_GOOD -> "Good"
        MappedTargetAction.ANKI_FLIP_OR_EASY -> "Easy"
        MappedTargetAction.ANKI_FLIP_ONLY -> "Flip"
        MappedTargetAction.ANKI_UNDO -> "Undo"
        MappedTargetAction.ANKI_BURY -> "Bury"
        MappedTargetAction.SCREEN_CLICK -> "Tap"
        MappedTargetAction.SCREEN_SCROLL -> when (preset.inputConfigs[key]?.scrollDirection) {
            ScrollDirection.UP -> "Scroll ↑"
            ScrollDirection.DOWN -> "Scroll ↓"
            ScrollDirection.LEFT -> "Prev ←"
            ScrollDirection.RIGHT -> "Next →"
            null -> "Swipe"
        }
        MappedTargetAction.KEYBOARD_INPUT -> "N/A"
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
    }
}

@Composable
fun VisualControllerPod(
    preset: MappingPreset,
    showLeftArrowPod: Boolean,
    selectedButton: ClickButton?,
    pressedButtons: Set<ClickButton>,
    onButtonTap: (ClickButton) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(32.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 2.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            // Pod header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = if (showLeftArrowPod) "Left Controller · Arrows" else "Right Controller · Buttons",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Tap any button to customize • Press physically to test",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Ergonomic controller body
            Surface(
                shape = RoundedCornerShape(40.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                modifier = Modifier.widthIn(min = 250.dp, max = 320.dp)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    if (showLeftArrowPod) {
                        // D-Pad Cross: UP / LEFT + RIGHT / DOWN
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ControllerButtonNode(
                                button = ClickButton.UP,
                                glyph = "↑",
                                actionText = shortActionLabel(preset, ClickButton.UP),
                                holdText = shortActionLabel(preset, ClickButton.UP, PressType.LONG_PRESS).takeIf { it != "Off" },
                                selected = selectedButton == ClickButton.UP,
                                pressed = ClickButton.UP in pressedButtons,
                                accentColor = MaterialTheme.colorScheme.primary,
                                onClick = { onButtonTap(ClickButton.UP) },
                                size = 76.dp
                            )
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(26.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                ControllerButtonNode(
                                    button = ClickButton.LEFT,
                                    glyph = "←",
                                    actionText = shortActionLabel(preset, ClickButton.LEFT),
                                    holdText = shortActionLabel(preset, ClickButton.LEFT, PressType.LONG_PRESS).takeIf { it != "Off" },
                                    selected = selectedButton == ClickButton.LEFT,
                                    pressed = ClickButton.LEFT in pressedButtons,
                                    accentColor = MaterialTheme.colorScheme.primary,
                                    onClick = { onButtonTap(ClickButton.LEFT) },
                                    size = 76.dp
                                )
                                ControllerButtonNode(
                                    button = ClickButton.RIGHT,
                                    glyph = "→",
                                    actionText = shortActionLabel(preset, ClickButton.RIGHT),
                                    holdText = shortActionLabel(preset, ClickButton.RIGHT, PressType.LONG_PRESS).takeIf { it != "Off" },
                                    selected = selectedButton == ClickButton.RIGHT,
                                    pressed = ClickButton.RIGHT in pressedButtons,
                                    accentColor = MaterialTheme.colorScheme.primary,
                                    onClick = { onButtonTap(ClickButton.RIGHT) },
                                    size = 76.dp
                                )
                            }
                            ControllerButtonNode(
                                button = ClickButton.DOWN,
                                glyph = "↓",
                                actionText = shortActionLabel(preset, ClickButton.DOWN),
                                holdText = shortActionLabel(preset, ClickButton.DOWN, PressType.LONG_PRESS).takeIf { it != "Off" },
                                selected = selectedButton == ClickButton.DOWN,
                                pressed = ClickButton.DOWN in pressedButtons,
                                accentColor = MaterialTheme.colorScheme.primary,
                                onClick = { onButtonTap(ClickButton.DOWN) },
                                size = 76.dp
                            )
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 24.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                        )

                        // Bottom Shift Down (–) bar button
                        ControllerPillButtonNode(
                            glyph = "–",
                            title = "Minus (–)",
                            actionText = shortActionLabel(preset, ClickButton.SHIFT_DOWN_LEFT),
                            holdText = shortActionLabel(preset, ClickButton.SHIFT_DOWN_LEFT, PressType.LONG_PRESS).takeIf { it != "Off" },
                            selected = selectedButton == ClickButton.SHIFT_DOWN_LEFT,
                            pressed = ClickButton.SHIFT_DOWN_LEFT in pressedButtons,
                            onClick = { onButtonTap(ClickButton.SHIFT_DOWN_LEFT) }
                        )
                    } else {
                        // Right Pod Diamond: Y (top), Z (left), A (right), B (bottom)
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ControllerButtonNode(
                                button = ClickButton.Y,
                                glyph = "Y",
                                actionText = shortActionLabel(preset, ClickButton.Y),
                                holdText = shortActionLabel(preset, ClickButton.Y, PressType.LONG_PRESS).takeIf { it != "Off" },
                                selected = selectedButton == ClickButton.Y,
                                pressed = ClickButton.Y in pressedButtons,
                                accentColor = Color(ClickButton.Y.badgeColorHex),
                                onClick = { onButtonTap(ClickButton.Y) },
                                size = 76.dp
                            )
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(26.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                ControllerButtonNode(
                                    button = ClickButton.Z,
                                    glyph = "Z",
                                    actionText = shortActionLabel(preset, ClickButton.Z),
                                    holdText = shortActionLabel(preset, ClickButton.Z, PressType.LONG_PRESS).takeIf { it != "Off" },
                                    selected = selectedButton == ClickButton.Z,
                                    pressed = ClickButton.Z in pressedButtons,
                                    accentColor = Color(ClickButton.Z.badgeColorHex),
                                    onClick = { onButtonTap(ClickButton.Z) },
                                    size = 76.dp
                                )
                                ControllerButtonNode(
                                    button = ClickButton.A,
                                    glyph = "A",
                                    actionText = shortActionLabel(preset, ClickButton.A),
                                    holdText = shortActionLabel(preset, ClickButton.A, PressType.LONG_PRESS).takeIf { it != "Off" },
                                    selected = selectedButton == ClickButton.A,
                                    pressed = ClickButton.A in pressedButtons,
                                    accentColor = Color(ClickButton.A.badgeColorHex),
                                    onClick = { onButtonTap(ClickButton.A) },
                                    size = 76.dp
                                )
                            }
                            ControllerButtonNode(
                                button = ClickButton.B,
                                glyph = "B",
                                actionText = shortActionLabel(preset, ClickButton.B),
                                holdText = shortActionLabel(preset, ClickButton.B, PressType.LONG_PRESS).takeIf { it != "Off" },
                                selected = selectedButton == ClickButton.B,
                                pressed = ClickButton.B in pressedButtons,
                                accentColor = Color(ClickButton.B.badgeColorHex),
                                onClick = { onButtonTap(ClickButton.B) },
                                size = 76.dp
                            )
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 24.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                        )

                        // Bottom Shift Up (+) bar button
                        ControllerPillButtonNode(
                            glyph = "+",
                            title = "Plus (+)",
                            actionText = shortActionLabel(preset, ClickButton.SHIFT_UP_RIGHT),
                            holdText = shortActionLabel(preset, ClickButton.SHIFT_UP_RIGHT, PressType.LONG_PRESS).takeIf { it != "Off" },
                            selected = selectedButton == ClickButton.SHIFT_UP_RIGHT,
                            pressed = ClickButton.SHIFT_UP_RIGHT in pressedButtons,
                            onClick = { onButtonTap(ClickButton.SHIFT_UP_RIGHT) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ControllerButtonNode(
    button: ClickButton,
    glyph: String,
    actionText: String,
    holdText: String?,
    selected: Boolean,
    pressed: Boolean,
    accentColor: Color,
    onClick: () -> Unit,
    size: Dp
) {
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.91f else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        label = "btnScale"
    )
    val containerColor by animateColorAsState(
        targetValue = when {
            pressed -> accentColor
            selected -> MaterialTheme.colorScheme.primaryContainer
            actionText == "Off" -> MaterialTheme.colorScheme.surfaceContainer
            else -> MaterialTheme.colorScheme.surfaceContainerHigh
        },
        label = "btnContainer"
    )
    val pressedContentColor = if (accentColor.luminance() > 0.20f) Color(0xFF0B0F19) else Color.White
    val contentColor by animateColorAsState(
        targetValue = when {
            pressed -> pressedContentColor
            selected -> MaterialTheme.colorScheme.onPrimaryContainer
            else -> MaterialTheme.colorScheme.onSurface
        },
        label = "btnContent"
    )
    val isLightContainer = containerColor.luminance() > 0.5f
    val glyphColor = when {
        pressed -> contentColor
        button.badgeColorHex != 0xFF0F172A -> if (isLightContainer && accentColor.luminance() > 0.18f) {
            Color(
                red = accentColor.red * 0.52f,
                green = accentColor.green * 0.52f,
                blue = accentColor.blue * 0.52f,
                alpha = 1f
            )
        } else {
            accentColor
        }
        else -> contentColor
    }
    val borderColor = when {
        pressed -> accentColor
        selected -> MaterialTheme.colorScheme.primary
        button.badgeColorHex != 0xFF0F172A -> glyphColor.copy(alpha = 0.7f)
        else -> MaterialTheme.colorScheme.outlineVariant
    }
    val buttonDescription = buildString {
        append(button.friendlyName())
        append(", tap: ")
        append(actionText)
        if (holdText != null) {
            append(", hold: ")
            append(holdText)
        }
        if (selected) append(", selected")
    }

    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = containerColor,
        border = BorderStroke(if (selected || pressed) 2.5.dp else 1.5.dp, borderColor),
        modifier = Modifier
            .size(size)
            .scale(scale)
            .semantics { contentDescription = buttonDescription }
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = glyph,
                color = glyphColor,
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp,
                lineHeight = 18.sp
            )
            Text(
                text = actionText,
                color = if (actionText == "Off" && !pressed) MaterialTheme.colorScheme.onSurfaceVariant else contentColor,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
            if (holdText != null) {
                Text(
                    text = "⏱ $holdText",
                    color = if (pressed) contentColor.copy(alpha = 0.9f) else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 9.sp,
                    lineHeight = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun ControllerPillButtonNode(
    glyph: String,
    title: String,
    actionText: String,
    holdText: String?,
    selected: Boolean,
    pressed: Boolean,
    onClick: () -> Unit
) {
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.95f else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        label = "pillScale"
    )
    val containerColor by animateColorAsState(
        targetValue = when {
            pressed -> MaterialTheme.colorScheme.primary
            selected -> MaterialTheme.colorScheme.primaryContainer
            else -> MaterialTheme.colorScheme.surfaceContainerHigh
        },
        label = "pillContainer"
    )
    val contentColor by animateColorAsState(
        targetValue = when {
            pressed -> MaterialTheme.colorScheme.onPrimary
            selected -> MaterialTheme.colorScheme.onPrimaryContainer
            else -> MaterialTheme.colorScheme.onSurface
        },
        label = "pillContent"
    )

    val pillDescription = buildString {
        append(title)
        append(", tap: ")
        append(actionText)
        if (holdText != null) {
            append(", hold: ")
            append(holdText)
        }
        if (selected) append(", selected")
    }

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = containerColor,
        border = BorderStroke(
            width = if (selected || pressed) 2.dp else 1.5.dp,
            color = if (selected || pressed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .scale(scale)
            .semantics { contentDescription = pillDescription }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.secondaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = glyph,
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "$title · $actionText",
                    style = MaterialTheme.typography.labelLarge,
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (holdText != null) {
                    Text(
                        text = "Hold: $holdText",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (pressed) contentColor.copy(alpha = 0.85f) else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ButtonActionInspector(
    preset: MappingPreset,
    button: ClickButton,
    onUpdatePreset: (MappingPreset) -> Unit,
    modifier: Modifier = Modifier,
    nativeViewer: Boolean = false
) {
    val capabilities = remember { PlatformCapabilities.android() }
    var activePress by remember(button) { mutableStateOf(PressType.SINGLE_CLICK) }
    var showFineTune by remember(button, activePress) { mutableStateOf(false) }

    val testScope = rememberCoroutineScope()
    var testJob by remember { mutableStateOf<Job?>(null) }
    var countdown by remember { mutableIntStateOf(0) }
    DisposableEffect(button, activePress) {
        onDispose {
            testJob?.cancel()
            countdown = 0
        }
    }

    val key = PresetBindingKey(button.canonicalButton, activePress)
    val storedAction = preset.bindings[key] ?: MappedTargetAction.NONE
    val currentAction = storedAction.takeUnless { nativeViewer && it == MappedTargetAction.ANKI_UNDO } ?: MappedTargetAction.NONE
    val singleKey = PresetBindingKey(button.canonicalButton, PressType.SINGLE_CLICK)
    val singleRepeats = (preset.bindings[singleKey]?.isGenericInput == true) &&
        preset.inputConfigs[singleKey]?.repeatWhileHeld == true
    val availableActions = remember(capabilities, preset.ankiTarget, nativeViewer) {
        capabilities.availableActions(preset.ankiTarget).filterNot { nativeViewer && it == MappedTargetAction.ANKI_UNDO }
    }
    val displayPreset = if (nativeViewer) preset.copy(bindings = preset.bindings.filterValues { it != MappedTargetAction.ANKI_UNDO }) else preset

    fun selectAction(candidate: MappedTargetAction) {
        val defaults = when (candidate) {
            MappedTargetAction.SCREEN_CLICK -> InputConfig(left = 0.4f, top = 0.4f, width = 0.2f, height = 0.2f)
            MappedTargetAction.SCREEN_SCROLL -> InputConfig(scrollDirection = ScrollDirection.DOWN, scrollAmount = 4, left = 0.2f, top = 0.2f, width = 0.6f, height = 0.6f)
            else -> null
        }
        val nextConfigs = if (defaults == null) {
            preset.inputConfigs - key
        } else if (preset.bindings[key] == candidate && preset.inputConfigs[key] != null) {
            preset.inputConfigs
        } else {
            preset.inputConfigs + (key to defaults)
        }
        onUpdatePreset(
            preset.copy(
                bindings = preset.bindings + (key to candidate),
                inputConfigs = nextConfigs
            )
        )
    }

    fun updateInputConfig(updated: InputConfig) {
        onUpdatePreset(preset.copy(inputConfigs = preset.inputConfigs + (key to updated)))
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Selected button header
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            HardwareButtonBadge(button, sizeDp = 40)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = button.friendlyName(),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Tap: ${shortActionLabel(displayPreset, button, PressType.SINGLE_CLICK)}  •  Hold: ${shortActionLabel(displayPreset, button, PressType.LONG_PRESS)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        val singleHolds = (preset.bindings[PresetBindingKey(button.canonicalButton, PressType.SINGLE_CLICK)] ?: MappedTargetAction.NONE).isHoldable

        // Single Press / Long Press / Double Tap segmented switcher
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            PressType.entries.forEachIndexed { idx, press ->
                SegmentedButton(
                    selected = activePress == press,
                    onClick = { activePress = press },
                    shape = SegmentedButtonDefaults.itemShape(index = idx, count = PressType.entries.size),
                    label = {
                        Text(
                            when (press) {
                                PressType.SINGLE_CLICK -> "Single"
                                PressType.LONG_PRESS -> "Long"
                                PressType.DOUBLE_TAP -> "Double"
                            }
                        )
                    }
                )
            }
        }

        if (activePress == PressType.LONG_PRESS && (singleRepeats || singleHolds)) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.tertiaryContainer
            ) {
                Text(
                    text = if (singleHolds) {
                        "Long Press is paused while Single Press steers on hold."
                    } else {
                        "Long Press is paused while Single Press has 'Repeat while held' enabled."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.padding(14.dp)
                )
            }
        }

        // Categorized Action Picker
        val ankiActions = availableActions.filter { it.ankiAction != null }
        val touchActions = availableActions.filter { it.isGenericInput }
        val cyclingActions = availableActions.filter { it.myWhooshAction != null }

        ActionCategoryGroup(
            title = "Anki Study",
            actions = ankiActions,
            selected = currentAction,
            onSelect = ::selectAction
        )

        ActionCategoryGroup(
            title = "Touch & Scrolling",
            actions = touchActions,
            selected = currentAction,
            onSelect = ::selectAction
        )

        ActionCategoryGroup(
            title = "Cycling (MyWhoosh)",
            actions = cyclingActions,
            selected = currentAction,
            onSelect = ::selectAction
        )

        FilterChip(
            selected = currentAction == MappedTargetAction.NONE,
            onClick = { selectAction(MappedTargetAction.NONE) },
            label = { Text("Disabled (No Action)") },
            leadingIcon = if (currentAction == MappedTargetAction.NONE) {
                { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
            } else null,
            modifier = Modifier.heightIn(min = 44.dp)
        )

        // Touch / Swipe configuration when active
        if (currentAction == MappedTargetAction.SCREEN_CLICK || currentAction == MappedTargetAction.SCREEN_SCROLL) {
            val payload = (preset.inputConfigs[key] ?: InputConfig(left = 0.2f, top = 0.2f, width = 0.6f, height = 0.6f))
                .let { if (it.clickAtPointer) it.copy(clickAtPointer = false) else it }

            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (currentAction == MappedTargetAction.SCREEN_SCROLL) {
                        Text("Swipe direction", style = MaterialTheme.typography.titleSmall)
                        val directionRows = listOf(
                            listOf(ScrollDirection.RIGHT to "Next →", ScrollDirection.LEFT to "Prev ←"),
                            listOf(ScrollDirection.DOWN to "Scroll ↓", ScrollDirection.UP to "Scroll ↑")
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            directionRows.forEach { rowDirs ->
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                    rowDirs.forEach { (dir, label) ->
                                        FilterChip(
                                            selected = payload.scrollDirection == dir,
                                            onClick = { updateInputConfig(payload.copy(scrollDirection = dir)) },
                                            label = { Text(label, maxLines = 1) },
                                            modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                        )
                                    }
                                }
                            }
                        }

                        Column {
                            Text(
                                "Swipe distance: ${payload.scrollAmount}",
                                style = MaterialTheme.typography.labelLarge
                            )
                            Slider(
                                value = payload.scrollAmount.toFloat(),
                                onValueChange = { updateInputConfig(payload.copy(scrollAmount = it.roundToInt().coerceIn(1, 20))) },
                                valueRange = 1f..20f,
                                steps = 18
                            )
                        }
                    }

                    Text(
                        if (currentAction == MappedTargetAction.SCREEN_CLICK) "Tap area on screen" else "Swipe area on screen",
                        style = MaterialTheme.typography.titleSmall
                    )
                    val regionPresets = listOf(
                        "Full" to Triple(0.10f, 0.15f, 0.80f to 0.70f),
                        "Center" to Triple(0.25f, 0.25f, 0.50f to 0.50f),
                        "Left half" to Triple(0.05f, 0.20f, 0.40f to 0.60f),
                        "Right half" to Triple(0.55f, 0.20f, 0.40f to 0.60f)
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        regionPresets.forEach { (label, spec) ->
                            val (l, t, wh) = spec
                            val (w, h) = wh
                            val matches = kotlin.math.abs(payload.left - l) < 0.02f &&
                                kotlin.math.abs(payload.top - t) < 0.02f &&
                                kotlin.math.abs(payload.width - w) < 0.02f &&
                                kotlin.math.abs(payload.height - h) < 0.02f
                            FilterChip(
                                selected = matches,
                                onClick = { updateInputConfig(payload.copy(left = l, top = t, width = w, height = h)) },
                                label = { Text(label) }
                            )
                        }
                    }

                    if (currentAction == MappedTargetAction.SCREEN_CLICK) {
                        OutlinedTextField(
                            value = payload.targetPackage.orEmpty(),
                            onValueChange = { updateInputConfig(payload.copy(targetPackage = it.ifBlank { null })) },
                            label = { Text("Target app package (optional)") },
                            placeholder = { Text("e.g. com.ichi2.anki") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    if (activePress == PressType.SINGLE_CLICK) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Repeat while held", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                                Text("Keep scrolling or tapping while holding the button", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(
                                checked = payload.repeatWhileHeld,
                                onCheckedChange = { updateInputConfig(payload.copy(repeatWhileHeld = it)) }
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = {
                                if (countdown > 0) {
                                    testJob?.cancel()
                                    countdown = 0
                                } else {
                                    testJob = testScope.launch {
                                        try {
                                            for (i in 3 downTo 1) {
                                                countdown = i
                                                delay(1000)
                                            }
                                            AndroidGenericInputDispatcher.dispatch(currentAction, payload)
                                        } finally {
                                            countdown = 0
                                        }
                                    }
                                }
                            },
                            enabled = capabilities.isValidInputConfig(currentAction, payload),
                            modifier = Modifier.heightIn(min = 44.dp)
                        ) {
                            Text(if (countdown > 0) "Cancel ($countdown)" else "Test in 3s")
                        }
                        TextButton(
                            onClick = { showFineTune = !showFineTune },
                            modifier = Modifier.heightIn(min = 44.dp)
                        ) {
                            Text(if (showFineTune) "Hide %" else "Fine-tune %")
                        }
                    }

                    if (showFineTune) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PercentField("Left %", payload.left, Modifier.weight(1f)) { updateInputConfig(payload.copy(left = it)) }
                            PercentField("Top %", payload.top, Modifier.weight(1f)) { updateInputConfig(payload.copy(top = it)) }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PercentField("Width %", payload.width, Modifier.weight(1f)) { updateInputConfig(payload.copy(width = it)) }
                            PercentField("Height %", payload.height, Modifier.weight(1f)) { updateInputConfig(payload.copy(height = it)) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PercentField(
    label: String,
    value: Float,
    modifier: Modifier = Modifier,
    onChange: (Float) -> Unit
) {
    var text by remember(value) { mutableStateOf((value * 100f).roundToInt().toString()) }
    OutlinedTextField(
        value = text,
        onValueChange = { raw ->
            val digits = raw.filter { it.isDigit() }
            text = digits
            digits.toIntOrNull()?.let { pct ->
                onChange((pct.coerceIn(0, 100)) / 100f)
            }
        },
        label = { Text(label) },
        singleLine = true,
        modifier = modifier
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActionCategoryGroup(
    title: String,
    actions: List<MappedTargetAction>,
    selected: MappedTargetAction,
    onSelect: (MappedTargetAction) -> Unit
) {
    if (actions.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            actions.forEach { action ->
                val isSelected = selected == action
                FilterChip(
                    selected = isSelected,
                    onClick = { onSelect(action) },
                    label = {
                        Text(
                            text = action.displayLabel(PlatformKind.ANDROID)
                                .removePrefix("Anki: ")
                                .removePrefix("MyWhoosh: "),
                            maxLines = 1
                        )
                    },
                    leadingIcon = if (isSelected) {
                        { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                    } else null,
                    modifier = Modifier.heightIn(min = 42.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ControllerPresetScreen(
    config: AppConfiguration,
    bleState: BleConnectionState,
    pressedButtons: Set<ClickButton>,
    isWideScreen: Boolean,
    initialSelectedButton: ClickButton?,
    onClearInitialSelection: () -> Unit,
    onConfigChange: (AppConfiguration) -> Unit
) {
    val capabilities = remember { PlatformCapabilities.android() }
    val activePreset = PresetStore.active(config) ?: return

    val twoControllers = config.podAssignment == PodAssignment.BOTH_CONTROLLERS
    val nativeViewer = activePreset.ankiTarget == AnkiTarget.ANKIDROID &&
        config.ankiDroidDeliveryMode == AnkiDroidDeliveryMode.NATIVE_VIEWER
    val displayPreset = activePreset.copy(bindings = activePreset.bindings.mapValues { (key, _) ->
        PresetStore.effectiveAction(activePreset, key, config)
    })
    var showLeftPod by remember(twoControllers) {
        mutableStateOf(twoControllers && bleState == BleConnectionState.CONNECTED_LEFT_ONLY)
    }
    var selectedButton by remember { mutableStateOf<ClickButton?>(null) }
    var showBottomSheet by remember { mutableStateOf(false) }
    var templateMenuOpen by remember { mutableStateOf(false) }
    var moreMenuOpen by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }

    LaunchedEffect(initialSelectedButton) {
        if (initialSelectedButton != null) {
            showLeftPod = twoControllers && !initialSelectedButton.isRightPod
            selectedButton = initialSelectedButton
            if (!isWideScreen) showBottomSheet = true
            onClearInitialSelection()
        }
    }

    // Default a selected button in wide two-pane mode so the right inspector is immediately useful
    LaunchedEffect(isWideScreen, showLeftPod) {
        if (isWideScreen && (selectedButton == null || selectedButton?.isRightPod == showLeftPod)) {
            selectedButton = if (showLeftPod) ClickButton.UP else ClickButton.A
        }
    }

    fun updateActivePreset(updated: MappingPreset) {
        onConfigChange(
            config.copy(
                presets = config.presets.map { if (it.id == activePreset.id) updated else it }
            )
        )
    }

    val hasAnkiBinding = PresetStore.activePresetUsesAnki(config)
    val hasUnsupportedAnkiWebAction = activePreset.ankiTarget == AnkiTarget.ANKIWEB &&
        activePreset.bindings.values.any { it == MappedTargetAction.ANKI_UNDO || it == MappedTargetAction.ANKI_BURY }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxWidth()) {
        // Preset switcher bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                config.presets.forEach { preset ->
                    val isActive = preset.id == activePreset.id
                    FilterChip(
                        selected = isActive,
                        onClick = { onConfigChange(config.copy(activePresetId = preset.id)) },
                        label = { Text(preset.name) },
                        leadingIcon = if (isActive) {
                            { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                        } else null,
                        modifier = Modifier.heightIn(min = 42.dp)
                    )
                }
            }

            Box {
                FilledTonalIconButton(onClick = { templateMenuOpen = true }) {
                    Icon(Icons.Default.Add, contentDescription = "New preset")
                }
                DropdownMenu(expanded = templateMenuOpen, onDismissRequest = { templateMenuOpen = false }) {
                    PresetStore.templates(capabilities).forEach { template ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(template.displayName(capabilities), fontWeight = FontWeight.SemiBold)
                                    Text(
                                        template.description(capabilities),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            },
                            onClick = {
                                val created = PresetStore.createFromTemplate(template, capabilities)
                                onConfigChange(config.copy(presets = config.presets + created, activePresetId = created.id))
                                templateMenuOpen = false
                            }
                        )
                    }
                }
            }

            Box {
                IconButton(onClick = { moreMenuOpen = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = "Preset options")
                }
                DropdownMenu(expanded = moreMenuOpen, onDismissRequest = { moreMenuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text("Rename preset") },
                        leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                        onClick = {
                            moreMenuOpen = false
                            showRenameDialog = true
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Duplicate") },
                        leadingIcon = { Icon(Icons.Default.ContentCopy, contentDescription = null) },
                        onClick = {
                            val dup = activePreset.copy(id = PresetStore.newId(), name = "${activePreset.name} copy")
                            onConfigChange(config.copy(presets = config.presets + dup, activePresetId = dup.id))
                            moreMenuOpen = false
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Reset to Anki defaults") },
                        leadingIcon = { Icon(Icons.Default.RestartAlt, contentDescription = null) },
                        onClick = {
                            val fresh = PresetStore.createFromTemplate(
                                if (activePreset.ankiTarget == AnkiTarget.ANKIWEB) PresetTemplate.ANKI_WEB else PresetTemplate.ANKI_LOCAL,
                                capabilities,
                                nameOverride = activePreset.name
                            )
                            updateActivePreset(activePreset.copy(bindings = fresh.bindings, inputConfigs = fresh.inputConfigs))
                            moreMenuOpen = false
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Clear all buttons") },
                        leadingIcon = { Icon(Icons.Default.ClearAll, contentDescription = null) },
                        onClick = {
                            updateActivePreset(
                                activePreset.copy(
                                    bindings = activePreset.bindings.mapValues { MappedTargetAction.NONE },
                                    inputConfigs = emptyMap()
                                )
                            )
                            moreMenuOpen = false
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Delete preset") },
                        enabled = config.presets.size > 1,
                        leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null) },
                        onClick = {
                            moreMenuOpen = false
                            showDeleteDialog = true
                        }
                    )
                }
            }
        }

        // Anki target selector (shown when preset uses Anki)
        if (hasAnkiBinding) {
            val targets = listOf(
                AnkiTarget.ANKIDROID to "AnkiDroid",
                AnkiTarget.ANKIWEB to "AnkiWeb",
                AnkiTarget.ANKICONNECT to "Desktop LAN"
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                targets.forEachIndexed { idx, (target, label) ->
                    SegmentedButton(
                        selected = activePreset.ankiTarget == target,
                        onClick = { updateActivePreset(activePreset.copy(ankiTarget = target)) },
                        shape = SegmentedButtonDefaults.itemShape(index = idx, count = targets.size),
                        label = { Text(label) }
                    )
                }
            }
        }

        if (hasUnsupportedAnkiWebAction) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "AnkiWeb does not support Undo or Bury. Tap those buttons on the controller to pick another action.",
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(14.dp)
                )
            }
        }

        // Controller side switcher
        if (twoControllers) SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            SegmentedButton(
                selected = showLeftPod,
                onClick = { showLeftPod = true },
                shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                label = { Text("Arrows (Left)") }
            )
            SegmentedButton(
                selected = !showLeftPod,
                onClick = { showLeftPod = false },
                shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                label = { Text("Buttons (Right)") }
            )
        }

        // Main visual mapper: two-pane on tablets, visual pod + modal sheet on phones
        if (isWideScreen) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.Top
            ) {
                VisualControllerPod(
                    preset = displayPreset,
                    showLeftArrowPod = showLeftPod,
                    selectedButton = selectedButton,
                    pressedButtons = pressedButtons,
                    onButtonTap = { btn -> selectedButton = btn },
                    modifier = Modifier.weight(1f)
                )
                Surface(
                    shape = RoundedCornerShape(28.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier
                        .weight(1.1f)
                        .heightIn(max = 680.dp)
                ) {
                    val btn = selectedButton ?: if (showLeftPod) ClickButton.UP else ClickButton.A
                    ButtonActionInspector(
                        preset = activePreset,
                        button = btn,
                        onUpdatePreset = ::updateActivePreset,
                        nativeViewer = nativeViewer,
                        modifier = Modifier.padding(20.dp)
                    )
                }
            }
        } else {
            VisualControllerPod(
                preset = displayPreset,
                showLeftArrowPod = showLeftPod,
                selectedButton = selectedButton,
                pressedButtons = pressedButtons,
                onButtonTap = { btn ->
                    selectedButton = btn
                    showBottomSheet = true
                }
            )
        }
    }

    if (showBottomSheet && selectedButton != null && !isWideScreen) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showBottomSheet = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            ButtonActionInspector(
                preset = activePreset,
                button = selectedButton!!,
                onUpdatePreset = ::updateActivePreset,
                nativeViewer = nativeViewer,
                modifier = Modifier
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp)
                    .heightIn(max = 560.dp)
            )
        }
    }

    if (showRenameDialog) {
        var newName by remember(activePreset.id) { mutableStateOf(activePreset.name) }
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            title = { Text("Rename preset") },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    singleLine = true,
                    label = { Text("Preset name") },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    enabled = newName.isNotBlank(),
                    onClick = {
                        updateActivePreset(activePreset.copy(name = newName.trim()))
                        showRenameDialog = false
                    }
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("Delete ${activePreset.name}?") },
            text = { Text("This permanently removes this preset.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        val remaining = config.presets.filterNot { it.id == activePreset.id }
                        onConfigChange(config.copy(presets = remaining, activePresetId = remaining.first().id))
                        showDeleteDialog = false
                    }
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) { Text("Cancel") }
            }
        )
    }
}
