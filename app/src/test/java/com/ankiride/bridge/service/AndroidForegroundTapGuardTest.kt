package com.ankiride.bridge.service

import com.ankiride.bridge.core.InputConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidForegroundTapGuardTest {

    @Test
    fun legacyNullOrBlankTargetPackageAllowsAnyForegroundApp() {
        val legacy = InputConfig(left = 0.2f, top = 0.2f, width = 0.5f, height = 0.5f)
        assertTrue(AndroidGenericInputDispatcher.shouldAllowTouchAction(legacy, null))
        assertTrue(AndroidGenericInputDispatcher.shouldAllowTouchAction(legacy, "com.android.chrome"))
    }

    @Test
    fun targetedTapAllowsMatchingPackageAndSkipsMismatch() {
        val guarded = InputConfig(
            left = 0.2f, top = 0.2f, width = 0.5f, height = 0.5f,
            targetPackage = "com.ichi2.anki"
        )
        assertTrue(AndroidGenericInputDispatcher.shouldAllowTouchAction(guarded, "com.ichi2.anki"))
        assertFalse(AndroidGenericInputDispatcher.shouldAllowTouchAction(guarded, "com.android.chrome"))
        assertFalse(AndroidGenericInputDispatcher.shouldAllowTouchAction(guarded, null))
    }
}
