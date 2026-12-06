package com.ankiride.bridge.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PodKeepAlivePolicyTest {

    @Test
    fun leftClickV2UnlockRequestTriggersRefreshEvenWithoutButtonTraffic() {
        assertEquals(
            PodKeepAlivePolicy.SessionPhase.REFRESH_BEFORE_LIMIT,
            PodKeepAlivePolicy.phase(
                ageMs = PodKeepAlivePolicy.REFRESH_AT_MS,
                trafficAfterBoot = false,
                unlockRequestSeen = true,
                silentMs = PodKeepAlivePolicy.REFRESH_AT_MS,
                silenceThresholdMs = PodKeepAlivePolicy.silenceThresholdMs(55)
            )
        )
    }

    @Test
    fun rightClickV2TriggersAfter55sIdleWhenNotHeld() {
        assertEquals(55, PodKeepAlivePolicy.RIGHT_POD_IDLE_REBOOT_DEFAULT_SEC)
        assertEquals(55, PodKeepAlivePolicy.RIGHT_POD_IDLE_REBOOT_RECOMMENDED_SEC)
        assertEquals(300L, PodKeepAlivePolicy.RIGHT_POD_IDLE_REBOOT_SETTLE_MS)
        assertArrayEquals(byteArrayOf(0x18), PodKeepAlivePolicy.VOLATILE_IDLE_REBOOT_COMMAND)

        assertTrue(PodKeepAlivePolicy.isRightPodIdleRebootEligible(ZwiftPods.CLICK_V2_RIGHT))

        assertFalse(
            PodKeepAlivePolicy.isRightPodIdleRebootDue(
                podType = ZwiftPods.CLICK_V2_RIGHT,
                idleRebootSec = 55,
                nowMonotonicMs = 154_999L,
                lastButtonAtMonotonicMs = 100_000L,
                anyButtonHeld = false,
                activeHoldAction = false
            )
        )
        assertTrue(
            PodKeepAlivePolicy.isRightPodIdleRebootDue(
                podType = ZwiftPods.CLICK_V2_RIGHT,
                idleRebootSec = 55,
                nowMonotonicMs = 155_000L,
                lastButtonAtMonotonicMs = 100_000L,
                anyButtonHeld = false,
                activeHoldAction = false
            )
        )
    }

    @Test
    fun zeroDisablesRightPodIdleReboot() {
        assertFalse(
            PodKeepAlivePolicy.isRightPodIdleRebootDue(
                podType = ZwiftPods.CLICK_V2_RIGHT,
                idleRebootSec = 0,
                nowMonotonicMs = 1_000_000L,
                lastButtonAtMonotonicMs = 0L,
                anyButtonHeld = false,
                activeHoldAction = false
            )
        )
        assertFalse(
            PodKeepAlivePolicy.isRightPodIdleRebootDue(
                podType = ZwiftPods.CLICK_V2_RIGHT,
                idleRebootSec = -10,
                nowMonotonicMs = 1_000_000L,
                lastButtonAtMonotonicMs = 0L,
                anyButtonHeld = false,
                activeHoldAction = false
            )
        )
    }

    @Test
    fun buttonPressResetsIdleClock() {
        // Initially due at t=155_000 with lastButtonAt=100_000
        assertTrue(
            PodKeepAlivePolicy.isRightPodIdleRebootDue(
                podType = ZwiftPods.CLICK_V2_RIGHT,
                idleRebootSec = 55,
                nowMonotonicMs = 155_000L,
                lastButtonAtMonotonicMs = 100_000L,
                anyButtonHeld = false,
                activeHoldAction = false
            )
        )
        // New button press at t=140_000 resets the clock -> no longer due at t=155_000
        assertFalse(
            PodKeepAlivePolicy.isRightPodIdleRebootDue(
                podType = ZwiftPods.CLICK_V2_RIGHT,
                idleRebootSec = 55,
                nowMonotonicMs = 155_000L,
                lastButtonAtMonotonicMs = 140_000L,
                anyButtonHeld = false,
                activeHoldAction = false
            )
        )
        // Due again 55s after the new press
        assertTrue(
            PodKeepAlivePolicy.isRightPodIdleRebootDue(
                podType = ZwiftPods.CLICK_V2_RIGHT,
                idleRebootSec = 55,
                nowMonotonicMs = 195_000L,
                lastButtonAtMonotonicMs = 140_000L,
                anyButtonHeld = false,
                activeHoldAction = false
            )
        )
    }

    @Test
    fun heldButtonOrActiveHoldActionSuppressesReboot() {
        assertFalse(
            PodKeepAlivePolicy.isRightPodIdleRebootDue(
                podType = ZwiftPods.CLICK_V2_RIGHT,
                idleRebootSec = 55,
                nowMonotonicMs = 200_000L,
                lastButtonAtMonotonicMs = 100_000L,
                anyButtonHeld = true,
                activeHoldAction = false
            )
        )
        assertFalse(
            PodKeepAlivePolicy.isRightPodIdleRebootDue(
                podType = ZwiftPods.CLICK_V2_RIGHT,
                idleRebootSec = 55,
                nowMonotonicMs = 200_000L,
                lastButtonAtMonotonicMs = 100_000L,
                anyButtonHeld = false,
                activeHoldAction = true
            )
        )
        assertFalse(
            PodKeepAlivePolicy.isRightPodIdleRebootDue(
                podType = ZwiftPods.CLICK_V2_RIGHT,
                idleRebootSec = 55,
                nowMonotonicMs = 200_000L,
                lastButtonAtMonotonicMs = 100_000L,
                anyButtonHeld = true,
                activeHoldAction = true
            )
        )
    }

    @Test
    fun clickV1AndOtherPodTypesNeverTriggerReboot() {
        val ineligible = listOf<Byte?>(
            ZwiftPods.CLICK_V1,
            ZwiftPods.RIDE_RIGHT,
            ZwiftPods.RIDE_LEFT,
            ZwiftPods.CLICK_V2_LEFT,
            null
        )
        for (podType in ineligible) {
            assertFalse("Expected $podType to be ineligible", PodKeepAlivePolicy.isRightPodIdleRebootEligible(podType))
            assertFalse(
                "Expected $podType never to trigger 0x18",
                PodKeepAlivePolicy.isRightPodIdleRebootDue(
                    podType = podType,
                    idleRebootSec = 55,
                    nowMonotonicMs = 200_000L,
                    lastButtonAtMonotonicMs = 0L,
                    anyButtonHeld = false,
                    activeHoldAction = false
                )
            )
        }
    }
}
