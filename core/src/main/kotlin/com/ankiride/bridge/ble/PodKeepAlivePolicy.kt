package com.ankiride.bridge.ble

/**
 * Session keep-alive for the Zwift Click v2 4-Arrow (left, device id 0x0B) pod.
 *
 * Tearing a working 4-Arrow session down on a timer leaves the pod accepting the next
 * 'RideOn' handshake but never reporting buttons again. A healthy session is therefore
 * never interrupted: it is only re-established once the pod has gone silent, and a pod
 * that just disconnected gets time to finish its own link teardown before reconnecting.
 */
object PodKeepAlivePolicy {
    private val FOUR_ARROW_POD_TYPE: Byte = 0x0B

    /** The pod reports its status roughly every 50s, so silence must span two base intervals. */
    const val SILENCE_FACTOR = 2L
    const val RECONNECT_SETTLE_MS = 3_000L
    const val DISCONNECT_CALLBACK_TIMEOUT_MS = 5_000L

    fun manages(podType: Byte?): Boolean = podType == FOUR_ARROW_POD_TYPE

    /** Silence that counts as a stalled session; 0 disables the check. */
    fun silenceThresholdMs(baseIntervalSec: Int): Long =
        if (baseIntervalSec <= 0) 0L else baseIntervalSec * 1000L * SILENCE_FACTOR

    fun isSilent(thresholdMs: Long, lastPacketAtMs: Long, nowMs: Long): Boolean =
        thresholdMs > 0L && lastPacketAtMs > 0L && nowMs - lastPacketAtMs >= thresholdMs
}
