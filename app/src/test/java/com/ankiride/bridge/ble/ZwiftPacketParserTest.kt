package com.ankiride.bridge.ble

import com.ankiride.bridge.core.ClickButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ZwiftPacketParserTest {

    private fun encodeVarint(value: Int): ByteArray {
        val out = mutableListOf<Byte>()
        var v = value
        while (true) {
            if ((v and 0x7F.inv()) == 0) {
                out.add((v and 0x7F).toByte())
                break
            } else {
                out.add(((v and 0x7F) or 0x80).toByte())
                v = v ushr 7
            }
        }
        return out.toByteArray()
    }

    private fun buildPacket(buttonMapWire: Int): ByteArray {
        val varintBytes = encodeVarint(buttonMapWire)
        val packet = ByteArray(2 + varintBytes.size)
        packet[0] = ZwiftPacketParser.MSG_KEYPAD_STATUS // 0x23
        packet[1] = ZwiftPacketParser.PROTO_FIELD_1_VARINT // 0x08
        System.arraycopy(varintBytes, 0, packet, 2, varintBytes.size)
        return packet
    }

    @Test
    fun testValidButtonPressSingleButton() {
        // Wire format: bit set to 0 means pressed, 1 means released.
        // If button A (0x0010) is pressed, buttonMap in wire format is (~0x0010).
        val activeExpected = ClickButton.A.bitmask
        val wireValue = activeExpected.inv()
        val packet = buildPacket(wireValue)

        val parsedMask = ZwiftPacketParser.parseActiveButtonMask(packet)
        assertNotNull(parsedMask)
        assertEquals(activeExpected, parsedMask)

        val buttonMap = ZwiftPacketParser.parse(packet)
        assertTrue(buttonMap[ClickButton.A] == true)
        assertTrue(buttonMap[ClickButton.B] == false)
    }

    @Test
    fun testValidMultipleButtonsPressed() {
        val activeExpected = ClickButton.SHIFT_UP_RIGHT.bitmask or ClickButton.Z.bitmask
        val wireValue = activeExpected.inv()
        val packet = buildPacket(wireValue)

        val parsedMask = ZwiftPacketParser.parseActiveButtonMask(packet)
        assertNotNull(parsedMask)
        assertEquals(activeExpected, parsedMask)

        val buttonMap = ZwiftPacketParser.parse(packet)
        assertTrue(buttonMap[ClickButton.SHIFT_UP_RIGHT] == true)
        assertTrue(buttonMap[ClickButton.Z] == true)
        assertTrue(buttonMap[ClickButton.A] == false)
    }

    @Test
    fun testPhysicalZButtonPacketFromTabletLog() {
        // Exact packet logged from physical Zwift Click v2 when pressing Z:
        // [23 08 FF FE FF FF 0F] -> activeMask=0x00080 (Bit 7)
        val packet = byteArrayOf(
            0x23, 0x08,
            0xFF.toByte(), 0xFE.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x0F
        )
        val parsedMask = ZwiftPacketParser.parseActiveButtonMask(packet)
        assertNotNull(parsedMask)
        assertEquals(ClickButton.Z.bitmask, parsedMask)

        val buttonMap = ZwiftPacketParser.parse(packet)
        assertTrue(buttonMap[ClickButton.Z] == true)
        assertTrue(buttonMap[ClickButton.A] == false)
        assertTrue(buttonMap[ClickButton.B] == false)
        assertTrue(buttonMap[ClickButton.Y] == false)
    }

    @Test
    fun testLegacy0x37ShiftPackets() {
        // A Click v1 key-pad status is protobuf: field 1 is '+', field 2 is '-', 0 is pressed and a
        // field that is left out is pressed as well.
        assertEquals(ClickButton.SHIFT_UP_RIGHT.bitmask, ZwiftPacketParser.parseActiveButtonMask(byteArrayOf(0x37, 0x10, 0x01)))
        assertEquals(ClickButton.SHIFT_DOWN_LEFT.bitmask, ZwiftPacketParser.parseActiveButtonMask(byteArrayOf(0x37, 0x08, 0x01)))
        // Letting go of one rocker reports the other one as still held.
        assertEquals(
            ClickButton.SHIFT_DOWN_LEFT.bitmask,
            ZwiftPacketParser.parseActiveButtonMask(byteArrayOf(0x37, 0x08, 0x01, 0x10, 0x00))
        )
        // All released, which used to be misread as '-' pressed.
        assertEquals(0, ZwiftPacketParser.parseActiveButtonMask(byteArrayOf(0x37, 0x08, 0x01, 0x10, 0x01)))
        // An absent field keeps its default, so a bare 0x37 is both rockers held.
        assertEquals(
            ClickButton.SHIFT_UP_RIGHT.bitmask or ClickButton.SHIFT_DOWN_LEFT.bitmask,
            ZwiftPacketParser.parseActiveButtonMask(byteArrayOf(0x37))
        )
        // Unknown fields are skipped and anything malformed is ignored rather than guessed at.
        assertEquals(ClickButton.SHIFT_UP_RIGHT.bitmask, ZwiftPacketParser.parseActiveButtonMask(byteArrayOf(0x37, 0x15, 1, 2, 3, 4, 0x10, 0x01)))
        assertNull(ZwiftPacketParser.parseActiveButtonMask(byteArrayOf(0x37, 0x08, 0x80.toByte())))
        assertNull(ZwiftPacketParser.parseActiveButtonMask(byteArrayOf(0x37, 0x12, 0x40)))
    }

    @Test
    fun batteryNotificationIsParsed() {
        assertEquals(90, ZwiftPacketParser.parseBatteryPercent(byteArrayOf(0x19, 0x10, 0x5A)))
        assertNull(ZwiftPacketParser.parseBatteryPercent(byteArrayOf(0x19, 0x10, 0xFF.toByte())))
        assertNull(ZwiftPacketParser.parseBatteryPercent(byteArrayOf(0x19, 0x00)))
    }

    @Test
    fun testNoButtonsPressed() {
        // When no button is pressed, wire value has all 1s (0xFFFFFFFF or ~0).
        val wireValue = 0.inv()
        val packet = buildPacket(wireValue)

        val parsedMask = ZwiftPacketParser.parseActiveButtonMask(packet)
        assertNotNull(parsedMask)
        assertEquals(0, parsedMask)

        val buttonMap = ZwiftPacketParser.parse(packet)
        assertTrue(buttonMap.values.none { it })
    }

    @Test
    fun testPacketTooShort() {
        assertNull(ZwiftPacketParser.parseActiveButtonMask(byteArrayOf()))
        assertNull(ZwiftPacketParser.parseActiveButtonMask(byteArrayOf(0x23)))
        assertNull(ZwiftPacketParser.parseActiveButtonMask(byteArrayOf(0x23, 0x08)))
    }

    @Test
    fun testPacketTooLong() {
        val oversized = ByteArray(65) { 0x23 }
        oversized[1] = 0x08
        assertNull(ZwiftPacketParser.parseActiveButtonMask(oversized))
    }

    @Test
    fun testWrongMessageId() {
        val packet = byteArrayOf(0x24, 0x08, 0x00)
        assertNull(ZwiftPacketParser.parseActiveButtonMask(packet))
    }

    @Test
    fun testWrongProtoField() {
        val packet = byteArrayOf(0x23, 0x10, 0x00)
        assertNull(ZwiftPacketParser.parseActiveButtonMask(packet))
    }

    @Test
    fun testVarintOverflowGuard() {
        // Varint with 6 continuation bytes (exceeds MAX_VARINT_BYTES = 5)
        val packet = byteArrayOf(
            0x23, 0x08,
            0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x01.toByte()
        )
        assertNull(ZwiftPacketParser.parseActiveButtonMask(packet))
    }

    @Test
    fun testTruncatedVarint() {
        // Continuation bit set on the last byte
        val packet = byteArrayOf(0x23, 0x08, 0x80.toByte())
        assertNull(ZwiftPacketParser.parseActiveButtonMask(packet))
    }

    @Test
    fun testSecurityGateSG1FuzzingTenThousandPayloads() {
        // SG-1 requirement: fuzz 10,000 random/malformed byte arrays with zero crashes or exceptions
        val random = Random(42)
        for (i in 0 until 10_000) {
            val length = random.nextInt(0, 100)
            val payload = ByteArray(length)
            random.nextBytes(payload)

            // Must not throw any exception
            val result = ZwiftPacketParser.parseActiveButtonMask(payload)
            if (result != null) {
                val buttonMap = ZwiftPacketParser.parse(payload)
                assertNotNull(buttonMap)
            }
        }
    }

    @Test fun recognisesZwiftsUnlockRequestFromAFourArrowPod() {
        // Captured from a Click v2 4-Arrow pod 5s after 'RideOn' and again after a button press.
        val first = wire(0xFF, 0x03, 0x00, 0x0A, 0x21, 0x02, 0xDB, 0x30, 0xBB, 0x9C, 0xB8, 0xB8, 0x6D, 0x21, 0x7F, 0x02, 0x4A, 0xF1, 0x39, 0x2D)
        val second = wire(0xFF, 0x03, 0x00, 0x0A, 0x21, 0x03, 0x77, 0x2C, 0x13, 0x00, 0x84, 0xD7, 0xD7, 0x18, 0xED, 0x55, 0xD7, 0x8F, 0x62, 0x87)
        assertTrue(ZwiftPacketParser.isZwiftUnlockRequest(first))
        assertTrue(ZwiftPacketParser.isZwiftUnlockRequest(second))

        // The status packet sent right after 'RideOn' is not a request, and neither is a bare prefix.
        val status = wire(0xFF, 0x05, 0x00, 0xFA, 0x05, 0x18, 0x0A, 0x0C, 0x33, 0x34, 0x43, 0x34, 0x35, 0x39, 0x30, 0x43, 0x36, 0x46, 0x32, 0x39)
        assertFalse(ZwiftPacketParser.isZwiftUnlockRequest(status))
        assertFalse(ZwiftPacketParser.isZwiftUnlockRequest(wire(0xFF, 0x03, 0x00, 0x0A, 0x21)))
    }

    private fun wire(vararg bytes: Int): ByteArray = bytes.map { it.toByte() }.toByteArray()
}
