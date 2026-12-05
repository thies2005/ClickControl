package com.ankiride.bridge.ble

/**
 * Canonical table of Zwift controller ids: the first byte of the manufacturer data that follows
 * Zwift's Bluetooth company id 0x094A. Android (Kotlin) and desktop (Python worker) both select
 * pods from this one table, so the two platforms cannot drift apart.
 */
object ZwiftPods {
    const val MANUFACTURER_ID = 0x094A

    /** Zwift Ride, right rocker. */
    const val RIDE_RIGHT: Byte = 0x07
    /** Zwift Ride, left rocker. */
    const val RIDE_LEFT: Byte = 0x08
    /** Zwift Click v1: reports 0x37 key-pad messages, see [ZwiftPacketParser.parseClickV1Shift]. */
    const val CLICK_V1: Byte = 0x09
    /** Zwift Click v2 right controller (A/B/Y/Z and the rocker). */
    const val CLICK_V2_RIGHT: Byte = 0x0A
    /** Zwift Click v2 left "4-Arrow" controller, see [PodKeepAlivePolicy]. */
    const val CLICK_V2_LEFT: Byte = 0x0B

    /** Pods that take the right side in two-controller and right-only modes. */
    val RIGHT_POD_TYPES: Set<Byte> = setOf(RIDE_RIGHT, CLICK_V2_RIGHT)
    /** Pods that take the left side in two-controller mode. */
    val LEFT_POD_TYPES: Set<Byte> = setOf(RIDE_LEFT, CLICK_V2_LEFT)

    // Zwift Play controllers (0x02 right, 0x03 left) are disabled on BOTH platforms: their touch
    // pads do not report the Click button protocol. Neither Android nor the desktop worker selects
    // one in right-only or two-controller mode, which is where the desktop worker used to accept
    // them on its own. "Any single controller (auto-connect)" still takes whatever Zwift controller
    // answers first, a Play controller included, and a pin names a side whatever the advertised
    // id is.

    fun isRightPodType(podType: Byte?): Boolean = podType != null && podType in RIGHT_POD_TYPES

    fun isLeftPodType(podType: Byte?): Boolean = podType != null && podType in LEFT_POD_TYPES

    /** Short label for the diagnostic log. */
    fun label(podType: Byte?): String = when (podType) {
        RIDE_RIGHT -> "RightPod(0x07)"
        RIDE_LEFT -> "LeftPod(0x08)"
        CLICK_V1 -> "Click(0x09)"
        CLICK_V2_RIGHT -> "ClickV2Right(0x0A)"
        CLICK_V2_LEFT -> "Click4Way(0x0B)"
        null -> "ZwiftPod"
        else -> "Pod(0x%02X)".format(podType)
    }
}
