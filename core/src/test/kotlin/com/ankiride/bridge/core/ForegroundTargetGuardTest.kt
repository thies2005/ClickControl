package com.ankiride.bridge.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundTargetGuardTest {

    @Test
    fun legacyNullOrBlankTargetAlwaysAllows() {
        assertTrue(ForegroundTargetGuard.matchesWindowTarget(null, null, null))
        assertTrue(ForegroundTargetGuard.matchesWindowTarget("   ", "Other App", "other"))
        assertTrue(ForegroundTargetGuard.matchesPackageTarget(null, null))
        assertTrue(ForegroundTargetGuard.matchesPackageTarget(" ", "com.example.other"))
    }

    @Test
    fun windowTargetMatchesTitleOrProcessCaseInsensitively() {
        assertTrue(ForegroundTargetGuard.matchesWindowTarget("anki", "Anki - Main Window", "python3"))
        assertTrue(ForegroundTargetGuard.matchesWindowTarget("MyWhoosh", "Unreal Engine", "MyWhoosh.exe"))
        assertFalse(ForegroundTargetGuard.matchesWindowTarget("MyWhoosh", "Firefox", "firefox"))
        assertFalse(ForegroundTargetGuard.matchesWindowTarget("Anki", null, null))
    }

    @Test
    fun packageTargetMatchesExactPackageCaseInsensitively() {
        assertTrue(ForegroundTargetGuard.matchesPackageTarget("com.ichi2.anki", "com.ichi2.anki"))
        assertTrue(ForegroundTargetGuard.matchesPackageTarget("com.ichi2.anki", "COM.ICHI2.ANKI"))
        assertFalse(ForegroundTargetGuard.matchesPackageTarget("com.ichi2.anki", "com.android.chrome"))
        assertFalse(ForegroundTargetGuard.matchesPackageTarget("com.ichi2.anki", null))
    }

    @Test
    fun presetStoreRoundTripsTargetWindowAndTargetPackageWithDefaultsNull() {
        val key = PresetBindingKey(ClickButton.A, PressType.SINGLE_CLICK)
        val cfg = InputConfig(
            left = 0.1f, top = 0.2f, width = 0.3f, height = 0.4f,
            targetWindow = "Anki; Deck",
            targetPackage = "com.ichi2.anki"
        )
        val preset = MappingPreset(
            id = "guard-1",
            name = "Guarded",
            ankiTarget = AnkiTarget.ANKICONNECT,
            bindings = mapOf(key to MappedTargetAction.SCREEN_CLICK),
            inputConfigs = mapOf(key to cfg)
        )
        val serialized = PresetStore.serialize(listOf(preset), "guard-1")
        val loaded = PresetStore.deserialize(serialized)!!.first.single().inputConfigs[key]!!
        assertEquals("Anki; Deck", loaded.targetWindow)
        assertEquals("com.ichi2.anki", loaded.targetPackage)

        // Default InputConfig keeps both null
        val defaultCfg = InputConfig(left = 0.1f, top = 0.1f, width = 0.5f, height = 0.5f)
        assertNull(defaultCfg.targetWindow)
        assertNull(defaultCfg.targetPackage)
    }
}
