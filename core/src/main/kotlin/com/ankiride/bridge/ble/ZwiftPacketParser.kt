package com.ankiride.bridge.ble

import com.ankiride.bridge.core.ClickButton
import java.util.EnumMap

object ZwiftPacketParser {
    const val MSG_KEYPAD_STATUS: Byte = 0x23
    const val MSG_CLICK_V1_SHIFT: Byte = 0x37
    const val PROTO_FIELD_1_VARINT: Byte = 0x08
    const val PROTO_FIELD_2_LEN_DELIM: Byte = 0x12
    const val MAX_PACKET_SIZE = 64
    const val MAX_VARINT_BYTES = 5

    const val MSG_BATTERY_STATUS: Byte = 0x19
    const val BATTERY_LEVEL_SUBTYPE: Byte = 0x10
    const val BATTERY_MAX_PERCENT = 100

    /**
     * Zwift's unlock request from a Click v2 4-Arrow pod: an ECDH public-key exchange it sends while
     * no Zwift app has unlocked it in the last ~24 hours. Observed as `FF 03 00 0A 21 02 …`.
     */
    private val UNLOCK_REQUEST_PREFIX = byteArrayOf(0xFF.toByte(), 0x03, 0x00, 0x0A, 0x21)

    fun isZwiftUnlockRequest(payload: ByteArray): Boolean =
        payload.size > UNLOCK_REQUEST_PREFIX.size &&
            UNLOCK_REQUEST_PREFIX.indices.all { payload[it] == UNLOCK_REQUEST_PREFIX[it] }

    /**
     * Battery level from a `19 10 <percent>` notification, or null for any other payload or a
     * percentage above 100 (the pod reports 0xFF while charging or when the level is unknown).
     */
    fun parseBatteryPercent(payload: ByteArray): Int? {
        if (payload.size < 3 || payload[0] != MSG_BATTERY_STATUS || payload[1] != BATTERY_LEVEL_SUBTYPE) return null
        val percent = payload[2].toInt() and 0xFF
        return if (percent <= BATTERY_MAX_PERCENT) percent else null
    }

    fun parseActiveButtonMask(payload: ByteArray): Int? {
        if (payload.isEmpty() || payload.size > MAX_PACKET_SIZE) return null

        if (payload[0] == MSG_CLICK_V1_SHIFT) return parseClickV1Shift(payload)

        if (payload.size < 3) return null
        if (payload[0] != MSG_KEYPAD_STATUS || payload[1] != PROTO_FIELD_1_VARINT) return null

        var result = 0
        var shift = 0
        var index = 2
        var bytesRead = 0

        while (index < payload.size) {
            if (bytesRead >= MAX_VARINT_BYTES) return null
            val b = payload[index].toInt() and 0xFF
            result = result or ((b and 0x7F) shl shift)
            bytesRead++
            index++
            if ((b and 0x80) == 0) {
                var activeMask = result.inv()
                // Also inspect optional Field 2 (0x12) analog/paddle group if present
                if (index < payload.size && payload[index] == PROTO_FIELD_2_LEN_DELIM) {
                    activeMask = activeMask or parseField2AnalogPaddles(payload, index + 1)
                }
                return activeMask
            }
            shift += 7
        }
        return null
    }

    /**
     * Click v1 `0x37` key-pad status: a protobuf message whose field 1 is the `+` rocker and
     * field 2 the `-` rocker. Each holds an enum where 0 (ON) means pressed and 1 (OFF) released,
     * and protobuf leaves a field out while it holds that default, so an absent button is pressed:
     * `37 08 01 10 01` is everything released and a bare `37` is both rockers pressed.
     *
     * Returns null when the payload is not a well-formed message (unknown wire type, a varint
     * longer than ten bytes, or a field that runs past the end of the payload).
     *
     * Decoding rules adapted from `decode_click_v1` in benoitzelsmann/swift-click at
     * e517a2dc28b7a6a2ba568389f2964a8e3ccee5a9 (GPL-3.0).
     */
    internal fun parseClickV1Shift(payload: ByteArray): Int? {
        var plus = 0L
        var minus = 0L
        var position = 1
        while (position < payload.size) {
            val tag = readProtoVarint(payload, position) ?: return null
            position = tag.second
            val field = tag.first ushr 3
            when ((tag.first and 7L).toInt()) {
                0 -> {
                    val value = readProtoVarint(payload, position) ?: return null
                    position = value.second
                    if (field == 1L) plus = value.first else if (field == 2L) minus = value.first
                }
                2 -> {
                    val size = readProtoVarint(payload, position) ?: return null
                    position = size.second
                    // A length longer than what is left can only be a truncated field.
                    if (size.first < 0L || size.first > payload.size - position) return null
                    position += size.first.toInt()
                }
                1 -> position += 8
                5 -> position += 4
                else -> return null
            }
            if (position > payload.size) return null
        }
        var mask = 0
        if (plus == 0L) mask = mask or ClickButton.SHIFT_UP_RIGHT.bitmask
        if (minus == 0L) mask = mask or ClickButton.SHIFT_DOWN_LEFT.bitmask
        return mask
    }

    /**
     * Moves a Click v1 rocker press onto the side of the pod that sent it, for two-controller
     * mode: the left pod's `+` counts as the left `+` and the right pod's `-` as the right `-`.
     * Each rocker is moved on its own, so `0x37` (both rockers pressed) keeps both.
     */
    fun translateClickV1Mask(mask: Int, isLeftPod: Boolean): Int = if (isLeftPod) {
        val plusBit = ClickButton.SHIFT_UP_RIGHT.bitmask
        if (mask and plusBit != 0) (mask and plusBit.inv()) or ClickButton.SHIFT_UP_LEFT.bitmask else mask
    } else {
        val minusBit = ClickButton.SHIFT_DOWN_LEFT.bitmask
        if (mask and minusBit != 0) (mask and minusBit.inv()) or ClickButton.SHIFT_DOWN_RIGHT.bitmask else mask
    }

    /**
     * Reads the protobuf varint at [position]; null when it is cut short or longer than ten bytes.
     * Bits beyond the 64th are discarded, as protobuf's own readers do.
     */
    private fun readProtoVarint(payload: ByteArray, position: Int): Pair<Long, Int>? {
        var value = 0L
        var index = position
        var shift = 0
        // Ten bytes at most: the tenth starts at bit 63, so its upper six bits fall away.
        while (index < payload.size && shift < 64) {
            val byte = payload[index].toInt() and 0xFF
            index++
            value = value or ((byte and 0x7F).toLong() shl shift)
            if (byte and 0x80 == 0) return value to index
            shift += 7
        }
        return null
    }

    /**
     * Parses Field 2 (0x12) RideAnalogKeyGroup for any non-zero analog paddle deflection.
     * Format: [groupLen] (0x0A [entryLen] 0x08 [locationId] 0x10 [zigzagSint32])*
     */
    private fun parseField2AnalogPaddles(payload: ByteArray, startIdx: Int): Int {
        if (startIdx >= payload.size) return 0
        val groupLen = payload[startIdx].toInt() and 0xFF
        var idx = startIdx + 1
        val endIdx = minOf(payload.size, idx + groupLen)
        var extraMask = 0

        while (idx + 5 <= endIdx) {
            if (payload[idx] != 0x0A.toByte()) break
            val entryLen = payload[idx + 1].toInt() and 0xFF
            if (entryLen < 4 || idx + 2 + entryLen > endIdx) break
            val locTag = payload[idx + 2].toInt() and 0xFF
            val locId = payload[idx + 3].toInt() and 0xFF
            val valTag = payload[idx + 4].toInt() and 0xFF
            val rawVal = payload[idx + 5].toInt() and 0xFF
            if (locTag == 0x08 && valTag == 0x10 && rawVal != 0) {
                if (locId == 0) extraMask = extraMask or ClickButton.SHIFT_DOWN_LEFT.bitmask
                if (locId == 1) extraMask = extraMask or ClickButton.SHIFT_UP_RIGHT.bitmask
            }
            idx += 2 + entryLen
        }
        return extraMask
    }

    fun parse(data: ByteArray): Map<ClickButton, Boolean> {
        val result = EnumMap<ClickButton, Boolean>(ClickButton::class.java)
        val mask = parseActiveButtonMask(data)
        if (mask == null) {
            ClickButton.entries.forEach { result[it] = false }
            return result
        }
        ClickButton.entries.forEach { button ->
            result[button] = (mask and button.bitmask) != 0
        }
        return result
    }
}

/** A controller's battery level as the most recent report told it; see [ZwiftPacketParser.parseBatteryPercent]. */
data class PodBatteryEvent(
    val address: String,
    val percent: Int,
    /** True for a `19 10` notification from the pod, false for a battery characteristic read. */
    val fromNotification: Boolean
)
