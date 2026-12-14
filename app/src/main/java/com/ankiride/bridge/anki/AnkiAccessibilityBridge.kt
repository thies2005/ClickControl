package com.ankiride.bridge.anki

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.ankiride.bridge.service.externalApplicationWindow
import com.ankiride.bridge.core.AnkiAction
import com.ankiride.bridge.core.DiagnosticLogger
import com.ankiride.bridge.core.LogCategory

class AnkiAccessibilityBridge {

    companion object {
        const val ANKI_PACKAGE = "com.ichi2.anki"
        const val FLIP_TO_GRADE_GUARD_MS = 350L

        val ALLOWED_ANKI_PACKAGES: Set<String> = setOf(
            "com.ichi2.anki",
            "com.ichi2.anki.A",
            "com.ichi2.anki.B",
            "com.ichi2.anki.debug"
        )

        val SHOW_ANSWER_IDS = listOf(
            "com.ichi2.anki:id/show_answer",
            "com.ichi2.anki:id/flashcard_layout_flip",
            "com.ichi2.anki:id/flip_card"
        )
        val EASE_1_IDS = listOf("com.ichi2.anki:id/again_button", "com.ichi2.anki:id/flashcard_layout_ease1")
        val EASE_2_IDS = listOf("com.ichi2.anki:id/hard_button", "com.ichi2.anki:id/flashcard_layout_ease2")
        val EASE_3_IDS = listOf("com.ichi2.anki:id/good_button", "com.ichi2.anki:id/flashcard_layout_ease3")
        val EASE_4_IDS = listOf("com.ichi2.anki:id/easy_button", "com.ichi2.anki:id/flashcard_layout_ease4")
        val UNDO_IDS = listOf("com.ichi2.anki:id/action_undo")
        val BURY_IDS = listOf("com.ichi2.anki:id/action_bury", "com.ichi2.anki:id/action_bury_card")

        val SHOW_ANSWER_TEXTS = listOf("Show answer", "Show Answer", "Antwort anzeigen")
        val EASE_1_TEXTS = listOf("Again", "Nochmal")
        val EASE_2_TEXTS = listOf("Hard", "Schwer", "Again", "Nochmal")
        val EASE_3_TEXTS = listOf("Good", "Gut")
        val EASE_4_TEXTS = listOf("Easy", "Einfach", "Good", "Gut")
        val UNDO_TEXTS = listOf("Undo", "Rückgängig")
        val BURY_TEXTS = listOf("Bury card", "Bury", "Karte zurückstellen", "Zurückstellen")

        private val REVIEWER_MARKER_IDS = listOf(
            "flashcard_frame",
            "flashcard_layout",
            "answer_options_layout",
            "bottom_area_layout",
            "flashcard_border",
            "webview_container",
            "show_answer",
            "flashcard_layout_flip",
            "flip_card",
            "again_button",
            "flashcard_layout_ease1",
            "good_button",
            "flashcard_layout_ease3"
        )

        private val NON_REVIEWER_MARKER_IDS = listOf(
            "deck_picker_view",
            "files",
            "fab_main",
            "settings_container",
            "recycler_view"
        )

        internal fun isAnkiPackage(pkg: String?): Boolean =
            pkg != null && pkg in ALLOWED_ANKI_PACKAGES

        internal fun isReviewerWindow(root: AccessibilityNodeInfo?): Boolean {
            if (root == null) return false
            val pkg = root.packageName?.toString() ?: return false
            if (!isAnkiPackage(pkg)) return false
            for (idSuffix in NON_REVIEWER_MARKER_IDS) {
                val nonReviewerNodes = root.findAccessibilityNodeInfosByViewId("$pkg:id/$idSuffix")
                if (!nonReviewerNodes.isNullOrEmpty() && nonReviewerNodes.any { it.isVisibleToUser }) {
                    return false
                }
            }
            for (idSuffix in REVIEWER_MARKER_IDS) {
                val reviewerNodes = root.findAccessibilityNodeInfosByViewId("$pkg:id/$idSuffix")
                if (!reviewerNodes.isNullOrEmpty() && reviewerNodes.any { it.isVisibleToUser }) {
                    return true
                }
            }
            return false
        }

        fun dumpInteractiveWindowsToLog(service: AccessibilityService?) {
            if (service == null) {
                DiagnosticLogger.warn(LogCategory.ANKI, "Inspect Windows: BridgeAccessibilityService is NOT connected")
                return
            }
            val windows = service.windows
            if (windows.isNullOrEmpty()) {
                DiagnosticLogger.warn(LogCategory.ANKI, "Inspect Windows: service.windows is empty")
                return
            }
            DiagnosticLogger.info(LogCategory.ANKI, "=== Interactive Windows Dump (${windows.size} windows) ===")
            for ((idx, win) in windows.withIndex()) {
                val bounds = Rect()
                win.getBoundsInScreen(bounds)
                val pkg = win.root?.packageName?.toString() ?: "null"
                DiagnosticLogger.info(LogCategory.ANKI, "Window[$idx]: pkg=$pkg, bounds=$bounds, active=${win.isActive}, focused=${win.isFocused}")
            }
        }
    }

    @Volatile
    var lastFlipTimestampMs: Long = 0L

    fun performAnkiAction(service: AccessibilityService, action: AnkiAction, nowMs: Long = System.currentTimeMillis()): Boolean {
        val target = service.externalApplicationWindow(::isAnkiPackage)
        if (target == null) {
            DiagnosticLogger.warn(LogCategory.ANKI, "Cannot dispatch $action: no safe AnkiDroid window is visible")
            return false
        }

        if (findAndClickButton(target.root, action, nowMs, target.bounds.toRect())) return true

        if (action != AnkiAction.UNDO && action != AnkiAction.BURY) {
            if ((nowMs - lastFlipTimestampMs) < FLIP_TO_GRADE_GUARD_MS) {
                DiagnosticLogger.warn(LogCategory.ANKI, "Bounce Guard (350ms) blocked fallback tap for $action")
                return false
            }
            if (!isReviewerWindow(target.root)) {
                DiagnosticLogger.warn(LogCategory.ANKI, "Skipping fallback tap for $action: active AnkiDroid window is not Reviewer")
                return false
            }
            if (service.externalApplicationWindow(::isAnkiPackage)?.let { it.id == target.id && it.bounds == target.bounds } == true) {
                val dispatched = dispatchBottomBarColumnTap(service, target.bounds.toRect(), action)
                if (dispatched) {
                    lastFlipTimestampMs = nowMs
                }
                return dispatched
            }
        }
        DiagnosticLogger.warn(LogCategory.ANKI, "Action $action could not find matching AnkiDroid button")
        return false
    }

    fun findAndClickButton(
        root: AccessibilityNodeInfo?,
        action: AnkiAction,
        nowMs: Long = System.currentTimeMillis(),
        windowBounds: Rect? = null
    ): Boolean {
        if (root == null || !isAnkiPackage(root.packageName?.toString())) return false
        if (root.isPassword) return false

        return when (action) {
            AnkiAction.FLIP_CARD -> {
                val flipped = clickByIdsOrText(root, SHOW_ANSWER_IDS, SHOW_ANSWER_TEXTS, action, windowBounds)
                if (flipped) lastFlipTimestampMs = nowMs
                flipped
            }
            AnkiAction.FLIP_OR_AGAIN -> clickShowAnswerOrEase(root, EASE_1_IDS, EASE_1_TEXTS, action, nowMs, windowBounds)
            AnkiAction.FLIP_OR_HARD -> clickShowAnswerOrEase(root, EASE_2_IDS, EASE_2_TEXTS, action, nowMs, windowBounds)
            AnkiAction.FLIP_OR_GOOD -> clickShowAnswerOrEase(root, EASE_3_IDS, EASE_3_TEXTS, action, nowMs, windowBounds)
            AnkiAction.FLIP_OR_EASY -> clickShowAnswerOrEase(root, EASE_4_IDS, EASE_4_TEXTS, action, nowMs, windowBounds)
            AnkiAction.UNDO -> clickByIdsOrText(root, UNDO_IDS, UNDO_TEXTS, action, windowBounds)
            AnkiAction.BURY -> clickByIdsOrText(root, BURY_IDS, BURY_TEXTS, action, windowBounds)
        }
    }

    private fun clickShowAnswerOrEase(
        root: AccessibilityNodeInfo,
        easeIds: List<String>,
        easeTexts: List<String>,
        action: AnkiAction,
        nowMs: Long,
        windowBounds: Rect?
    ): Boolean {
        if (clickByIdsOrText(root, SHOW_ANSWER_IDS, SHOW_ANSWER_TEXTS, AnkiAction.FLIP_CARD, windowBounds)) {
            lastFlipTimestampMs = nowMs
            DiagnosticLogger.info(LogCategory.ANKI, "Flipped card via Show Answer (armed 350ms bounce guard)")
            return true
        }
        if ((nowMs - lastFlipTimestampMs) < FLIP_TO_GRADE_GUARD_MS) {
            DiagnosticLogger.warn(LogCategory.ANKI, "Bounce Guard (350ms) blocked accidental double-press for $action")
            return false
        }
        return clickByIdsOrText(root, easeIds, easeTexts, action, windowBounds)
    }

    private fun clickByIdsOrText(
        root: AccessibilityNodeInfo,
        viewIds: List<String>,
        fallbackTexts: List<String>,
        action: AnkiAction,
        windowBounds: Rect?
    ): Boolean {
        for (id in viewIds) {
            val nodes = root.findAccessibilityNodeInfosByViewId(id) ?: continue
            for (node in nodes) {
                if (!node.isPassword && node.isVisibleToUser && clickNodeOrParent(node, root.windowId, windowBounds)) {
                    DiagnosticLogger.info(LogCategory.ANKI, "Layer 1 (ViewId '$id') clicked for $action")
                    return true
                }
            }
        }
        for (text in fallbackTexts) {
            val nodes = root.findAccessibilityNodeInfosByText(text) ?: continue
            for (node in nodes) {
                if (!node.isPassword && node.isVisibleToUser && clickNodeOrParent(node, root.windowId, windowBounds)) {
                    DiagnosticLogger.info(LogCategory.ANKI, "Layer 2 (Text '$text') clicked for $action")
                    return true
                }
            }
        }
        return false
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo, windowId: Int, windowBounds: Rect?): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 5) {
            if (current.isPassword || current.windowId != windowId ||
                !isAnkiPackage(current.packageName?.toString())) return false
            if (windowBounds != null) {
                val bounds = Rect()
                current.getBoundsInScreen(bounds)
                if (bounds.isEmpty || !windowBounds.contains(bounds)) return false
            }
            if (current.isClickable && current.isEnabled) {
                return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            current = current.parent
            depth++
        }
        return false
    }

    private fun dispatchBottomBarColumnTap(
        service: AccessibilityService,
        windowBounds: Rect,
        action: AnkiAction
    ): Boolean {
        if (windowBounds.width() <= 0 || windowBounds.height() <= 0) return false
        val colNormX = when (action) {
            AnkiAction.FLIP_OR_AGAIN -> 0.125f
            AnkiAction.FLIP_OR_HARD -> 0.375f
            AnkiAction.FLIP_OR_GOOD, AnkiAction.FLIP_CARD -> 0.625f
            AnkiAction.FLIP_OR_EASY -> 0.875f
            AnkiAction.UNDO, AnkiAction.BURY -> return false
        }
        val tapX = windowBounds.left + (windowBounds.width() * colNormX)
        val tapY = windowBounds.top + (windowBounds.height() * 0.93f)

        val path = Path().apply { moveTo(tapX, tapY) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 15L)
        return service.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }
}
