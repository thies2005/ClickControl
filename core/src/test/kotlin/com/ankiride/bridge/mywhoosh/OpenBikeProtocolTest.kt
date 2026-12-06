package com.ankiride.bridge.mywhoosh

import com.ankiride.bridge.core.MyWhooshAction
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.EOFException

class OpenBikeProtocolTest {

    /**
     * Serves queued bytes in chunks, to stand in for a socket whose `read()` delivers anything
     * between one byte and several frames. [onRead] runs while a read waits, so a test can let a
     * virtual clock advance; a read that outlived its timeout delivers nothing, as a real one would.
     */
    private class FakeSource(private val clock: () -> Long) : OpenBikeByteSource {
        private val pending = ArrayDeque<Byte>()
        var chunkSize = 1
        var reads = 0
        /** Sum of what the reader asked for over all reads. */
        var requestedBytes = 0
        var onRead: () -> Unit = {}
        /** Once set, a drained source reports the end of the stream instead of a timed-out read. */
        var endOfStream = false

        fun feed(vararg bytes: Int) {
            bytes.forEach { pending.addLast(it.toByte()) }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
            reads++
            requestedBytes += length
            val startedAt = clock()
            onRead()
            if (pending.isEmpty()) return if (endOfStream) -1 else 0
            if (clock() > startedAt + timeoutMs) return 0
            val count = minOf(length, chunkSize, pending.size)
            repeat(count) { buffer[offset + it] = pending.removeFirst() }
            return count
        }
    }

    private companion object {
        /** `MyWhoosh` 5.7.0 that says it can act on shift up (0x01) and steer left (0x18). */
        val MYWHOOSH = intArrayOf(
            0x04, 0x01, 0x08, 0x4D, 0x79, 0x57, 0x68, 0x6F, 0x6F, 0x73, 0x68,
            0x05, 0x35, 0x2E, 0x37, 0x2E, 0x30, 0x02, 0x01, 0x18
        )

        /** `04 01 05 tools 01 31 00`: "tools" v1 with no buttons. */
        val TOOLS = intArrayOf(0x04, 0x01, 0x05, 0x74, 0x6F, 0x6F, 0x6C, 0x73, 0x01, 0x31, 0x00)

        fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }
    }

    /** Five frames back to back: `0x00`, the MyWhoosh identification, `0x03 aa bb cc`, `0x7f`, `0x00`. */
    private fun sampleStream(): IntArray = intArrayOf(0x00, *MYWHOOSH, 0x03, 0xAA, 0xBB, 0xCC, 0x7F, 0x00)

    private fun assertSampleFrames(reader: OpenBikeFrameReader) {
        assertEquals(OpenBikeInboundFrame.Keepalive, reader.nextFrame(null))

        val info = (reader.nextFrame(null) as OpenBikeInboundFrame.AppInfo).info
        assertEquals("mywhoosh", info.appId)
        assertEquals("MyWhoosh", info.appIdAsSent)
        assertEquals("5.7.0", info.appVersion)
        assertEquals(setOf(0x01, 0x18), info.buttons)
        assertTrue(info.isMyWhoosh)
        assertEquals("MyWhoosh v5.7.0", info.display)

        assertArrayEquals(
            bytes(0xAA, 0xBB, 0xCC),
            (reader.nextFrame(null) as OpenBikeInboundFrame.Haptic).payload
        )
        assertEquals(OpenBikeInboundFrame.Unknown(0x7F), reader.nextFrame(null))
        assertEquals(OpenBikeInboundFrame.Keepalive, reader.nextFrame(null))
    }

    @Test
    fun framesAreAssembledFromSingleBytesExtremeFragmentation() {
        val source = FakeSource { 0L }.apply {
            chunkSize = 1
            feed(*sampleStream())
        }

        assertSampleFrames(OpenBikeFrameReader(source, { 0L }))
        // Every byte needed its own read: nothing was assumed about read boundaries.
        assertEquals(sampleStream().size, source.reads)
    }

    @Test
    fun framesAreSplitWhenEverythingArrivesInOneBuffer() {
        val source = FakeSource { 0L }.apply {
            chunkSize = Int.MAX_VALUE
            feed(*sampleStream())
        }

        assertSampleFrames(OpenBikeFrameReader(source, { 0L }))

        // However much is waiting, the reader asks only for what the frame in front of it sizes:
        // one read per field, twelve for these five frames, and never a byte beyond them, so
        // the rest of the buffer stays lined up for the next frame.
        assertEquals(12, source.reads)
        assertEquals(sampleStream().size, source.requestedBytes)
    }

    @Test
    fun framesAreSplitWhateverBoundariesTheReadsHave() {
        for (chunkSize in intArrayOf(2, 3, 4, 5, 7, 11, 13)) {
            val source = FakeSource { 0L }.apply {
                this.chunkSize = chunkSize
                feed(*sampleStream())
            }
            assertSampleFrames(OpenBikeFrameReader(source, { 0L }))
            val fewestReads = (sampleStream().size + chunkSize - 1) / chunkSize
            assertTrue("chunk size $chunkSize left bytes behind", source.reads >= fewestReads)
        }
    }

    @Test
    fun streamStaysInSyncAcrossManyMixedFrames() {
        val source = FakeSource { 0L }.apply {
            chunkSize = 3
            repeat(50) { feed(*sampleStream()) }
        }
        val reader = OpenBikeFrameReader(source, { 0L })
        repeat(50) { assertSampleFrames(reader) }
    }

    @Test
    fun nonMyWhooshAppsKeepTheirOwnCaseInDisplayAndAreNotTheGame() {
        val source = FakeSource { 0L }.apply { feed(*TOOLS) }
        val info = (OpenBikeFrameReader(source, { 0L }).nextFrame(null) as OpenBikeInboundFrame.AppInfo).info

        assertEquals("tools", info.appId)
        assertEquals("1", info.appVersion)
        assertTrue(info.buttons.isEmpty())
        assertFalse(info.isMyWhoosh)
    }

    @Test
    fun applicationIdsDifferingOnlyInCaseAreTheGame() {
        for (id in listOf("mywhoosh", "MYWHOOSH", "MyWhoosh")) {
            val idBytes = id.toByteArray(Charsets.UTF_8).map { it.toInt() and 0xFF }.toIntArray()
            val source = FakeSource { 0L }.apply { feed(0x04, 0x01, idBytes.size, *idBytes, 0x01, 0x30, 0x00) }
            val info = (OpenBikeFrameReader(source, { 0L }).nextFrame(null) as OpenBikeInboundFrame.AppInfo).info

            assertTrue(id, info.isMyWhoosh)
            assertEquals("mywhoosh", info.appId)
            assertEquals(id, info.appIdAsSent)
        }
    }

    @Test
    fun versionOtherThanOneIsRejected() {
        val source = FakeSource { 0L }.apply {
            feed(0x04, 0x02, 0x08, 0x6D, 0x79, 0x77, 0x68, 0x6F, 0x6F, 0x73, 0x68, 0x00, 0x00)
        }
        assertInvalid(source) { message -> assertTrue(message, message.contains("version=2")) }
    }

    @Test
    fun appIdLongerThan32BytesIsRejected() {
        // 33 bytes of app id. The declared length is what is checked, before they are even read.
        val source = FakeSource { 0L }.apply { feed(0x04, 0x01, 33, *IntArray(33) { 0x61 }, 0x00, 0x00) }
        assertInvalid(source) { message -> assertTrue(message, message.contains("app id length=33")) }
    }

    @Test
    fun appIdOfExactly32BytesIsAccepted() {
        val source = FakeSource { 0L }.apply { feed(0x04, 0x01, 32, *IntArray(32) { 0x61 }, 0x00, 0x00) }
        val info = (OpenBikeFrameReader(source, { 0L }).nextFrame(null) as OpenBikeInboundFrame.AppInfo).info
        assertEquals("a".repeat(32), info.appId)
    }

    @Test
    fun appVersionLongerThan32BytesIsRejected() {
        val source = FakeSource { 0L }.apply { feed(0x04, 0x01, 0x01, 0x61, 33, *IntArray(33) { 0x31 }, 0x00) }
        assertInvalid(source) { message -> assertTrue(message, message.contains("version too long (33)")) }
    }

    @Test
    fun appVersionOfExactly32BytesIsAccepted() {
        val source = FakeSource { 0L }.apply { feed(0x04, 0x01, 0x01, 0x61, 32, *IntArray(32) { 0x31 }, 0x00) }
        val info = (OpenBikeFrameReader(source, { 0L }).nextFrame(null) as OpenBikeInboundFrame.AppInfo).info
        assertEquals("1".repeat(32), info.appVersion)
    }

    @Test
    fun malformedUtf8IsRejectedRatherThanReplaced() {
        // 0xC3 0x28 is never valid UTF-8; a lenient decoder would turn it into U+FFFD.
        val source = FakeSource { 0L }.apply { feed(0x04, 0x01, 0x02, 0xC3, 0x28, 0x00, 0x00) }
        assertInvalid(source) { message -> assertTrue(message, message.contains("not valid UTF-8")) }
    }

    @Test
    fun truncatedFrameEndsWithEofNotAFrame() {
        val source = FakeSource { 0L }.apply {
            feed(0x04, 0x01, 0x08, 0x6D)
            endOfStream = true
        }
        try {
            OpenBikeFrameReader(source, { 0L }).nextFrame(null)
            fail("a frame cut off by the end of the stream must not be delivered")
        } catch (_: EOFException) {
        }
    }

    @Test
    fun partialFrameTimesOutFiveSecondsAfterItsFirstByteNotPerRead() {
        var now = 0L
        val source = FakeSource { now }.apply {
            feed(0x04, 0x01, 0x08, 0x6D, 0x79)
            // One byte every 3 s: each wait on its own is under the 5 s frame timeout.
            onRead = { now += 3_000L }
        }

        try {
            OpenBikeFrameReader(source, { now }).nextFrame(identifyDeadlineMs = 60_000L)
            fail("a frame trickling in for longer than the frame timeout must be dropped")
        } catch (e: OpenBikeFrameTimeoutException) {
            assertTrue(e.message!!, e.message!!.contains("frame 0x04 incomplete 5000 ms after its first byte"))
        }
        // The type byte arrived at 3 s, so the deadline was 8 s. The byte due at 9 s came too late
        // instead of opening a fresh 5 s window of its own.
        assertEquals(3, source.reads)
        assertEquals(9_000L, now)
    }

    @Test
    fun slowButPromptEnoughFrameIsAssembled() {
        var now = 0L
        // `04 01 00 00 00`: an empty id and version, no buttons; five bytes in all.
        val source = FakeSource { now }.apply {
            feed(0x04, 0x01, 0x00, 0x00, 0x00)
            onRead = { now += 1_000L }
        }

        val frame = OpenBikeFrameReader(source, { now }).nextFrame(identifyDeadlineMs = 60_000L)

        assertEquals("", (frame as OpenBikeInboundFrame.AppInfo).info.appId)
        assertEquals(5, source.reads)
    }

    @Test
    fun clientThatNeverSendsAnythingHitsTheIdentifyDeadline() {
        var now = 0L
        val source = FakeSource { now }.apply { onRead = { now += 3_000L } }

        try {
            OpenBikeFrameReader(source, { now }).nextFrame(identifyDeadlineMs = 10_000L)
            fail("a client that names neither itself nor anything else must be given up on")
        } catch (e: OpenBikeFrameTimeoutException) {
            assertTrue(e.message!!, e.message!!.contains("has not named itself"))
        }
        // Polled until the deadline, rather than one fixed timeout per read.
        assertEquals(12_000L, now)
    }

    @Test
    fun silenceOfAnIdentifiedClientIsPolledButNeverTimesOut() {
        // Four hours of silence from a client that already named itself. Only the peer closing the
        // socket ends the wait; MyWhoosh may send nothing between commands.
        var now = 0L
        var polls = 0
        val timeouts = mutableListOf<Int>()
        val source = object : OpenBikeByteSource {
            override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
                timeouts += timeoutMs
                now += 60_000L
                return if (++polls <= 240) 0 else -1
            }
        }
        val reader = OpenBikeFrameReader(source, { now }, frameTimeoutMs = 5_000L, idlePollMs = 60_000)

        try {
            reader.nextFrame(identifyDeadlineMs = null)
            fail("end of stream")
        } catch (_: EOFException) {
        }
        assertEquals(241, polls)
        assertTrue(timeouts.all { it == 60_000 })
    }

    private fun assertInvalid(source: FakeSource, checkMessage: (String) -> Unit) {
        try {
            OpenBikeFrameReader(source, { 0L }).nextFrame(null)
            fail("an invalid 0x04 frame must be rejected")
        } catch (e: OpenBikeProtocolException) {
            checkMessage(e.message!!)
        }
    }

    @Test
    fun heartbeatPacketIsStatusWithBatteryUnknown() {
        assertArrayEquals(bytes(0x02, 0xFF, 0x01), OpenBikeProtocol.heartbeatPacket())
    }

    @Test
    fun mDNSVersionIsOneBinaryByteInEitherForm() {
        assertArrayEquals(bytes(0x01), OpenBikeProtocol.MDNS_VERSION_TEXT.toByteArray(Charsets.UTF_8))
        assertEquals(0x01.toByte(), OpenBikeProtocol.MDNS_VERSION)
    }

    @Test
    fun buttonPacketsCarryTheUnsignedOpcode() {
        assertArrayEquals(bytes(0x01, 0x18, 0x01), OpenBikeProtocol.buttonPacket(MyWhooshAction.STEER_LEFT, pressed = true))
        assertArrayEquals(bytes(0x01, 0x50, 0x00), OpenBikeProtocol.buttonPacket(MyWhooshAction.USE_POWERUP, pressed = false))
    }

    @Test
    fun parseAppInfoDecodesAWholeFrameAndRejectsInvalidOnes() {
        assertEquals("MyWhoosh v5.7.0", OpenBikeProtocol.parseAppInfo(bytes(*MYWHOOSH)))
        assertNull(OpenBikeProtocol.parseAppInfo(bytes(0x04, 0x02, 0x08, 0x6D, 0x79, 0x77, 0x68, 0x6F, 0x6F, 0x73, 0x68, 0x00, 0x00)))
        assertNull(OpenBikeProtocol.parseAppInfo(bytes(0x04, 0x01, 33, 0x61, 0x00, 0x00)))
        assertNull(OpenBikeProtocol.parseAppInfo(bytes(0x04, 0x01, 0x08, 0x6D)))
        assertNull(OpenBikeProtocol.parseAppInfo(bytes(0x00)))
        assertNull(OpenBikeProtocol.parseAppInfo(ByteArray(0)))
    }
}
