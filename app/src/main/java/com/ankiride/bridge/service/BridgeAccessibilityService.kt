package com.ankiride.bridge.service

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import com.ankiride.bridge.core.ButtonMappingStore
import com.ankiride.bridge.core.DiagnosticLogger
import com.ankiride.bridge.core.LogCategory
import com.ankiride.bridge.ui.FloatingHudPill
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class BridgeAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "BridgeA11yService"
        var activeInstance: BridgeAccessibilityService? = null
            private set

        private val _isConnectedFlow = MutableStateFlow(false)
        val isConnectedFlow: StateFlow<Boolean> = _isConnectedFlow.asStateFlow()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(TAG, "BridgeAccessibilityService connected")
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            serviceInfo = serviceInfo.apply { flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR }
        }
        activeInstance = this
        _isConnectedFlow.value = true
        val cfg = ButtonMappingStore.loadFullConfiguration(this)
        val activePreset = com.ankiride.bridge.core.PresetStore.active(cfg)
        FloatingHudPill.syncVisibility(
            service = this,
            enabled = cfg.floatingHudPillEnabled,
            bleState = BridgeForegroundService.connectionStateFlow.value,
            presetName = activePreset?.name ?: "Default",
            ankiTarget = activePreset?.ankiTarget ?: com.ankiride.bridge.core.AnkiTarget.ANKIDROID
        )
        DiagnosticLogger.info(LogCategory.PERMS, "BridgeAccessibilityService connected and active")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Window events handled directly on demand via service.windows inspection
    }

    override fun onInterrupt() {
        Log.w(TAG, "BridgeAccessibilityService interrupted")
        DiagnosticLogger.warn(LogCategory.PERMS, "BridgeAccessibilityService interrupted")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Security Gate SG-2 check: reject all external onStartCommand triggers
        Log.w(TAG, "Rejected external onStartCommand trigger")
        DiagnosticLogger.warn(LogCategory.PERMS, "Rejected external onStartCommand trigger")
        return START_NOT_STICKY
    }

    override fun onUnbind(intent: Intent?): Boolean {
        com.ankiride.bridge.ui.FloatingHudPill.hide(this)
        com.ankiride.bridge.mywhoosh.MyShiftOverlayCalibrator.hide(this)
        if (activeInstance == this) {
            activeInstance = null
            _isConnectedFlow.value = false
            DiagnosticLogger.warn(LogCategory.PERMS, "BridgeAccessibilityService unbound")
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        com.ankiride.bridge.ui.FloatingHudPill.hide(this)
        com.ankiride.bridge.mywhoosh.MyShiftOverlayCalibrator.hide(this)
        if (activeInstance == this) {
            activeInstance = null
            _isConnectedFlow.value = false
        }
        super.onDestroy()
    }
}

internal data class ExternalWindow(
    val id: Int,
    val packageName: String?,
    val bounds: WindowBounds,
    val layer: Int,
    val focused: Boolean,
    val root: AccessibilityNodeInfo? = null,
    val isApplication: Boolean = true
)

internal data class WindowBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    constructor(rect: Rect) : this(rect.left, rect.top, rect.right, rect.bottom)

    fun width() = right - left
    fun height() = bottom - top
    val isEmpty get() = width() <= 0 || height() <= 0
    fun intersects(other: WindowBounds): Boolean =
        left < other.right && other.left < right && top < other.bottom && other.top < bottom

    fun toRect() = Rect(left, top, right, bottom)
}

internal fun isMyWhooshWindow(packageName: String?): Boolean =
    packageName?.startsWith("com.mywhoosh.") == true

/** Only use identifiable application windows that are not occluded by MyWhoosh or higher-layer windows/overlays. */
internal fun selectExternalWindow(
    windows: List<ExternalWindow>,
    accepts: (String) -> Boolean
): ExternalWindow? = windows.asSequence()
    .filter { window ->
        val pkg = window.packageName
        window.isApplication && pkg != null && !isMyWhooshWindow(pkg) && accepts(pkg) && !window.bounds.isEmpty &&
            windows.none { other ->
                other.id != window.id && !other.bounds.isEmpty &&
                    (isMyWhooshWindow(other.packageName) ||
                        (other.layer > window.layer && (!other.isApplication || other.packageName != window.packageName))) &&
                    other.bounds.intersects(window.bounds)
            }
    }
    .sortedWith(compareByDescending<ExternalWindow> { it.focused }.thenByDescending { it.layer })
    .firstOrNull()

internal fun AccessibilityService.applicationWindows(): List<ExternalWindow> =
    windows.orEmpty()
        .mapNotNull { window ->
            // System bars (edge-to-edge on Android 15+) and split-screen dividers are expected chrome, not occluding overlays.
            if (window.type == AccessibilityWindowInfo.TYPE_SYSTEM ||
                window.type == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER
            ) {
                return@mapNotNull null
            }
            val root = window.root
            val pkg = root?.packageName?.toString()
            // Ignore our own accessibility overlay (e.g., FloatingHudPill) even when root is null so it does not self-occlude.
            if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && (pkg == null || pkg == packageName)) {
                return@mapNotNull null
            }
            val bounds = WindowBounds(Rect().also(window::getBoundsInScreen))
            ExternalWindow(
                id = window.id,
                packageName = pkg,
                bounds = bounds,
                layer = window.layer,
                focused = window.isActive || window.isFocused,
                root = root,
                isApplication = window.type == AccessibilityWindowInfo.TYPE_APPLICATION
            )
        }

internal fun AccessibilityService.externalApplicationWindow(accepts: (String) -> Boolean): ExternalWindow? {
    val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
    if (keyguard?.isKeyguardLocked == true) return null
    val windows = applicationWindows()
    if (windows.any { it.isApplication }) return selectExternalWindow(windows, accepts)
    val root = rootInActiveWindow ?: return null
    val pkg = root.packageName?.toString() ?: return null
    if (isMyWhooshWindow(pkg) || !accepts(pkg)) return null
    val bounds = WindowBounds(Rect().also(root::getBoundsInScreen))
    return ExternalWindow(root.windowId, pkg, bounds, 0, true, root).takeUnless { bounds.isEmpty }
}
