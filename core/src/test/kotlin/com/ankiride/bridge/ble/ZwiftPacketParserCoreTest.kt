package com.ankiride.bridge.ble

import com.ankiride.bridge.core.AppConfiguration
import com.ankiride.bridge.core.ClickButton
import com.ankiride.bridge.core.PodAssignment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ZwiftPacketParserCoreTest {

    private fun wire(vararg bytes: Int): ByteArray = bytes.map { it.toByte() }.toByteArray()
    private fun varint(value: Int): ByteArray {
        val out = mutableListOf<Byte>()
        var v = value
        while (true) {
            if ((v and 0x7F.inv()) == 0) { out.add((v and 0x7F).toByte()); break }
            out.add(((v and 0x7F) or 0x80).toByte()); v = v ushr 7
        }
        return out.toByteArray()
    }
    private fun keypad(activeMask: Int): ByteArray = byteArrayOf(0x23, 0x08, *varint(activeMask.inv()))
    private fun plus() = ClickButton.SHIFT_UP_RIGHT.bitmask
    private fun minus() = ClickButton.SHIFT_DOWN_LEFT.bitmask

    // ---- Click v1 (0x37): protobuf field 1 = plus, field 2 = minus, 0 = pressed, an absent field = pressed.

    @Test fun clickV1GoldenBytes() {
        assertEquals(0, ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x08, 0x01, 0x10, 0x01)))
        assertEquals(plus(), ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x10, 0x01)))
        assertEquals(minus(), ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x08, 0x01)))
        assertEquals(plus() or minus(), ZwiftPacketParser.parseActiveButtonMask(wire(0x37)))
    }

    @Test fun clickV1ReleaseOfOneRockerStillReportsTheOtherHeld() {
        // Minus held while plus is let go, then plus held while minus is let go.
        assertEquals(minus(), ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x08, 0x01, 0x10, 0x00)))
        assertEquals(plus(), ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x08, 0x00, 0x10, 0x01)))
        // An explicit ON (0) and an absent field both mean pressed.
        assertEquals(plus() or minus(), ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x08, 0x00)))
    }

    @Test fun clickV1FieldsMayArriveInEitherOrder() {
        assertEquals(0, ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x10, 0x01, 0x08, 0x01)))
        assertEquals(plus(), ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x10, 0x01, 0x08, 0x00)))
    }

    @Test fun clickV1SkipsUnknownFieldsByWireType() {
        // Wire type 1 (64-bit), 2 (length-delimited) and 5 (32-bit) on fields the Click v1 does not use.
        val skipped64 = wire(0x37, 0x09, 1, 2, 3, 4, 5, 6, 7, 8, 0x10, 0x01)
        assertEquals(plus(), ZwiftPacketParser.parseActiveButtonMask(skipped64))
        val skippedBytes = wire(0x37, 0x12, 0x03, 0xAA, 0xBB, 0xCC, 0x08, 0x01)
        assertEquals(minus(), ZwiftPacketParser.parseActiveButtonMask(skippedBytes))
        val skipped32 = wire(0x37, 0x15, 1, 2, 3, 4, 0x08, 0x01, 0x10, 0x01)
        assertEquals(0, ZwiftPacketParser.parseActiveButtonMask(skipped32))
        // A long zero-tag varint (field 15) is skipped as well.
        assertEquals(plus(), ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x78, 0x00, 0x10, 0x01)))
    }

    @Test fun clickV1RejectsWhatItCannotDecodeInsteadOfGuessing() {
        assertNull("wire type 3 (start group)", ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x0B)))
        assertNull("wire type 4 (end group)", ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x0C)))
        assertNull("wire type 6", ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x0E)))
        assertNull("wire type 7", ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x0F)))
        assertNull("tag cut short", ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x80)))
        assertNull("value cut short", ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x08, 0x80)))
        assertNull("64-bit field cut short", ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x09, 1, 2, 3)))
        assertNull("32-bit field cut short", ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x15, 1, 2)))
        assertNull("length beyond the payload", ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x12, 0x10, 0x01)))
        assertNull("length that does not fit a packet", ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x12, 0x80, 0x80, 0x80, 0x80, 0x01)))
        assertNull("eleven-byte varint", ZwiftPacketParser.parseActiveButtonMask(
            wire(0x37, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x01)
        ))
    }

    @Test fun clickV1ReadsATenByteVarintAndRefusesALongerOne() {
        // Ten bytes is the protobuf maximum. As a length it is 2^63, which cannot fit in a packet.
        assertNull(ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x12, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x01)))
        // As the value of a field the Click v1 does not use it is skipped and the real fields still decode.
        assertEquals(
            plus(),
            ZwiftPacketParser.parseActiveButtonMask(wire(0x37, 0x78, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x01, 0x10, 0x01))
        )
    }

    @Test fun clickV1PacketTooLongIsRejected() {
        val oversized = ByteArray(65) { 0x08 }
        oversized[0] = 0x37
        assertNull(ZwiftPacketParser.parseActiveButtonMask(oversized))
    }

    @Test fun clickV1ParseReportsEveryButton() {
        val both = ZwiftPacketParser.parse(wire(0x37))
        assertEquals(ClickButton.entries.size, both.size)
        assertTrue(both[ClickButton.SHIFT_UP_RIGHT] == true)
        assertTrue(both[ClickButton.SHIFT_DOWN_LEFT] == true)
        assertTrue(both[ClickButton.A] == false)
        val none = ZwiftPacketParser.parse(wire(0x37, 0x08, 0x01, 0x10, 0x01))
        assertTrue(none.values.none { it })
    }

    // ---- Click v2 (0x23): active-low button map in field 1.

    @Test fun clickV2ActiveLowMasks() {
        // Captured from a physical left Click v2: minus is bit 8.
        assertEquals(0x100, ZwiftPacketParser.parseActiveButtonMask(wire(0x23, 0x08, 0xFF, 0xFD, 0xFF, 0xFF, 0x0F)))
        // Captured from a physical right Click v2 while pressing Z.
        assertEquals(ClickButton.Z.bitmask, ZwiftPacketParser.parseActiveButtonMask(wire(0x23, 0x08, 0xFF, 0xFE, 0xFF, 0xFF, 0x0F)))

        // Right Click v2 buttons; bit 0 is its minus rocker.
        val rightButtons = listOf(ClickButton.LEFT, ClickButton.A, ClickButton.B, ClickButton.Y, ClickButton.Z, ClickButton.SHIFT_UP_RIGHT)
        rightButtons.forEach { button ->
            assertEquals(button.name, button.bitmask, ZwiftPacketParser.parseActiveButtonMask(keypad(button.bitmask)))
        }
        assertEquals(0, ZwiftPacketParser.parseActiveButtonMask(keypad(0)))
    }

    @Test fun parserNeverThrowsOnRandomInput() {
        val random = Random(0x37)
        repeat(20_000) {
            val payload = ByteArray(random.nextInt(0, 100))
            random.nextBytes(payload)
            if (random.nextBoolean() && payload.isNotEmpty()) payload[0] = 0x37
            val mask = ZwiftPacketParser.parseActiveButtonMask(payload)
            if (mask != null) assertEquals(ClickButton.entries.size, ZwiftPacketParser.parse(payload).size)
            ZwiftPacketParser.parseBatteryPercent(payload)
        }
    }

    // ---- Battery

    @Test fun batteryNotificationIsParsedAndAnythingElseIgnored() {
        assertEquals(90, ZwiftPacketParser.parseBatteryPercent(wire(0x19, 0x10, 0x5A)))
        assertEquals(0, ZwiftPacketParser.parseBatteryPercent(wire(0x19, 0x10, 0x00)))
        assertEquals(100, ZwiftPacketParser.parseBatteryPercent(wire(0x19, 0x10, 0x64)))
        assertNull("above 100 percent", ZwiftPacketParser.parseBatteryPercent(wire(0x19, 0x10, 0x65)))
        assertNull("unknown level", ZwiftPacketParser.parseBatteryPercent(wire(0x19, 0x10, 0xFF)))
        assertNull("other subtype", ZwiftPacketParser.parseBatteryPercent(wire(0x19, 0x11, 0x5A)))
        assertNull("too short", ZwiftPacketParser.parseBatteryPercent(wire(0x19, 0x10)))
        assertNull("keypad packet", ZwiftPacketParser.parseBatteryPercent(wire(0x23, 0x10, 0x5A)))
        assertNull(ZwiftPacketParser.parseBatteryPercent(ByteArray(0)))
    }

    // ---- Canonical pod table

    @Test fun canonicalTableNamesEverySupportedPodOnce() {
        assertEquals(0x094A, ZwiftPods.MANUFACTURER_ID)
        assertEquals(0x09.toByte(), ZwiftPods.CLICK_V1)
        assertEquals(0x0A.toByte(), ZwiftPods.CLICK_V2_RIGHT)
        assertEquals(0x0B.toByte(), ZwiftPods.CLICK_V2_LEFT)
        assertEquals(setOf<Byte>(0x07, 0x0A), ZwiftPods.RIGHT_POD_TYPES)
        assertEquals(setOf<Byte>(0x08, 0x0B), ZwiftPods.LEFT_POD_TYPES)
        assertEquals("ClickV2Right(0x0A)", ZwiftPods.label(0x0A))
        assertEquals("Pod(0x02)", ZwiftPods.label(0x02))
    }

    @Test fun clickV1RockerPressMovesToTheSideOfThePodThatSentIt() {
        val leftPlus = ClickButton.SHIFT_UP_LEFT.bitmask
        val rightMinus = ClickButton.SHIFT_DOWN_RIGHT.bitmask
        assertEquals(leftPlus, ZwiftPacketParser.translateClickV1Mask(plus(), isLeftPod = true))
        assertEquals(minus(), ZwiftPacketParser.translateClickV1Mask(minus(), isLeftPod = true))
        assertEquals(plus(), ZwiftPacketParser.translateClickV1Mask(plus(), isLeftPod = false))
        assertEquals(rightMinus, ZwiftPacketParser.translateClickV1Mask(minus(), isLeftPod = false))
        // Both rockers at once (`37`) keep both, each on its own side.
        val both = plus() or minus()
        assertEquals(leftPlus or minus(), ZwiftPacketParser.translateClickV1Mask(both, isLeftPod = true))
        assertEquals(plus() or rightMinus, ZwiftPacketParser.translateClickV1Mask(both, isLeftPod = false))
        // After the move every bit belongs to the pod's own side, so the side filter keeps them all.
        assertEquals(
            leftPlus or minus(),
            PodSelectionPolicy.filterMask(
                ZwiftPacketParser.translateClickV1Mask(both, isLeftPod = true),
                PodSelectionPolicy.Side.LEFT,
                PodAssignment.BOTH_CONTROLLERS
            )
        )
        assertEquals(
            plus() or rightMinus,
            PodSelectionPolicy.filterMask(
                ZwiftPacketParser.translateClickV1Mask(both, isLeftPod = false),
                PodSelectionPolicy.Side.RIGHT,
                PodAssignment.BOTH_CONTROLLERS
            )
        )
    }

    @Test fun zwiftPlayControllersAreOnlyPickedUpByAutoConnectOrAPin() {
        // Neither platform selects a Play controller in right-only or two-controller mode.
        for (mode in listOf(PodAssignment.RIGHT_CONTROLLER_ONLY, PodAssignment.BOTH_CONTROLLERS)) {
            val config = AppConfiguration(podAssignment = mode)
            assertNull("$mode right Play", PodSelectionPolicy.sideFor("AA", 0x02, config))
            assertNull("$mode left Play", PodSelectionPolicy.sideFor("AA", 0x03, config))
        }
        // "Any single controller (auto-connect)" takes whatever Zwift controller answers first.
        val auto = AppConfiguration(podAssignment = PodAssignment.SINGLE_CONTROLLER)
        assertEquals(PodSelectionPolicy.Side.RIGHT, PodSelectionPolicy.sideFor("AA", 0x02, auto))
        assertEquals(PodSelectionPolicy.Side.RIGHT, PodSelectionPolicy.sideFor("AA", 0x03, auto))
        // A pin names a side whatever the advertised id is.
        assertEquals(
            PodSelectionPolicy.Side.RIGHT,
            PodSelectionPolicy.sideFor("AA", 0x02, AppConfiguration(podAssignment = PodAssignment.BOTH_CONTROLLERS, pinnedRightPodMac = "AA"))
        )
    }

    @Test fun podTypesKeepTheirSides() {
        val both = AppConfiguration(podAssignment = PodAssignment.BOTH_CONTROLLERS)
        assertEquals(PodSelectionPolicy.Side.RIGHT, PodSelectionPolicy.sideFor("AA", 0x0A, both))
        assertEquals(PodSelectionPolicy.Side.RIGHT, PodSelectionPolicy.sideFor("AA", 0x07, both))
        assertEquals(PodSelectionPolicy.Side.LEFT, PodSelectionPolicy.sideFor("AA", 0x0B, both))
        assertEquals(PodSelectionPolicy.Side.LEFT, PodSelectionPolicy.sideFor("AA", 0x08, both))
        assertNull("Click v1 needs single-controller mode or a pin", PodSelectionPolicy.sideFor("AA", 0x09, both))

        val single = AppConfiguration(podAssignment = PodAssignment.SINGLE_CONTROLLER)
        assertEquals(PodSelectionPolicy.Side.RIGHT, PodSelectionPolicy.sideFor("AA", 0x09, single))
        assertEquals(PodSelectionPolicy.Side.RIGHT, PodSelectionPolicy.sideFor("AA", 0x0A, single))
        assertEquals(PodSelectionPolicy.Side.LEFT, PodSelectionPolicy.sideFor("AA", 0x0B, single))

        val rightOnly = AppConfiguration(podAssignment = PodAssignment.RIGHT_CONTROLLER_ONLY)
        assertEquals(PodSelectionPolicy.Side.RIGHT, PodSelectionPolicy.sideFor("AA", 0x0A, rightOnly))
        assertNull(PodSelectionPolicy.sideFor("AA", 0x0B, rightOnly))
        assertNull(PodSelectionPolicy.sideFor("AA", null, rightOnly))
    }

    @Test fun unlockRequestAndDeviceStatusAreToldApart() {
        val request = wire(0xFF, 0x03, 0x00, 0x0A, 0x21, 0x02, 0xDB, 0x30, 0xBB, 0x9C, 0xB8, 0xB8, 0x6D, 0x21, 0x7F, 0x02, 0x4A, 0xF1, 0x39, 0x2D)
        assertTrue(ZwiftPacketParser.isZwiftUnlockRequest(request))
        val status = wire(0xFF, 0x05, 0x00, 0xFA, 0x05, 0x18, 0x0A, 0x0C, 0x33, 0x34, 0x43, 0x34, 0x35, 0x39, 0x30, 0x43, 0x36, 0x46, 0x32, 0x39)
        assertFalse(ZwiftPacketParser.isZwiftUnlockRequest(status))
        assertNull("neither is a button packet", ZwiftPacketParser.parseActiveButtonMask(request))
        assertNull(ZwiftPacketParser.parseActiveButtonMask(status))
    }
}
