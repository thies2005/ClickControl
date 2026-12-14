package com.ankiride.bridge.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ankiride.bridge.anki.AnkiAccessibilityBridge
import com.ankiride.bridge.anki.AnkiDroidApiRepository
import com.ankiride.bridge.ble.PodKeepAlivePolicy
import com.ankiride.bridge.ble.ZwiftBleController
import com.ankiride.bridge.core.*
import com.ankiride.bridge.mywhoosh.MyShiftOverlayCalibrator
import com.ankiride.bridge.mywhoosh.OpenBikeProtocol
import com.ankiride.bridge.service.BridgeAccessibilityService
import com.ankiride.bridge.service.BridgeForegroundService
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

class MainActivity : ComponentActivity() {

    private val permissionRefreshTrigger = MutableStateFlow(0)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        permissionRefreshTrigger.value += 1
        DiagnosticLogger.info(LogCategory.PERMS, "BLE Permission result: $grants")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        DiagnosticLogger.configureLogFile(File(filesDir, "logs/clickcontrol.log"))
        requestBlePermissions()

        setContent {
            val refreshCount by permissionRefreshTrigger.collectAsStateWithLifecycle()
            ClickControlApp(
                permissionRefreshCount = refreshCount,
                onRequestPermissions = { requestBlePermissions() },
                onOpenAccessibility = { openAccessibilitySettings() },
                onOpenBatteryOpt = { requestIgnoreBatteryOptimizations() }
            )
        }
    }

    private fun requestBlePermissions() {
        val permissions = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                android.Manifest.permission.BLUETOOTH_SCAN,
                android.Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION)
        }) + if (Build.VERSION.SDK_INT >= 33) arrayOf(android.Manifest.permission.POST_NOTIFICATIONS) else emptyArray()
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            permissionRefreshTrigger.value += 1
        }
    }

    private fun openAccessibilitySettings() {
        DiagnosticLogger.info(LogCategory.PERMS, "Opening Android Accessibility Settings")
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun requestIgnoreBatteryOptimizations() {
        DiagnosticLogger.info(LogCategory.PERMS, "Requesting battery optimization exemption")
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
}

fun isAccessibilityServiceEnabled(context: Context): Boolean {
    if (BridgeAccessibilityService.activeInstance != null || BridgeAccessibilityService.isConnectedFlow.value) {
        return true
    }
    val enabledServices = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ) ?: return false
    return enabledServices.contains(context.packageName, ignoreCase = true)
}

fun isBatteryOptimizationExempt(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

fun areBlePermissionsGranted(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    } else {
        ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ClickControlApp(
    permissionRefreshCount: Int,
    onRequestPermissions: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenBatteryOpt: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val capabilities = remember { PlatformCapabilities.android() }
    val configuration = LocalConfiguration.current
    val screenWidthDp = configuration.screenWidthDp
    val compactHeight = configuration.screenHeightDp < 500
    val useNavigationRail = screenWidthDp >= 600
    val isWideScreen = screenWidthDp >= 840

    val isRunning by BridgeForegroundService.isRunningFlow.collectAsStateWithLifecycle()
    val bleState by BridgeForegroundService.connectionStateFlow.collectAsStateWithLifecycle()
    val a11yConnected by BridgeAccessibilityService.isConnectedFlow.collectAsStateWithLifecycle()
    val rightMac by ZwiftBleController.lastRightMac.collectAsStateWithLifecycle()
    val leftMac by ZwiftBleController.lastLeftMac.collectAsStateWithLifecycle()
    val podBattery by ZwiftBleController.sharedPodBattery.collectAsStateWithLifecycle()
    val pressedButtons by ZwiftBleController.pressedButtons.collectAsStateWithLifecycle()
    val openBikeClients by BridgeForegroundService.openBikeConnectedClientsFlow.collectAsStateWithLifecycle()
    val openBikeServerRunning by BridgeForegroundService.openBikeServerRunningFlow.collectAsStateWithLifecycle()
    val openBikeError by BridgeForegroundService.openBikeServerErrorFlow.collectAsStateWithLifecycle()
    val lastIssue by DiagnosticLogger.lastIssue.collectAsStateWithLifecycle()
    val discovered by ZwiftBleController.discoveredAddresses.collectAsStateWithLifecycle()
    val controllerNotice by BridgeForegroundService.controllerNoticeFlow.collectAsStateWithLifecycle()

    var startupDefaultApplied by rememberSaveable { mutableStateOf(false) }
    var config by remember {
        val initial = if (isRunning) {
            BridgeForegroundService.currentConfig
        } else {
            val loaded = ButtonMappingStore.loadFullConfiguration(context)
            if (!startupDefaultApplied) PresetStore.applyStartupDefaultPreset(loaded) else loaded
        }
        startupDefaultApplied = true
        mutableStateOf(initial)
    }
    var page by rememberSaveable { mutableIntStateOf(0) }
    var showDiagnostics by rememberSaveable { mutableStateOf(false) }
    var pendingControllerButton by remember { mutableStateOf<ClickButton?>(null) }

    val switchedPreset by BridgeForegroundService.presetSwitch.collectAsStateWithLifecycle()
    LaunchedEffect(switchedPreset) {
        switchedPreset?.let {
            config = config.copy(activePresetId = it)
            BridgeForegroundService.consumePresetSwitch(it)
        }
    }
    BackHandler(enabled = showDiagnostics || page != 0) {
        when {
            showDiagnostics -> showDiagnostics = false
            else -> page = 0
        }
    }

    var showDesktopAnki by remember { mutableStateOf(false) }
    var portText by remember(config.ubuntuAnkiConnectPort) { mutableStateOf(config.ubuntuAnkiConnectPort.toString()) }
    var startupPresetMenuOpen by remember { mutableStateOf(false) }

    val activePreset = PresetStore.active(config)
    val activeTarget = activePreset?.ankiTarget?.let { capabilities.normalizeAnkiTarget(it) } ?: AnkiTarget.ANKIDROID
    val hasMyWhooshBinding = PresetStore.activePresetUsesMyWhoosh(config)
    val accessibilityRequired = PresetStore.requiresAccessibilityOnAndroid(activePreset, config)

    var a11yEnabled by remember { mutableStateOf(isAccessibilityServiceEnabled(context)) }
    var batteryExempt by remember { mutableStateOf(isBatteryOptimizationExempt(context)) }
    var bleGranted by remember { mutableStateOf(areBlePermissionsGranted(context)) }
    var didAutoStart by rememberSaveable { mutableStateOf(false) }

    fun refresh() {
        a11yEnabled = isAccessibilityServiceEnabled(context)
        batteryExempt = isBatteryOptimizationExempt(context)
        bleGranted = areBlePermissionsGranted(context)
    }

    LaunchedEffect(a11yConnected, permissionRefreshCount) { refresh() }
    LaunchedEffect(bleGranted) {
        if (!didAutoStart && bleGranted && config.autoStartOnControllerWake && !BridgeForegroundService.isRunningFlow.value) {
            didAutoStart = true
            BridgeForegroundService.startService(context, config)
        }
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refresh() }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(config) {
        ButtonMappingStore.saveFullConfiguration(context, config)
        if (BridgeForegroundService.isRunningFlow.value) BridgeForegroundService.startService(context, config)
    }
    LaunchedEffect(bleState, config.activePresetId, config.floatingHudPillEnabled) {
        val preset = PresetStore.active(config)
        FloatingHudPill.syncVisibility(
            service = BridgeAccessibilityService.activeInstance,
            enabled = config.floatingHudPillEnabled,
            bleState = bleState,
            presetName = preset?.name ?: "Default",
            ankiTarget = preset?.ankiTarget ?: AnkiTarget.ANKIDROID
        )
    }

    val systemDark = isSystemInDarkTheme()
    val activeDarkTheme = when (config.themeMode) {
        AppThemeMode.SYSTEM -> systemDark
        AppThemeMode.DARK, AppThemeMode.CARBON_HUD -> true
        AppThemeMode.LIGHT -> false
    }

    ClickControlExpressiveTheme(
        themeMode = config.themeMode,
        dynamicColorEnabled = config.dynamicColorEnabled
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            if (showDiagnostics) {
                DiagnosticsScreen(
                    config = config,
                    discovered = discovered,
                    onConfigChange = { config = it },
                    onBack = { showDiagnostics = false }
                )
            } else {
                val navItems = listOf(
                    Triple("Control", Icons.Default.Home, 0),
                    Triple("Study", Icons.Default.MenuBook, 1),
                    Triple("Presets", Icons.Default.Tune, 2),
                    Triple("Settings", Icons.Default.Settings, 3)
                )
                val floatingNavClearance = if (useNavigationRail) 12.dp else if (compactHeight) 68.dp else 86.dp

                val pageContent: @Composable (PaddingValues) -> Unit = { innerPadding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding),
                        contentAlignment = Alignment.TopCenter
                    ) {
                        when (page) {
                            0 -> ControlTab(
                                config = config,
                                activePreset = activePreset,
                                isRunning = isRunning,
                                bleState = bleState,
                                rightMac = rightMac,
                                leftMac = leftMac,
                                podBattery = podBattery,
                                hasMyWhooshBinding = hasMyWhooshBinding,
                                openBikeClients = openBikeClients,
                                openBikeServerRunning = openBikeServerRunning,
                                openBikeError = openBikeError,
                                lastIssue = lastIssue,
                                controllerNotice = controllerNotice,
                                bleGranted = bleGranted,
                                batteryExempt = batteryExempt,
                                a11yEnabled = a11yEnabled,
                                accessibilityRequired = accessibilityRequired,
                                bottomClearance = floatingNavClearance,
                                onConfigChange = { config = it },
                                onToggleService = {
                                    if (isRunning) BridgeForegroundService.stopService(context)
                                    else if (!bleGranted) onRequestPermissions()
                                    else BridgeForegroundService.startService(context, config)
                                },
                                onOpenDiagnostics = { showDiagnostics = true },
                                onOpenSettings = { page = 3 },
                                onEditButton = { btn ->
                                    pendingControllerButton = btn
                                    page = 2
                                },
                                onOpenPresets = { page = 2 },
                                onCreatePreset = {
                                    val preset = PresetStore.createFromTemplate(PresetTemplate.BLANK, capabilities)
                                    config = config.copy(presets = config.presets + preset, activePresetId = preset.id)
                                    page = 2
                                }
                            )

                            1 -> StudyTab(
                                config = config,
                                darkTheme = activeDarkTheme,
                                bottomClearance = floatingNavClearance,
                                onSwitchToBuiltIn = {
                                    config = config.copy(ankiDroidDeliveryMode = AnkiDroidDeliveryMode.NATIVE_VIEWER)
                                }
                            )

                            2 -> Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .widthIn(max = if (isWideScreen) 1120.dp else 840.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(18.dp)
                            ) {
                                ControllerPresetScreen(
                                    config = config,
                                    bleState = bleState,
                                    pressedButtons = pressedButtons,
                                    isWideScreen = isWideScreen,
                                    initialSelectedButton = pendingControllerButton,
                                    onClearInitialSelection = { pendingControllerButton = null },
                                    onConfigChange = { config = it }
                                )
                                Spacer(modifier = Modifier.height(floatingNavClearance))
                            }

                            else -> Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .widthIn(max = 840.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(18.dp)
                            ) {
                                SettingsTab(
                                    config = config,
                                    activeTarget = activeTarget,
                                    a11yEnabled = a11yEnabled,
                                    batteryExempt = batteryExempt,
                                    bleGranted = bleGranted,
                                    accessibilityRequired = accessibilityRequired,
                                    showDesktopAnki = showDesktopAnki,
                                    portText = portText,
                                    startupPresetMenuOpen = startupPresetMenuOpen,
                                    onToggleDesktopAnki = { showDesktopAnki = it },
                                    onPortTextChange = { portText = it },
                                    onStartupPresetMenuChange = { startupPresetMenuOpen = it },
                                    onConfigChange = { config = it },
                                    onRequestPermissions = onRequestPermissions,
                                    onOpenAccessibility = onOpenAccessibility,
                                    onOpenBatteryOpt = onOpenBatteryOpt,
                                    onOpenDiagnostics = { showDiagnostics = true }
                                )
                                Spacer(modifier = Modifier.height(floatingNavClearance))
                            }
                        }
                    }
                }

                if (useNavigationRail) {
                    Row(modifier = Modifier.fillMaxSize()) {
                        NavigationRail(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            header = {
                                Spacer(Modifier.height(8.dp))
                                StatusPill(
                                    text = if (isRunning) "On" else "Off",
                                    dotColor = if (isRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                                )
                            }
                        ) {
                            Spacer(Modifier.height(12.dp))
                            navItems.forEach { (label, icon, idx) ->
                                NavigationRailItem(
                                    selected = page == idx,
                                    onClick = { page = idx },
                                    icon = { Icon(icon, contentDescription = label) },
                                    label = { Text(label) }
                                )
                            }
                        }
                        Scaffold(
                            topBar = {
                                if (!compactHeight || page != 1) {
                                    ClickControlTopBar(page = page, isRunning = isRunning, showPill = false)
                                }
                            },
                            containerColor = MaterialTheme.colorScheme.background,
                            content = pageContent
                        )
                    }
                } else {
                    Box(modifier = Modifier.fillMaxSize()) {
                        Scaffold(
                            topBar = {
                                if (!compactHeight || page != 1) {
                                    ClickControlTopBar(page = page, isRunning = isRunning, showPill = false)
                                }
                            },
                            containerColor = MaterialTheme.colorScheme.background,
                            content = pageContent
                        )
                        FloatingPillNavBar(
                            items = navItems,
                            selectedPage = page,
                            compact = compactHeight,
                            onSelect = { page = it },
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .navigationBarsPadding()
                                .padding(horizontal = 16.dp, vertical = if (compactHeight) 6.dp else 10.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FloatingPillNavBar(
    items: List<Triple<String, ImageVector, Int>>,
    selectedPage: Int,
    compact: Boolean,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
        shadowElevation = 8.dp
    ) {
        Row(
            modifier = Modifier
                .selectableGroup()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 6.dp, vertical = if (compact) 4.dp else 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            items.forEach { (label, icon, idx) ->
                val selected = selectedPage == idx
                val showLabel = selected || !compact
                Surface(
                    shape = CircleShape,
                    color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                    modifier = Modifier
                        .clip(CircleShape)
                        .selectable(
                            selected = selected,
                            role = Role.Tab,
                            onClick = { onSelect(idx) }
                        )
                ) {
                    Row(
                        modifier = Modifier
                            .heightIn(min = 44.dp)
                            .padding(
                                horizontal = if (selected) 12.dp else 10.dp,
                                vertical = if (compact) 6.dp else 8.dp
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = if (showLabel) null else label,
                            modifier = Modifier.size(18.dp),
                            tint = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (showLabel) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ClickControlTopBar(page: Int, isRunning: Boolean, showPill: Boolean) {
    TopAppBar(
        title = {
            Text(
                text = when (page) {
                    0 -> "ClickControl"
                    1 -> "Study"
                    2 -> "Presets"
                    else -> "Settings"
                },
                style = MaterialTheme.typography.headlineSmall
            )
        },
        actions = {
            if (showPill) {
                Box(modifier = Modifier.padding(end = 14.dp)) {
                    StatusPill(
                        text = if (isRunning) "Active" else "Stopped",
                        dotColor = if (isRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                    )
                }
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.background,
            titleContentColor = MaterialTheme.colorScheme.onBackground
        )
    )
}

@Composable
private fun StudyTab(
    config: AppConfiguration,
    darkTheme: Boolean,
    bottomClearance: androidx.compose.ui.unit.Dp,
    onSwitchToBuiltIn: () -> Unit
) {
    val context = LocalContext.current
    if (config.ankiDroidDeliveryMode == AnkiDroidDeliveryMode.NATIVE_VIEWER) {
        NativeAnkiViewer(
            onClose = null,
            darkTheme = darkTheme,
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 840.dp)
                .padding(bottom = bottomClearance)
        )
    } else {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 840.dp)
                .padding(horizontal = 16.dp, vertical = 14.dp)
                .padding(bottom = bottomClearance),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                shape = RoundedCornerShape(26.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Text(
                        text = "OFFICIAL ANKIDROID MODE",
                        color = MaterialTheme.colorScheme.primary,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp,
                        letterSpacing = 1.sp
                    )
                    Text(
                        text = "Study in Official AnkiDroid",
                        style = MaterialTheme.typography.headlineSmall
                    )
                    Text(
                        text = "Accessibility mode is active (default), preserving Long Y = Undo, Image Occlusion, and audio playback directly inside AnkiDroid. You can also switch to the Built-In Viewer for zero-accessibility study right in this tab.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = {
                                val intent = context.packageManager.getLaunchIntentForPackage(AnkiDroidApiRepository.PACKAGE)
                                if (intent != null) {
                                    runCatching { context.startActivity(intent) }
                                } else {
                                    Toast.makeText(context, "AnkiDroid is not installed", Toast.LENGTH_SHORT).show()
                                }
                            },
                            shape = CircleShape
                        ) {
                            Text("Open AnkiDroid")
                        }
                        FilledTonalButton(
                            onClick = onSwitchToBuiltIn,
                            shape = CircleShape
                        ) {
                            Text("Use Built-In Viewer")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ControlTab(
    config: AppConfiguration,
    activePreset: MappingPreset?,
    isRunning: Boolean,
    bleState: BleConnectionState,
    rightMac: String?,
    leftMac: String?,
    podBattery: Map<String, Int>,
    hasMyWhooshBinding: Boolean,
    openBikeClients: Int,
    openBikeServerRunning: Boolean,
    openBikeError: String?,
    lastIssue: LogEntry?,
    controllerNotice: PodKeepAlivePolicy.Notice?,
    bleGranted: Boolean,
    batteryExempt: Boolean,
    a11yEnabled: Boolean,
    accessibilityRequired: Boolean,
    bottomClearance: androidx.compose.ui.unit.Dp,
    onConfigChange: (AppConfiguration) -> Unit,
    onToggleService: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenSettings: () -> Unit,
    onEditButton: (ClickButton) -> Unit,
    onOpenPresets: () -> Unit,
    onCreatePreset: () -> Unit
) {
    val activeAlert = openBikeError ?: lastIssue?.takeIf {
        it.level == LogLevel.ERROR || it.level == LogLevel.WARN
    }?.let { "${it.category.name}: ${it.message}" }

    val connected = bleState in setOf(
        BleConnectionState.CONNECTED_RIGHT_ONLY,
        BleConnectionState.CONNECTED_LEFT_ONLY,
        BleConnectionState.CONNECTED_BOTH_PODS
    )
    val podStatusBase = when (bleState) {
        BleConnectionState.DISCONNECTED -> if (isRunning) "Searching…" else "Disconnected"
        BleConnectionState.SCANNING -> "Scanning…"
        BleConnectionState.CONNECTING, BleConnectionState.HANDSHAKING -> "Connecting…"
        BleConnectionState.CONNECTED_RIGHT_ONLY -> "Right pod"
        BleConnectionState.CONNECTED_LEFT_ONLY -> "Left pod"
        BleConnectionState.CONNECTED_BOTH_PODS -> "Both pods"
        BleConnectionState.ERROR -> "BLE error"
    }
    val batteryText = listOfNotNull(
        rightMac?.let { podBattery[it] }?.let { if (leftMac == null) "$it%" else "R $it%" },
        leftMac?.let { podBattery[it] }?.let { if (rightMac == null) "$it%" else "L $it%" }
    ).joinToString(" / ")
    val statusHeaderLabel = if (batteryText.isNotEmpty()) "$podStatusBase · $batteryText" else podStatusBase

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .widthIn(max = 840.dp),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = 8.dp,
            bottom = bottomClearance
        ),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Compact Status Header: ● Right pod · 50%  +  Connect/Connected pill
        item(key = "status_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                    modifier = Modifier.weight(1f, fill = false)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        connected -> Color(0xFF34D399)
                                        isRunning -> MaterialTheme.colorScheme.tertiary
                                        else -> MaterialTheme.colorScheme.outline
                                    }
                                )
                        )
                        Text(
                            text = statusHeaderLabel,
                            fontFamily = if (batteryText.isNotEmpty()) FontFamily.Monospace else FontFamily.Default,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Spacer(Modifier.width(10.dp))
                Button(
                    onClick = onToggleService,
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isRunning) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.primary,
                        contentColor = if (isRunning) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onPrimary
                    )
                ) {
                    Text(
                        text = if (isRunning) "Disconnect" else "Connect",
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                }
            }
        }

        if (!activeAlert.isNullOrBlank()) {
            item(key = "active_alert") {
                val isError = openBikeError != null || lastIssue?.level == LogLevel.ERROR
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    color = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.tertiaryContainer
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = activeAlert,
                            color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onTertiaryContainer,
                            style = MaterialTheme.typography.bodySmall
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(onClick = onOpenDiagnostics, shape = CircleShape) { Text("Diagnostics") }
                            TextButton(onClick = { DiagnosticLogger.dismissLastIssue() }) { Text("Dismiss") }
                        }
                    }
                }
            }
        }

        if (controllerNotice != null && isRunning) {
            item(key = "controller_notice") {
                ControllerNoticeCard(
                    notice = controllerNotice,
                    onOpenDiagnostics = onOpenDiagnostics,
                    onStopBridge = { if (isRunning) onToggleService() }
                )
            }
        }

        if (!bleGranted || !batteryExempt || (accessibilityRequired && !a11yEnabled)) {
            item(key = "permissions_banner") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                "Permissions needed",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            Text(
                                buildList {
                                    if (!bleGranted) add("Bluetooth")
                                    if (!batteryExempt) add("Battery")
                                    if (accessibilityRequired && !a11yEnabled) add("Accessibility")
                                }.joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                            )
                        }
                        FilledTonalButton(onClick = onOpenSettings, shape = CircleShape) { Text("Review") }
                    }
                }
            }
        }

        // Option 4 LIVE PROFILE Hero Card (28.dp rounded container)
        if (activePreset != null) {
            item(key = "live_profile_hero") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(28.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.Top
                        ) {
                            Column(
                                modifier = Modifier.weight(1f).padding(end = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = "LIVE PROFILE",
                                    color = MaterialTheme.colorScheme.primary,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 11.sp,
                                    letterSpacing = 1.1.sp
                                )
                                Text(
                                    text = activePreset.name,
                                    style = MaterialTheme.typography.headlineSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            TextButton(
                                onClick = onOpenPresets,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text("Edit", fontWeight = FontWeight.SemiBold)
                            }
                        }

                        // OpenBikeControl LAN pill when active preset uses cycling
                        if (hasMyWhooshBinding || openBikeServerRunning) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .clip(CircleShape)
                                            .background(if (openBikeClients > 0) Color(0xFF34D399) else MaterialTheme.colorScheme.outline)
                                    )
                                    Text(
                                        text = "${OpenBikeProtocol.SERVICE_NAME_ANDROID} · :${config.openBikeServerPort}",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }

                        // 2x2 Grid of colored Y / B / Z / A chips (+ optional '+' and Left pod if Two-Controller Mode)
                        fun hasAnyBinding(btn: ClickButton): Boolean = PressType.entries.any { press ->
                            PresetStore.shortActionLabel(activePreset, PresetBindingKey(btn, press), config, PlatformKind.ANDROID) != null
                        }
                        val legendButtons = buildList {
                            addAll(listOf(ClickButton.Y, ClickButton.B, ClickButton.Z, ClickButton.A))
                            if (hasAnyBinding(ClickButton.SHIFT_UP_RIGHT)) add(ClickButton.SHIFT_UP_RIGHT)
                            if (config.podAssignment == PodAssignment.BOTH_CONTROLLERS) {
                                listOf(ClickButton.UP, ClickButton.DOWN, ClickButton.LEFT, ClickButton.RIGHT, ClickButton.SHIFT_DOWN_LEFT).forEach { btn ->
                                    if (hasAnyBinding(btn)) {
                                        add(btn)
                                    }
                                }
                            }
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            legendButtons.chunked(2).forEach { rowButtons ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    rowButtons.forEach { button ->
                                        val pressLabel = PresetStore.shortActionLabel(
                                            activePreset,
                                            PresetBindingKey(button, PressType.SINGLE_CLICK),
                                            config,
                                            PlatformKind.ANDROID
                                        )
                                        val holdLabel = PresetStore.shortActionLabel(
                                            activePreset,
                                            PresetBindingKey(button, PressType.LONG_PRESS),
                                            config,
                                            PlatformKind.ANDROID
                                        )
                                        val doubleLabel = PresetStore.shortActionLabel(
                                            activePreset,
                                            PresetBindingKey(button, PressType.DOUBLE_TAP),
                                            config,
                                            PlatformKind.ANDROID
                                        )
                                        val secondaryLegend = when {
                                            holdLabel != null -> "HOLD: $holdLabel"
                                            doubleLabel != null -> "2×: $doubleLabel"
                                            else -> "SINGLE"
                                        }
                                        Surface(
                                            onClick = { onEditButton(button) },
                                            shape = RoundedCornerShape(16.dp),
                                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                                            ) {
                                                HardwareButtonBadge(button, sizeDp = 32)
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        text = pressLabel ?: "—",
                                                        style = MaterialTheme.typography.titleSmall,
                                                        fontWeight = FontWeight.Bold,
                                                        color = MaterialTheme.colorScheme.onSurface,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                    Text(
                                                        text = secondaryLegend,
                                                        fontFamily = FontFamily.Monospace,
                                                        fontSize = 10.sp,
                                                        color = if (holdLabel != null || doubleLabel != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    if (rowButtons.size == 1) Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }
        }

        // Section label for preset list
        item(key = "profiles_heading") {
            Text(
                text = "PROFILES",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
                letterSpacing = 1.sp,
                modifier = Modifier.padding(start = 6.dp, top = 2.dp)
            )
        }

        // Vertical list of 22.dp rounded preset cards with stable keys
        items(items = config.presets, key = { it.id }) { preset ->
            val selected = preset.id == activePreset?.id
            val capabilityBadge = PresetStore.androidCapabilityBadge(preset, config)
            val summaryLine = PresetStore.presetSummaryLine(preset, config, PlatformKind.ANDROID)
            Surface(
                onClick = { onConfigChange(config.copy(activePresetId = preset.id)) },
                shape = RoundedCornerShape(22.dp),
                color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(
                    width = if (selected) 1.5.dp else 1.dp,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = preset.name,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = summaryLine,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f) else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Surface(
                            shape = CircleShape,
                            color = if (selected) MaterialTheme.colorScheme.surface.copy(alpha = 0.3f) else MaterialTheme.colorScheme.surfaceContainerHigh
                        ) {
                            Text(
                                text = capabilityBadge,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (selected) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = "Active",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }

        // Add Custom Profile button
        item(key = "new_custom_profile") {
            OutlinedButton(
                onClick = onCreatePreset,
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
            ) {
                Text("+ New Custom Profile", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun ControllerNoticeCard(
    notice: PodKeepAlivePolicy.Notice,
    onOpenDiagnostics: () -> Unit,
    onStopBridge: () -> Unit
) {
    // Zwift's Click v2 firmware: the 4-Arrow pod only works for about a minute per connection unless
    // the Zwift app unlocked it in the last ~24 hours (see PodKeepAlivePolicy).
    val isLocked = notice == PodKeepAlivePolicy.Notice.NOT_RESPONDING
    val title = if (isLocked) "4-Arrow controller is not responding" else "Controller needs a Zwift unlock"
    val body = if (isLocked) {
        "It accepts the connection but sends no buttons. Zwift's firmware locks this controller about a minute " +
            "after connecting unless the Zwift app unlocked it in the last 24 hours. To unlock it: stop this " +
            "bridge, pair the Click in the Zwift app for about 20 seconds, quit Zwift, then start the bridge " +
            "again. Without Zwift it works for one minute each time you switch the controller off and on. " +
            "Zwift does not lock the right-hand pod."
    } else {
        "Without it, Zwift's firmware stops this controller 60 seconds after connecting, so ClickControl " +
            "reconnects it every 45 seconds and a button pressed during those few seconds is lost. To remove " +
            "this, pair the Click in the Zwift app for about 20 seconds once a day, then quit Zwift."
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.tertiaryContainer
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onTertiaryContainer
                )
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
            }
            Text(
                body,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.9f)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isLocked) {
                    FilledTonalButton(onClick = onStopBridge) { Text("Stop for Zwift") }
                }
                TextButton(onClick = onOpenDiagnostics) { Text("Diagnostics") }
            }
        }
    }
}

@Composable
private fun ConnectionHeroCard(
    bleState: BleConnectionState,
    isRunning: Boolean,
    lastRightMac: String?,
    lastLeftMac: String?,
    showBikeNote: Boolean,
    openBikeConnected: Boolean,
    openBikePort: Int,
    onToggleService: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = if (isRunning) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = if (isRunning) "Bridge Active" else "Bridge Paused",
                        style = MaterialTheme.typography.headlineSmall,
                        color = if (isRunning) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = when {
                            isRunning && openBikeConnected -> "Connected to MyWhoosh via ${OpenBikeProtocol.SERVICE_NAME_ANDROID} (:$openBikePort)"
                            isRunning && showBikeNote -> "Advertising ${OpenBikeProtocol.SERVICE_NAME_ANDROID} on :$openBikePort"
                            isRunning -> "Listening for Zwift Click controller presses"
                            else -> "Start the bridge to connect your controller"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isRunning) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f) else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(12.dp))
                Button(
                    onClick = onToggleService,
                    shape = CircleShape,
                    modifier = Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isRunning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        contentColor = if (isRunning) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary
                    )
                ) {
                    Text(if (isRunning) "Stop" else "Start")
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                when (bleState) {
                    BleConnectionState.DISCONNECTED -> StatusPill("Disconnected", MaterialTheme.colorScheme.outline)
                    BleConnectionState.SCANNING -> StatusPill("Scanning for Zwift Click…", MaterialTheme.colorScheme.tertiary)
                    BleConnectionState.CONNECTING, BleConnectionState.HANDSHAKING ->
                        StatusPill("Connecting & handshaking…", MaterialTheme.colorScheme.tertiary)
                    BleConnectionState.CONNECTED_RIGHT_ONLY -> {
                        PodBadge("Right ${lastRightMac?.takeLast(5) ?: ""}".trim(), connected = true)
                        PodBadge("Left", connected = false)
                    }
                    BleConnectionState.CONNECTED_LEFT_ONLY -> {
                        PodBadge("Left Arrows ${lastLeftMac?.takeLast(5) ?: ""}".trim(), connected = true)
                        PodBadge("Right", connected = false)
                    }
                    BleConnectionState.CONNECTED_BOTH_PODS -> {
                        PodBadge("Left ${lastLeftMac?.takeLast(5) ?: ""}".trim(), connected = true)
                        PodBadge("Right ${lastRightMac?.takeLast(5) ?: ""}".trim(), connected = true)
                    }
                    BleConnectionState.ERROR -> StatusPill(
                        "Connection error",
                        MaterialTheme.colorScheme.error,
                        MaterialTheme.colorScheme.errorContainer,
                        MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }
        }
    }
}

@Composable
private fun PodBadge(label: String, connected: Boolean) {
    StatusPill(
        text = "$label · ${if (connected) "Connected" else "Off"}",
        dotColor = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
        containerColor = if (connected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        textColor = if (connected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@OptIn(ExperimentalMaterial3Api::class)
private const val controllerUnlockNote =
    "The Right lettered controller works without Zwift. The Left arrow controller needs a Zwift unlock roughly every 24 hours or automatic refreshes about once a minute, with a brief 1–2 second pause on the left."

@Composable
private fun SettingsTab(
    config: AppConfiguration,
    activeTarget: AnkiTarget,
    a11yEnabled: Boolean,
    batteryExempt: Boolean,
    bleGranted: Boolean,
    accessibilityRequired: Boolean,
    showDesktopAnki: Boolean,
    portText: String,
    startupPresetMenuOpen: Boolean,
    onToggleDesktopAnki: (Boolean) -> Unit,
    onPortTextChange: (String) -> Unit,
    onStartupPresetMenuChange: (Boolean) -> Unit,
    onConfigChange: (AppConfiguration) -> Unit,
    onRequestPermissions: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenBatteryOpt: () -> Unit,
    onOpenDiagnostics: () -> Unit
) {
    PermissionsChecklistCard(
        a11yEnabled = a11yEnabled,
        batteryExempt = batteryExempt,
        bleGranted = bleGranted,
        onRequestPermissions = onRequestPermissions,
        onOpenAccessibility = onOpenAccessibility,
        onOpenBatteryOpt = onOpenBatteryOpt,
        a11yRequired = accessibilityRequired
    )

    // Appearance (Material 3 Expressive + Dynamic Color + Carbon HUD)
    ExpressiveSection(title = "Appearance") {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Theme", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                AppThemeMode.entries.forEachIndexed { idx, mode ->
                    SegmentedButton(
                        selected = config.themeMode == mode,
                        onClick = { onConfigChange(config.copy(themeMode = mode)) },
                        shape = SegmentedButtonDefaults.itemShape(index = idx, count = AppThemeMode.entries.size),
                        label = {
                            Text(
                                text = if (mode == AppThemeMode.CARBON_HUD) "Carbon" else mode.displayName,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    )
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && config.themeMode != AppThemeMode.CARBON_HUD) {
            HorizontalDivider(modifier = Modifier.padding(horizontal = 18.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            ExpressiveSwitchRow(
                title = "Dynamic color (Material You)",
                subtitle = "Match your wallpaper colors",
                checked = config.dynamicColorEnabled,
                onCheckedChange = { onConfigChange(config.copy(dynamicColorEnabled = it)) }
            )
        }
    }

    ExpressiveSection(title = "AnkiDroid Mode") {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                AnkiDroidDeliveryMode.entries.forEachIndexed { index, mode ->
                    SegmentedButton(
                        selected = config.ankiDroidDeliveryMode == mode,
                        onClick = { onConfigChange(config.copy(ankiDroidDeliveryMode = mode)) },
                        shape = SegmentedButtonDefaults.itemShape(index, 2),
                        label = { Text(if (index == 0) "Official app" else "Built-In Viewer") }
                    )
                }
            }
            Text(
                if (config.ankiDroidDeliveryMode == AnkiDroidDeliveryMode.ACCESSIBILITY_APP)
                    "Official AnkiDroid app via Accessibility (default)."
                else "Uses AnkiDroid database access. Supports standard and Cloze cards.",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }

    ExpressiveSection(title = "Controller Mode") {
        ExpressiveSwitchRow(
            title = "Two-Controller Mode",
            subtitle = "Right lettered and Left arrow controllers",
            checked = config.podAssignment == PodAssignment.BOTH_CONTROLLERS,
            onCheckedChange = { enabled ->
                onConfigChange(config.copy(podAssignment = if (enabled) PodAssignment.BOTH_CONTROLLERS else PodAssignment.RIGHT_CONTROLLER_ONLY))
            }
        )
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
        ) {
            Text(
                text = controllerUnlockNote,
                modifier = Modifier.padding(12.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
        }
        ExpressiveSwitchRow(
            title = "Any Single Controller",
            subtitle = "Advanced fallback for Click v1 or a pinned controller",
            checked = config.podAssignment == PodAssignment.SINGLE_CONTROLLER,
            onCheckedChange = {
                onConfigChange(config.copy(podAssignment = if (it) PodAssignment.SINGLE_CONTROLLER else PodAssignment.RIGHT_CONTROLLER_ONLY))
            }
        )
    }

    ExpressiveSection(title = "Right Pod Keep-Alive") {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val intervals = listOf(55 to "55s (Default)", 45 to "45s", 0 to "Off (Sleep)")
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                intervals.forEachIndexed { index, (seconds, label) ->
                    SegmentedButton(
                        selected = config.rightPodIdleRebootSec == seconds,
                        onClick = { onConfigChange(config.copy(rightPodIdleRebootSec = seconds)) },
                        shape = SegmentedButtonDefaults.itemShape(index, intervals.size),
                        label = {
                            Text(
                                text = label,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    )
                }
            }
            Text(
                "A button press resets the timer. Off lets the pod sleep to save battery. Press any button to wake it.",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }

    // Startup & Feedback
    ExpressiveSection(title = "Behavior & Feedback") {
        val startupName = config.defaultPresetId
            ?.let { id -> config.presets.firstOrNull { it.id == id }?.name }
            ?: "Last used preset"
        ExpressiveActionRow(
            title = "Default preset on launch",
            subtitle = startupName,
            trailing = {
                Box {
                    FilledTonalButton(onClick = { onStartupPresetMenuChange(true) }) {
                        Text("Choose")
                    }
                    DropdownMenu(expanded = startupPresetMenuOpen, onDismissRequest = { onStartupPresetMenuChange(false) }) {
                        DropdownMenuItem(
                            text = { Text("Last used preset") },
                            onClick = {
                                onConfigChange(config.copy(defaultPresetId = null))
                                onStartupPresetMenuChange(false)
                            }
                        )
                        config.presets.forEach { preset ->
                            DropdownMenuItem(
                                text = { Text(preset.name) },
                                onClick = {
                                    onConfigChange(config.copy(defaultPresetId = preset.id))
                                    onStartupPresetMenuChange(false)
                                }
                            )
                        }
                    }
                }
            }
        )
        HorizontalDivider(modifier = Modifier.padding(horizontal = 18.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        ExpressiveSwitchRow(
            title = "Auto-start bridge on app open",
            subtitle = "Start scanning automatically when ClickControl opens",
            checked = config.autoStartOnControllerWake,
            onCheckedChange = { onConfigChange(config.copy(autoStartOnControllerWake = it)) }
        )
        HorizontalDivider(modifier = Modifier.padding(horizontal = 18.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        ExpressiveSwitchRow(
            title = "Floating status pill",
            subtitle = "Compact overlay pill — tap anytime to switch presets",
            checked = config.floatingHudPillEnabled,
            onCheckedChange = { onConfigChange(config.copy(floatingHudPillEnabled = it)) }
        )
        HorizontalDivider(modifier = Modifier.padding(horizontal = 18.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        ExpressiveSwitchRow(
            title = "Haptic feedback",
            subtitle = "Vibrate on controller button actions",
            checked = config.hapticFeedbackEnabled,
            onCheckedChange = { onConfigChange(config.copy(hapticFeedbackEnabled = it)) }
        )
        HorizontalDivider(modifier = Modifier.padding(horizontal = 18.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        ExpressiveSwitchRow(
            title = "Audio feedback",
            subtitle = "Play soft confirmation tones on controller presses",
            checked = config.audioFeedbackEnabled,
            onCheckedChange = { onConfigChange(config.copy(audioFeedbackEnabled = it)) }
        )
    }

    // Integrations: MyWhoosh & Desktop Anki LAN
    ExpressiveSection(
        title = "MyWhoosh Cycling",
        description = "Only used by presets that include cycling actions."
    ) {
        MyWhooshLocation.entries.forEachIndexed { idx, loc ->
            val selected = config.myWhooshLocation == loc
            ExpressiveRadioRow(
                title = loc.displayName,
                subtitle = if (loc == MyWhooshLocation.ON_THIS_DEVICE) {
                    "Enables on-device touch shift fallback & target calibration"
                } else {
                    "Connects to MyWhoosh on another device over Wi-Fi"
                },
                selected = selected,
                onClick = { onConfigChange(config.copy(myWhooshLocation = loc)) }
            )
            if (idx == 0) HorizontalDivider(modifier = Modifier.padding(horizontal = 18.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        }
        if (config.myWhooshLocation == MyWhooshLocation.ON_THIS_DEVICE) {
            HorizontalDivider(modifier = Modifier.padding(horizontal = 18.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            ExpressiveSwitchRow(
                title = "Touch shift fallback",
                subtitle = "Tap calibrated gear buttons when OpenBikeControl is disconnected",
                checked = config.useMyShiftTouchFallbackWhenNoClient,
                onCheckedChange = { onConfigChange(config.copy(useMyShiftTouchFallbackWhenNoClient = it)) }
            )
            if (config.useMyShiftTouchFallbackWhenNoClient) {
                Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp)) {
                    FilledTonalButton(
                        onClick = {
                            BridgeAccessibilityService.activeInstance?.let {
                                MyShiftOverlayCalibrator.showCalibrationOverlay(it)
                            }
                        },
                        enabled = a11yEnabled,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) {
                        Text("Calibrate touch shift targets")
                    }
                }
            }
        }
    }

    val desktopAnkiExpanded = showDesktopAnki || activeTarget == AnkiTarget.ANKICONNECT
    ExpressiveSection(title = "Desktop Anki (LAN)") {
        ExpressiveActionRow(
            title = "AnkiConnect over Wi-Fi",
            subtitle = "${config.ubuntuAnkiConnectHost}:${config.ubuntuAnkiConnectPort}",
            trailing = {
                TextButton(onClick = { onToggleDesktopAnki(!desktopAnkiExpanded) }) {
                    Text(if (desktopAnkiExpanded) "Hide" else "Configure")
                }
            },
            onClick = { onToggleDesktopAnki(!desktopAnkiExpanded) }
        )
        if (desktopAnkiExpanded) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = config.ubuntuAnkiConnectHost,
                    onValueChange = { onConfigChange(config.copy(ubuntuAnkiConnectHost = it)) },
                    label = { Text("Host IPv4 address") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = { raw ->
                        val digits = raw.filter(Char::isDigit)
                        onPortTextChange(digits)
                        digits.toIntOrNull()?.takeIf { port -> port in 1..65535 }?.let { port ->
                            onConfigChange(config.copy(ubuntuAnkiConnectPort = port))
                        }
                    },
                    label = { Text("Port") },
                    isError = portText.toIntOrNull() !in 1..65535,
                    supportingText = { if (portText.toIntOrNull() !in 1..65535) Text("Enter a port from 1 to 65535") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }

    // Diagnostics & Hardware entry row
    ExpressiveSection(title = "Diagnostics") {
        ExpressiveActionRow(
            title = "Logs & hardware diagnostics",
            subtitle = "Live BLE packets, Click v2 session status, and optional MAC pinning",
            leading = { Icon(Icons.Default.BugReport, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            trailing = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null) },
            onClick = onOpenDiagnostics
        )
    }
}

@Composable
fun PermissionsChecklistCard(
    a11yEnabled: Boolean,
    batteryExempt: Boolean,
    bleGranted: Boolean,
    onRequestPermissions: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenBatteryOpt: () -> Unit,
    a11yRequired: Boolean = true
) {
    val allReady = (!a11yRequired || a11yEnabled) && batteryExempt && bleGranted
    var expandedWhenReady by remember { mutableStateOf(false) }

    if (allReady && !expandedWhenReady) {
        Surface(
            modifier = Modifier.fillMaxWidth().clickable { expandedWhenReady = true },
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.primaryContainer
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = "All required permissions ready",
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        style = MaterialTheme.typography.titleSmall
                    )
                }
                Text(
                    text = "Show",
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }
        return
    }

    ExpressiveSection(title = "System Permissions") {
        if (allReady) {
            Row(Modifier.fillMaxWidth().padding(end = 12.dp, top = 8.dp), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { expandedWhenReady = false }) { Text("Hide") }
            }
        }
        if (a11yRequired) {
            ExpressiveActionRow(
                title = "Accessibility Service",
                subtitle = when {
                    a11yEnabled -> "Active"
                    a11yRequired -> "Required for AnkiDroid, AnkiWeb, and touch swipes"
                    else -> "Not needed for current preset"
                },
                leading = {
                    Icon(
                        imageVector = if (a11yEnabled) Icons.Default.CheckCircle else Icons.Default.Warning,
                        contentDescription = null,
                        tint = if (a11yEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary
                    )
                },
                trailing = {
                    FilledTonalButton(onClick = onOpenAccessibility) {
                        Text(if (a11yEnabled) "Open" else "Enable")
                    }
                }
            )
            HorizontalDivider(modifier = Modifier.padding(horizontal = 18.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        }
        ExpressiveActionRow(
            title = "Battery Optimization",
            subtitle = if (batteryExempt) "Unrestricted (keeps BLE alive in background)" else "Restricted — may stop controller in background",
            leading = {
                Icon(
                    imageVector = if (batteryExempt) Icons.Default.CheckCircle else Icons.Default.Warning,
                    contentDescription = null,
                    tint = if (batteryExempt) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary
                )
            },
            trailing = {
                FilledTonalButton(onClick = onOpenBatteryOpt) {
                    Text(if (batteryExempt) "Exempt" else "Allow")
                }
            }
        )
        HorizontalDivider(modifier = Modifier.padding(horizontal = 18.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        ExpressiveActionRow(
            title = "Bluetooth LE",
            subtitle = if (bleGranted) "Granted" else "Required to scan and connect controllers",
            leading = {
                Icon(
                    imageVector = if (bleGranted) Icons.Default.CheckCircle else Icons.Default.Warning,
                    contentDescription = null,
                    tint = if (bleGranted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary
                )
            },
            trailing = {
                FilledTonalButton(onClick = onRequestPermissions) {
                    Text(if (bleGranted) "Granted" else "Grant")
                }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DiagnosticsScreen(
    config: AppConfiguration,
    discovered: List<String>,
    onConfigChange: (AppConfiguration) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val logs by DiagnosticLogger.logs.collectAsStateWithLifecycle()
    var selectedCategory by remember { mutableStateOf<LogCategory?>(null) }
    val filteredLogs = remember(logs, selectedCategory) {
        if (selectedCategory == null) logs else logs.filter { it.category == selectedCategory }
    }
    val logPath = remember { DiagnosticLogger.logFilePath() }
    val keepAliveSilenceSec = remember(config.leftPodAutoReconnectSec) {
        PodKeepAlivePolicy.silenceThresholdMs(config.leftPodAutoReconnectSec) / 1000L
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Diagnostics & Hardware") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        Box(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 840.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "Click v2 (4-Arrow) Session Keep-Alive",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Text(
                            if (keepAliveSilenceSec > 0L) {
                                "ClickControl enables 0x00000004 indications. A 4-Arrow (0x0B) controller that the Zwift app has not unlocked in the last 24 hours stops about 60 seconds after connecting: ClickControl reconnects it every 45 seconds before that limit, and releases it once it stays silent for ${keepAliveSilenceSec}s. Unlock it in the Zwift app to avoid both."
                            } else {
                                "ClickControl enables 0x00000004 indications. Automatic reconnects of a 4-Arrow (0x0B) controller are off."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                        )
                    }
                }

                ExpressiveSection(
                    title = "Hardware Address Pinning (Optional)",
                    description = "Only needed if multiple Zwift controllers are nearby."
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            "Discovered: ${discovered.joinToString().ifBlank { "none yet" }}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall
                        )
                        if (discovered.isNotEmpty()) {
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                discovered.forEach { addr ->
                                    AssistChip(
                                        onClick = { onConfigChange(config.copy(pinnedRightPodMac = addr)) },
                                        label = { Text("Pin R $addr", fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                                    )
                                    if (config.podAssignment == PodAssignment.BOTH_CONTROLLERS) {
                                        AssistChip(
                                            onClick = { onConfigChange(config.copy(pinnedLeftPodMac = addr)) },
                                            label = { Text("Pin L $addr", fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                                        )
                                    }
                                }
                            }
                        }
                        OutlinedTextField(
                            value = config.pinnedLeftPodMac.orEmpty(),
                            onValueChange = { onConfigChange(config.copy(pinnedLeftPodMac = it.ifBlank { null })) },
                            label = { Text("Left / 4-Arrow controller MAC") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = config.pinnedRightPodMac.orEmpty(),
                            onValueChange = { onConfigChange(config.copy(pinnedRightPodMac = it.ifBlank { null })) },
                            label = { Text("Right controller MAC") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }

                ExpressiveSection(
                    title = "Diagnostic Log (${filteredLogs.size})",
                    description = logPath?.let { "Saved to $it" } ?: "Live Bluetooth packets, routing events, and Anki / MyWhoosh dispatches."
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    val text = DiagnosticLogger.formatForClipboard(selectedCategory)
                                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    clipboard?.setPrimaryClip(ClipData.newPlainText("ClickControl Diagnostic Log", text))
                                    Toast.makeText(context, "Copied ${filteredLogs.size} log lines", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text("Copy") }

                            FilledTonalButton(
                                onClick = {
                                    DiagnosticLogger.clear()
                                    Toast.makeText(context, "Cleared log", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text("Clear") }

                            FilledTonalButton(
                                onClick = {
                                    AnkiAccessibilityBridge.dumpInteractiveWindowsToLog(BridgeAccessibilityService.activeInstance)
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text("Windows") }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            FilterChip(
                                selected = selectedCategory == null,
                                onClick = { selectedCategory = null },
                                label = { Text("ALL", fontSize = 11.sp) }
                            )
                            LogCategory.entries.forEach { category ->
                                FilterChip(
                                    selected = selectedCategory == category,
                                    onClick = { selectedCategory = if (selectedCategory == category) null else category },
                                    label = { Text(category.name, fontSize = 11.sp) }
                                )
                            }
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(300.dp)
                                .background(
                                    MaterialTheme.colorScheme.surfaceContainerLowest,
                                    shape = MaterialTheme.shapes.medium
                                )
                                .padding(12.dp)
                                .verticalScroll(rememberScrollState())
                        ) {
                            if (filteredLogs.isEmpty()) {
                                Text(
                                    text = "No log entries yet. Start the bridge to see live events.",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp
                                )
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    filteredLogs.takeLast(150).reversed().forEach { entry ->
                                        val color = when (entry.level) {
                                            LogLevel.ERROR -> MaterialTheme.colorScheme.error
                                            LogLevel.WARN -> MaterialTheme.colorScheme.tertiary
                                            LogLevel.INFO -> MaterialTheme.colorScheme.onSurface
                                        }
                                        Text(
                                            text = "[${entry.formattedTime}] [${entry.category.name}] ${entry.message}",
                                            color = color,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
