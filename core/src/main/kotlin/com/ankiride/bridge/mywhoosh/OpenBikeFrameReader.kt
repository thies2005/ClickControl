package com.ankiride.bridge.mywhoosh

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.CharacterCodingException

/** A frame did not arrive in full before its deadline; see [OpenBikeProtocol.FRAME_TIMEOUT_MS]. */
class OpenBikeFrameTimeoutException(message: String) : IOException(message)

/**
 * A client sent an invalid frame. The lengths it declared cannot be trusted, so the byte stream
 * cannot be resynchronized and the connection has to be closed.
 */
class OpenBikeProtocolException(message: String) : IOException(message)

/** One frame read from a client. */
sealed class OpenBikeInboundFrame {
    /** `0x00`: MyWhoosh's keepalive; it carries no payload and is not an identification. */
    object Keepalive : OpenBikeInboundFrame()

    /** `0x04`: the application a client says it is, and the buttons it can act on. */
    data class AppInfo(val info: OpenBikeAppInfo) : OpenBikeInboundFrame()

    /** `0x03`: haptic feedback with a fixed 3-byte payload that is consumed but not interpreted. */
    class Haptic(val payload: ByteArray) : OpenBikeInboundFrame()

    /** Any other type byte. The protocol has no frame length, so it is logged and skipped. */
    data class Unknown(val type: Int) : OpenBikeInboundFrame()
}

/**
 * A byte source whose reads give up after a timeout, so that a frame deadline can be enforced on
 * every single read. [read] returns 0 when nothing arrived within [timeoutMs] and -1 at the end of
 * the stream.
 */
interface OpenBikeByteSource {
    fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int
}

/** [OpenBikeByteSource] over a socket's input stream; the timeout is applied to the socket before each read. */
class SocketOpenBikeByteSource(private val socket: Socket) : OpenBikeByteSource {
    private val input: InputStream = socket.getInputStream()

    override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        socket.soTimeout = timeoutMs
        return try {
            input.read(buffer, offset, length)
        } catch (_: SocketTimeoutException) {
            0
        }
    }
}

/**
 * Reads OpenBikeControl frames byte-exactly from a client stream. A `read()` may deliver anything
 * from a single byte to several frames, so each frame is assembled from as many reads as it takes
 * and consumes exactly the bytes the protocol says it has.
 *
 * Frame layout and validation are adapted from `Shifter.client` in benoitzelsmann/swift-click at
 * e517a2dc28b7a6a2ba568389f2964a8e3ccee5a9 (GPL-3.0).
 */
class OpenBikeFrameReader(
    private val source: OpenBikeByteSource,
    private val clockMs: () -> Long,
    private val frameTimeoutMs: Long = OpenBikeProtocol.FRAME_TIMEOUT_MS,
    private val idlePollMs: Int = OpenBikeProtocol.CLIENT_SO_TIMEOUT_MS
) {
    private val typeByte = ByteArray(1)

    /**
     * Waits for the next frame.
     *
     * [identifyDeadlineMs] (monotonic milliseconds) bounds the wait for the type byte while the
     * client has not named itself yet. Null waits for as long as the client stays connected, which
     * is what an identified client gets: MyWhoosh may send nothing between commands, so its silence
     * is polled every [idlePollMs] but never treated as a disconnect.
     *
     * The rest of a frame must arrive by a deadline that starts when its type byte comes in, not on
     * every read, so a slow trickle of a partial frame still gives up [frameTimeoutMs] after that
     * first byte rather than being reset by each byte.
     *
     * @throws EOFException the client closed the connection
     * @throws OpenBikeFrameTimeoutException the identify deadline or the frame deadline passed
     * @throws OpenBikeProtocolException an invalid 0x04 frame
     */
    fun nextFrame(identifyDeadlineMs: Long?): OpenBikeInboundFrame {
        readFully(typeByte, 0, 1, identifyDeadlineMs, NO_IDENTIFY_MESSAGE)
        val frameDeadlineMs = clockMs() + frameTimeoutMs
        val type = typeByte[0].toInt() and 0xFF
        val expired = "frame 0x%02X incomplete %d ms after its first byte".format(type, frameTimeoutMs)
        return when (type) {
            0x00 -> OpenBikeInboundFrame.Keepalive
            OpenBikeProtocol.MSG_APP_INFO.toInt() and 0xFF -> readAppInfo(frameDeadlineMs, expired)
            OpenBikeProtocol.MSG_HAPTIC_FEEDBACK.toInt() and 0xFF -> {
                val payload = ByteArray(HAPTIC_PAYLOAD_LENGTH)
                readFully(payload, 0, HAPTIC_PAYLOAD_LENGTH, frameDeadlineMs, expired)
                OpenBikeInboundFrame.Haptic(payload)
            }
            else -> OpenBikeInboundFrame.Unknown(type)
        }
    }

    private fun readAppInfo(deadlineMs: Long, expired: String): OpenBikeInboundFrame.AppInfo {
        val header = ByteArray(2)
        readFully(header, 0, header.size, deadlineMs, expired)
        val version = header[0].toInt() and 0xFF
        val appIdLength = header[1].toInt() and 0xFF
        if (version != OpenBikeProtocol.APP_INFO_VERSION || appIdLength > OpenBikeProtocol.MAX_APP_TEXT_LENGTH) {
            throw OpenBikeProtocolException(
                "invalid application information (version=$version, app id length=$appIdLength)"
            )
        }
        val appIdAsSent = readText(appIdLength, deadlineMs, "application id", expired)
        val versionLength = readFully(1, deadlineMs, expired)[0].toInt() and 0xFF
        if (versionLength > OpenBikeProtocol.MAX_APP_TEXT_LENGTH) {
            throw OpenBikeProtocolException("application version too long ($versionLength)")
        }
        val appVersion = readText(versionLength, deadlineMs, "application version", expired)
        val buttonCount = readFully(1, deadlineMs, expired)[0].toInt() and 0xFF
        val buttons = readFully(buttonCount, deadlineMs, expired).map { it.toInt() and 0xFF }.toSet()
        val info = OpenBikeAppInfo(
            appId = appIdAsSent.lowercase(),
            appVersion = appVersion,
            buttons = buttons,
            appIdAsSent = appIdAsSent
        )
        return OpenBikeInboundFrame.AppInfo(info)
    }

    private fun readText(length: Int, deadlineMs: Long, what: String, expired: String): String {
        val bytes = readFully(length, deadlineMs, expired)
        return try {
            OpenBikeProtocol.decodeStrictUtf8(bytes)
        } catch (_: CharacterCodingException) {
            throw OpenBikeProtocolException("$what is not valid UTF-8")
        }
    }

    private fun readFully(length: Int, deadlineMs: Long, expired: String): ByteArray {
        val bytes = ByteArray(length)
        readFully(bytes, 0, length, deadlineMs, expired)
        return bytes
    }

    /**
     * Fills [buffer] from [offset] to [offset] + [length] before [deadlineMs], or keeps polling
     * every [idlePollMs] when the deadline is null, for a client that may stay silent.
     */
    private fun readFully(buffer: ByteArray, offset: Int, length: Int, deadlineMs: Long?, expired: String) {
        var filled = 0
        while (filled < length) {
            val timeoutMs: Int
            if (deadlineMs == null) {
                timeoutMs = idlePollMs
            } else {
                val remaining = deadlineMs - clockMs()
                if (remaining <= 0L) throw OpenBikeFrameTimeoutException(expired)
                // Round up, and never to zero: a zero socket timeout blocks forever.
                timeoutMs = Math.ceil(remaining.toDouble()).toInt().coerceAtLeast(1)
            }
            val count = source.read(buffer, offset + filled, length - filled, timeoutMs)
            if (count < 0) throw EOFException("the client closed the connection")
            // Zero means the read timed out: loop and check the deadline again.
            filled += count
        }
    }

    private companion object {
        const val HAPTIC_PAYLOAD_LENGTH = 3
        const val NO_IDENTIFY_MESSAGE = "no frame from a client that has not named itself within the identify timeout"
    }
}
