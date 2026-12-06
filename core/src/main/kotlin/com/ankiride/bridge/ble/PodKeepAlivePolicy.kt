package com.ankiride.bridge.ble

/**
 * Session handling for the Zwift Click v2 4-Arrow (left, device id 0x0B) pod.
 *
 * Unless the Zwift app unlocked the pod in the last ~24 hours, its firmware stops it from reporting
 * buttons about 60 seconds after connecting, and it then stays mute on every reconnect until it is
 * switched off and on or unlocked again. An unlocked pod is therefore left alone, a pod that asked
 * for the unlock gets its link re-established just before that limit, and a silent one is released
 * so that it can switch off.
 */
object PodKeepAlivePolicy {
    private val FOUR_ARROW_POD_TYPE: Byte = 0x0B

    /** What the app should tell the user about the connected 4-Arrow pod. */
    enum class Notice { NOT_RESPONDING, ZWIFT_UNLOCK_MISSING }

    enum class SessionPhase {
        /** Too early after the handshake to tell. */
        STARTING,
        /** Nothing but the boot burst so far, which is all a locked pod ever sends. */
        SUSPECTED_LOCKED,
        /** Fine for now. */
        ALIVE,
        /** Alive, but it asked for Zwift's unlock and the 60s limit is near. */
        REFRESH_BEFORE_LIMIT,
        /** Nothing at all for a long time, whichever state it was in before. */
        SILENT,
    }

    /** The pod reports its status about every 50s, so silence has to span two of those periods. */
    const val SILENCE_FACTOR = 2L
    /** Its four boot packets arrive about 0.6s after 'RideOn'; anything later is real traffic. */
    const val BOOT_BURST_MS = 2_000L
    /** By then a pod that still works has sent its status (+2.8s) and Zwift's unlock request (+5s). */
    const val SUSPECT_AFTER_MS = 10_000L
    /**
     * Re-establish the link before the pod's own ~60s limit cuts it off. The limit most likely runs
     * from the physical connection, ~3s before the handshake, so leave a wide margin.
     */
    const val REFRESH_AT_MS = 45_000L
    /** Do not cut a held button short; the limit is still several seconds away. */
    const val RELEASE_WAIT_MS = 4_000L
    /** Let the stack finish a disconnect before the pod is connected again. */
    const val RECONNECT_SETTLE_MS = 1_000L
    const val DISCONNECT_CALLBACK_TIMEOUT_MS = 5_000L
    /** Advertisements this far apart mean the pod switched off or was connected elsewhere. */
    const val AWAY_MS = 10_000L
    /** A released pod switches off about a minute later; after this, try again even if it never did. */
    const val LOCKED_RELEASE_HOLD_MS = 300_000L

    // Right Click v2 (0x0A) volatile 0x18 idle-reboot policy.
    // Adapted from `idle_recovery_due` / `recover_before_sleep` in
    // benoitzelsmann/swift-click@e517a2dc28b7a6a2ba568389f2964a8e3ccee5a9 (GPL-3.0).
    // Enabled by default at 45 s after Ubuntu HIL confirmed 64-66 s deep sleep when disabled.
    const val RIGHT_POD_IDLE_REBOOT_DEFAULT_SEC = 45
    const val RIGHT_POD_IDLE_REBOOT_RECOMMENDED_SEC = 45
    const val RIGHT_POD_IDLE_REBOOT_SETTLE_MS = 300L
    val VOLATILE_IDLE_REBOOT_COMMAND = byteArrayOf(0x18)

    fun manages(podType: Byte?): Boolean = podType == FOUR_ARROW_POD_TYPE

    /**
     * Strictly Click v2 right (0x0A); never Click v1 (0x09) or other pod types.
     */
    fun isRightPodIdleRebootEligible(podType: Byte?): Boolean = podType == ZwiftPods.CLICK_V2_RIGHT

    /**
     * Returns true only when [podType] is eligible (Click v2 right, 0x0A), [idleRebootSec] > 0,
     * no button is currently held, no hold action is active, and at least [idleRebootSec] seconds
     * have elapsed since the last button event (or handshake).
     */
    fun isRightPodIdleRebootDue(
        podType: Byte?,
        idleRebootSec: Int,
        nowMonotonicMs: Long,
        lastButtonAtMonotonicMs: Long,
        anyButtonHeld: Boolean,
        activeHoldAction: Boolean
    ): Boolean {
        if (!isRightPodIdleRebootEligible(podType)) return false
        if (idleRebootSec <= 0) return false
        if (anyButtonHeld || activeHoldAction) return false
        return (nowMonotonicMs - lastButtonAtMonotonicMs) >= idleRebootSec * 1000L
    }

    /** Silence that counts as a stalled session; 0 disables the check. */
    fun silenceThresholdMs(baseIntervalSec: Int): Long =
        if (baseIntervalSec <= 0) 0L else baseIntervalSec * 1000L * SILENCE_FACTOR

    fun isSilent(thresholdMs: Long, silentMs: Long): Boolean = thresholdMs > 0L && silentMs >= thresholdMs

    /**
     * [ageMs] and [silentMs] are measured from the handshake and from the newest packet. A session
     * counts as alive once anything arrived after the boot burst or any button was pressed.
     */
    fun phase(
        ageMs: Long,
        trafficAfterBoot: Boolean,
        unlockRequestSeen: Boolean,
        silentMs: Long,
        silenceThresholdMs: Long
    ): SessionPhase = when {
        isSilent(silenceThresholdMs, silentMs) -> SessionPhase.SILENT
        ageMs < SUSPECT_AFTER_MS -> SessionPhase.STARTING
        !trafficAfterBoot -> SessionPhase.SUSPECTED_LOCKED
        unlockRequestSeen && ageMs >= REFRESH_AT_MS -> SessionPhase.REFRESH_BEFORE_LIMIT
        else -> SessionPhase.ALIVE
    }

    /** Notice for a connected pod; null once it has shown that it works and needs no unlock. */
    fun noticeFor(phase: SessionPhase, unlockRequestSeen: Boolean): Notice? = when {
        phase == SessionPhase.SUSPECTED_LOCKED -> Notice.NOT_RESPONDING
        phase == SessionPhase.ALIVE || phase == SessionPhase.REFRESH_BEFORE_LIMIT -> {
            if (unlockRequestSeen) Notice.ZWIFT_UNLOCK_MISSING else null
        }
        else -> null
    }
}
