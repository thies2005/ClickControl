package com.ankiride.bridge.core

/**
 * Shared foreground-target matching rules for optional blind-click/tap guards.
 *
 * Concept adapted from `Window` / `NativeWindows` in benoitzelsmann/swift-click at
 * e517a2dc28b7a6a2ba568389f2964a8e3ccee5a9 (GPL-3.0).
 */
object ForegroundTargetGuard {
    /**
     * Returns true when [targetWindow] is null/blank (legacy unrestricted behavior) or matches
     * either [foregroundTitle] or [foregroundProcess] as a case-insensitive substring.
     */
    fun matchesWindowTarget(
        targetWindow: String?,
        foregroundTitle: String?,
        foregroundProcess: String?
    ): Boolean {
        val needle = targetWindow?.trim()
        if (needle.isNullOrEmpty()) return true
        if (foregroundTitle?.contains(needle, ignoreCase = true) == true) return true
        if (foregroundProcess?.contains(needle, ignoreCase = true) == true) return true
        return false
    }

    /**
     * Returns true when [targetPackage] is null/blank (legacy unrestricted behavior) or matches
     * [activePackage] (case-insensitive exact match).
     */
    fun matchesPackageTarget(
        targetPackage: String?,
        activePackage: String?
    ): Boolean {
        val needle = targetPackage?.trim()
        if (needle.isNullOrEmpty()) return true
        return activePackage?.trim()?.equals(needle, ignoreCase = true) == true
    }
}
