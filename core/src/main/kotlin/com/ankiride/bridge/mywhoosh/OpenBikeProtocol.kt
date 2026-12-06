package com.ankiride.bridge.mywhoosh

import com.ankiride.bridge.core.MyWhooshAction
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Shared OpenBikeControl binary protocol definitions and LAN discovery helpers.
 *
 * The inbound framing rules (the 1-byte 0x00 keepalive, the length-prefixed 0x04 application
 * information, the 3-byte 0x03 haptic echo, and ignoring unknown type bytes) and the `02 ff 01`
 * status packet follow `Shifter.client` and `Shifter.heartbeat` in benoitzelsmann/swift-click at
 * e517a2dc28b7a6a2ba568389f2964a8e3ccee5a9 (GPL-3.0).
 */
object OpenBikeProtocol {
    const val DEFAULT_PORT = 21587

    /** Sockets a LAN peer may hold open at once. MyWhoosh itself is never evicted for a newcomer. */
    const val MAX_CLIENTS = 8
    /** A new client must name itself (0x04) this soon after connecting; keepalives alone do not count. */
    const val IDENTIFY_TIMEOUT_MS = 10_000L
    /** Time a whole frame may take to arrive after its first byte, however it is fragmented. */
    const val FRAME_TIMEOUT_MS = 5_000L
    /** The status packet is repeated to every connected client this often. */
    const val HEARTBEAT_INTERVAL_MS = 30_000L
    /** A command that waited longer than this, behind its own button or for a reconnection, is dropped. */
    const val COMMAND_MAX_AGE_MS = 5_000L
    /** A client that has not taken this much of what is written to it is treated as gone. */
    const val WRITE_TIMEOUT_MS = 2_000L
    /** Read poll of a client that has named itself and may stay silent; a timeout is not a disconnect. */
    const val CLIENT_SO_TIMEOUT_MS = 60_000
    /** Longest application id or version the 0x04 frame may declare. */
    const val MAX_APP_TEXT_LENGTH = 32
    /** The only application information layout this server understands. */
    const val APP_INFO_VERSION = 1
    const val MYWHOOSH_APP_ID = "mywhoosh"
    /** TXT `version` value BikeControl publishes: one binary byte, not the ASCII '1'. */
    const val MDNS_VERSION: Byte = 0x01
    /**
     * The same byte for mDNS APIs that only take text (Android's NSD): U+0001 encodes to the single
     * byte 0x01 in UTF-8, which is what ends up in the TXT record.
     */
    const val MDNS_VERSION_TEXT = "\u0001"

    const val SERVICE_TYPE = "_openbikecontrol._tcp."
    const val SERVICE_NAME_DESKTOP = "ClickControl-Ubuntu"
    const val SERVICE_NAME_DESKTOP_OTHER = "ClickControl-Desktop"
    const val SERVICE_NAME_ANDROID = "ClickControl-Android"
    const val OPENBIKE_BLE_SERVICE_UUID = "d273f680-d548-419d-b9d1-fa0472345229"
    const val MSG_BUTTON_STATE: Byte = 0x01
    const val MSG_DEVICE_STATUS: Byte = 0x02
    const val MSG_HAPTIC_FEEDBACK: Byte = 0x03
    const val MSG_APP_INFO: Byte = 0x04
    const val STATE_PRESSED: Byte = 0x01
    const val STATE_RELEASED: Byte = 0x00
    const val PRESS_HOLD_MS = 90L
    /** Safety ceiling for a continuous button hold (e.g. steering) so MyWhoosh never gets stuck. */
    const val MAX_HOLD_DURATION_MS = 30_000L
    /** Poll cadence while holding a button to detect disconnects, generation changes, or timeout. */
    const val HOLD_POLL_INTERVAL_MS = 20L

    fun desktopServiceName(osName: String = System.getProperty("os.name", "")): String =
        if (osName.lowercase().contains("linux")) SERVICE_NAME_DESKTOP else SERVICE_NAME_DESKTOP_OTHER

    /** `02 64 01`: the status packet older builds greeted clients with. The server sends [heartbeatPacket]. */
    fun deviceStatusPacket(): ByteArray = byteArrayOf(MSG_DEVICE_STATUS, 0x64, 0x01)

    /** `02 ff 01`: sent to every client as it connects and again every [HEARTBEAT_INTERVAL_MS]. */
    fun heartbeatPacket(): ByteArray = byteArrayOf(MSG_DEVICE_STATUS, 0xFF.toByte(), 0x01)

    fun buttonPacket(action: MyWhooshAction, pressed: Boolean): ByteArray =
        byteArrayOf(MSG_BUTTON_STATE, action.openBikeOpcode, if (pressed) STATE_PRESSED else STATE_RELEASED)

    /** A monotonic millisecond clock, unaffected by the wall clock being adjusted underneath us. */
    fun monotonicNowMs(): Long = System.nanoTime() / 1_000_000L

    /** Decodes UTF-8 and fails on malformed input instead of substituting a replacement character. */
    internal fun decodeStrictUtf8(bytes: ByteArray): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return decoder.decode(ByteBuffer.wrap(bytes)).toString()
    }

    /**
     * Decodes a complete `0x04` frame held in one buffer to a display string such as
     * `MyWhoosh v5.7.0`, or null when it is not a valid application information frame. Frames
     * arriving on a stream go through [OpenBikeFrameReader] instead.
     */
    fun parseAppInfo(frame: ByteArray): String? {
        if (frame.isEmpty() || frame[0] != MSG_APP_INFO) return null
        var position = 0
        val source = object : OpenBikeByteSource {
            override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
                if (position >= frame.size) return -1
                val count = minOf(length, frame.size - position)
                frame.copyInto(buffer, offset, position, position + count)
                position += count
                return count
            }
        }
        return try {
            (OpenBikeFrameReader(source, clockMs = { 0L }).nextFrame(null) as? OpenBikeInboundFrame.AppInfo)
                ?.info?.display
        } catch (_: IOException) {
            null
        }
    }

    fun findPrimaryLanIpv4Address(): String? {
        return try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                ?.hostAddress
        } catch (_: Exception) {
            null
        }
    }
}

/** What a client declared about itself in a 0x04 frame. */
data class OpenBikeAppInfo(
    /** Lowercased, so that `MyWhoosh`, `mywhoosh` and `MYWHOOSH` all compare equal. */
    val appId: String,
    val appVersion: String,
    /** Unsigned opcodes the application says it can act on; empty means it did not restrict itself. */
    val buttons: Set<Int>,
    /** The id exactly as it was sent, for display. */
    val appIdAsSent: String = appId
) {
    val isMyWhoosh: Boolean get() = appId == OpenBikeProtocol.MYWHOOSH_APP_ID
    val display: String get() = "$appIdAsSent v$appVersion"
}
