package com.ankiride.bridge.mywhoosh

import com.ankiride.bridge.core.DiagnosticLogger
import com.ankiride.bridge.core.LogCategory
import com.ankiride.bridge.core.MyWhooshAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeNoException
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Runs the shared OpenBikeControl server against real sockets on loopback. Desktop and Android
 * only wrap this engine, so its behaviour is pinned down here once.
 */
class OpenBikeControlServerTest {

    /** Loopback sockets block; a regression must fail, not hang the build. */
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private class RecordingPublisher : OpenBikePortPublisher {
        val published = mutableListOf<Int>()
        var unpublished = 0

        override fun publish(port: Int) {
            published += port
        }

        override fun unpublish() {
            unpublished++
        }
    }

    private companion object {
        const val READ_TIMEOUT_MS = 5_000
        const val SETTLE_TIMEOUT_MS = 5_000L
        val HEARTBEAT = bytes(0x02, 0xFF, 0x01)
        val SHIFT_UP = bytes(0x01, 0x01, 0x01, 0x01, 0x01, 0x00)
        val SHIFT_DOWN = bytes(0x01, 0x02, 0x01, 0x01, 0x02, 0x00)
        val STEER_LEFT = bytes(0x01, 0x18, 0x01, 0x01, 0x18, 0x00)

        fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

        fun appInfo(appId: String = "mywhoosh", version: String = "5.7.0", vararg buttons: Int): ByteArray {
            val id = appId.toByteArray(Charsets.UTF_8)
            val ver = version.toByteArray(Charsets.UTF_8)
            return byteArrayOf(
                0x04, 0x01, id.size.toByte(), *id, ver.size.toByte(), *ver,
                buttons.size.toByte(), *buttons.map { it.toByte() }.toByteArray()
            )
        }
    }

    private lateinit var scope: CoroutineScope
    private val servers = mutableListOf<OpenBikeControlServer>()
    private val sockets = mutableListOf<Socket>()
    private val publishers = mutableListOf<RecordingPublisher>()

    @Before
    fun setUp() {
        DiagnosticLogger.clear()
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    }

    @After
    fun tearDown() {
        sockets.forEach { runCatching { it.close() } }
        servers.forEach { it.stopServer() }
        scope.cancel()
    }

    private fun newServer(
        options: OpenBikeServerOptions = OpenBikeServerOptions(),
        clockMs: () -> Long = OpenBikeProtocol::monotonicNowMs
    ): Pair<OpenBikeControlServer, RecordingPublisher> {
        val publisher = RecordingPublisher().also { publishers += it }
        val server = OpenBikeControlServer(scope, publisher, "ClickControl-Test", options, clockMs).also { servers += it }
        return server to publisher
    }

    /** Waits until the server has bound the port it was asked for. */
    private suspend fun awaitBound(server: OpenBikeControlServer): Int {
        var bound = server.boundPort()
        val deadline = System.currentTimeMillis() + SETTLE_TIMEOUT_MS
        while (bound == null && System.currentTimeMillis() < deadline) {
            delay(10L)
            bound = server.boundPort()
        }
        return bound ?: error("the server did not bind a port: ${server.lastServerErrorFlow.value}")
    }

    /** Starts on a free port, for loopback only, and gives that port once it is bound. */
    private suspend fun startOnFreePort(server: OpenBikeControlServer, port: Int = 0): Int {
        assertTrue(server.startServer(port, bindLocalhostOnly = true))
        return awaitBound(server)
    }

    /**
     * Waits for a condition. Where several things are asserted about the clients afterwards, it
     * waits for a flow: those are the last to be written when a client comes or goes, unlike the
     * lock-free [OpenBikeControlServer.connectedClientCount], which may already have moved on.
     */
    private suspend fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + SETTLE_TIMEOUT_MS
        while (!condition() && System.currentTimeMillis() < deadline) {
            delay(10L)
        }
        assertTrue("timed out waiting for $what", condition())
    }

    private fun connect(port: Int, fromAddress: String? = null): Socket {
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.soTimeout = READ_TIMEOUT_MS
        if (fromAddress != null) socket.bind(InetSocketAddress(InetAddress.getByName(fromAddress), 0))
        socket.connect(InetSocketAddress("127.0.0.1", port))
        sockets += socket
        return socket
    }

    /** Connects from 127.0.0.2, to play a second device. Skips where that address cannot be bound. */
    private fun connectAsAnotherDevice(port: Int): Socket {
        try {
            return connect(port, fromAddress = "127.0.0.2")
        } catch (e: IOException) {
            assumeNoException("a second loopback address is needed to play a second device", e)
            throw e
        }
    }

    private fun readExact(input: InputStream, length: Int): ByteArray {
        val buffer = ByteArray(length)
        var total = 0
        while (total < length) {
            val read = input.read(buffer, total, length - total)
            if (read < 0) throw IOException("the server closed the connection after $total of $length bytes")
            total += read
        }
        return buffer
    }

    /** The server closes the socket, and sends nothing more on it before it does. */
    private fun assertClosedByServer(input: InputStream) {
        val extra = input.read()
        if (extra >= 0) fail("the server sent 0x%02X where the socket should have been closed".format(extra))
    }

    private fun identify(socket: Socket, appId: String = "mywhoosh", version: String = "5.7.0", vararg buttons: Int) {
        socket.getOutputStream().apply {
            write(appInfo(appId, version, *buttons))
            flush()
        }
    }

    /** One byte per write, as a client that fragments everything would send. */
    private suspend fun writeByteByByte(socket: Socket, frame: ByteArray) {
        val output = socket.getOutputStream()
        for (value in frame) {
            output.write(value.toInt())
            output.flush()
            delay(2L)
        }
    }

    private fun myWhooshLog(): List<String> =
        DiagnosticLogger.logs.value.filter { it.category == LogCategory.MYWHOOSH }.map { it.message }

    private fun myWhooshClients(server: OpenBikeControlServer): List<OpenBikeClientSnapshot> =
        server.connectedClients().filter { it.appId == "mywhoosh" }

    @Test
    fun greetingIsTheHeartbeatAndOnlyANamedMyWhooshClientIsSentCommands() = runBlocking {
        val (server, publisher) = newServer()
        val port = startOnFreePort(server)
        assertTrue("localhost-only bind must not publish over mDNS", publisher.published.isEmpty())
        assertTrue(server.isServerRunningFlow.value)
        // It asked for any free port, and that is still what it asked for after the bind.
        assertEquals(0, server.requestedPort())
        assertFalse(server.hasConnectedClients())
        assertEquals(0, server.connectedClientCountFlow.value)
        assertEquals(0, server.connectedClientCount())

        val socket = connect(port)
        val input = socket.getInputStream()
        assertArrayEquals(HEARTBEAT, readExact(input, 3))

        awaitTrue("the client to be counted") { server.connectedClientCountFlow.value == 1 }
        assertTrue(server.hasConnectedClients())
        assertFalse(server.hasMyWhooshClient())
        assertNull(server.supports(0x01))
        // A socket that has not named itself gets nothing, whoever it is.
        assertFalse(server.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP))
        assertNull(server.connectedAppInfo.value)

        identify(socket, appId = "MyWhoosh", version = "3.4.1")
        awaitTrue("MyWhoosh to be recognised by the name it sent") { server.connectedAppInfo.value == "MyWhoosh v3.4.1" }
        assertTrue(server.hasMyWhooshClient())
        // No button list: taken to support everything.
        assertTrue(server.supports(0x19) == true)
        assertTrue(server.supports(MyWhooshAction.STEER_RIGHT) == true)

        assertTrue(server.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP))
        assertArrayEquals(SHIFT_UP, readExact(input, 6))

        val client = server.connectedClients().single()
        assertEquals("mywhoosh", client.appId)
        assertEquals("3.4.1", client.appVersion)
        assertEquals("127.0.0.1", client.peerHost)
        assertTrue("accepted sockets use SO_KEEPALIVE", client.keepAlive)

        socket.close()
        awaitTrue("the client to be forgotten") { server.connectedClientCountFlow.value == 0 }
        assertFalse(server.hasConnectedClients())
        assertFalse(server.hasMyWhooshClient())
        assertNull(server.connectedAppInfo.value)
    }

    @Test
    fun commandsGoToMyWhooshOnlyNeverToAnotherAppOnTheSameServer() = runBlocking {
        val (server, _) = newServer()
        val port = startOnFreePort(server)

        val tools = connect(port)
        readExact(tools.getInputStream(), 3)
        identify(tools, appId = "tools", version = "1")
        awaitTrue("tools to be named") { server.connectedAppInfo.value == "tools v1" }
        val game = connect(port)
        readExact(game.getInputStream(), 3)
        identify(game)
        awaitTrue("MyWhoosh to be recognised") { server.hasMyWhooshClient() }

        assertTrue(server.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP))
        assertArrayEquals(SHIFT_UP, readExact(game.getInputStream(), 6))

        // Everything the other app ever received, from after its greeting to the end: nothing.
        server.stopServer()
        assertEquals(-1, tools.getInputStream().read())
        assertClosedByServer(game.getInputStream())
    }

    @Test
    fun streamIsReadByteExactWhetherFramesArriveOneByteAtATimeOrCoalesced() = runBlocking {
        val (server, _) = newServer()
        val port = startOnFreePort(server)
        val socket = connect(port)
        val input = socket.getInputStream()
        readExact(input, 3)

        // Extreme fragmentation: a keepalive, then an identification whose bytes trickle in one by one.
        writeByteByByte(socket, bytes(0x00))
        writeByteByByte(socket, appInfo("mywhoosh", "5.7.0", 0x01))
        awaitTrue("the fragmented identification") { server.hasMyWhooshClient() }
        assertTrue(server.supports(0x01) == true)
        assertTrue(server.supports(0x18) == false)

        // All at once: keepalive, a 3-byte haptic echo, an unknown type and a keepalive, then a
        // second identification with a different button list and another keepalive. The list can
        // only change if the reader consumed exactly the 3 haptic bytes and the single unknown byte.
        val coalesced = bytes(0x00, 0x03, 0xAA, 0xBB, 0xCC, 0x7F, 0x00) + appInfo("mywhoosh", "9.9", 0x01, 0x18) + bytes(0x00)
        socket.getOutputStream().apply {
            write(coalesced)
            flush()
        }
        awaitTrue("the second identification") { server.connectedAppInfo.value == "mywhoosh v9.9" }
        assertTrue(server.supports(0x18) == true)
        assertTrue("an unknown byte must not end the session", server.hasMyWhooshClient())
        assertTrue(myWhooshLog().any { it.contains("Unknown MyWhoosh message type 0x7F from 127.0.0.1 ignored") })

        // Still in sync: the next command is the very next bytes the client reads.
        assertTrue(server.sendAction("127.0.0.1", port, MyWhooshAction.STEER_LEFT))
        assertArrayEquals(STEER_LEFT, readExact(input, 6))
    }

    @Test
    fun invalidApplicationInformationClosesTheClient() = runBlocking {
        val (server, _) = newServer()
        val port = startOnFreePort(server)

        val badFrames = listOf(
            "version 2" to bytes(0x04, 0x02, 0x08, 0x6D, 0x79, 0x77, 0x68, 0x6F, 0x6F, 0x73, 0x68, 0x00, 0x00),
            "33-byte app id" to bytes(0x04, 0x01, 33, *IntArray(33) { 0x61 }),
            "33-byte version" to bytes(0x04, 0x01, 0x01, 0x61, 33, *IntArray(33) { 0x31 }),
            "malformed UTF-8" to bytes(0x04, 0x01, 0x02, 0xC3, 0x28, 0x00, 0x00)
        )
        for ((what, frame) in badFrames) {
            val socket = connect(port)
            val input = socket.getInputStream()
            readExact(input, 3)
            socket.getOutputStream().apply {
                write(frame)
                flush()
            }

            assertClosedByServer(input)
            awaitTrue("the client to be forgotten") { server.connectedClientCountFlow.value == 0 }
            assertFalse("a $what frame must never count as an identification", server.hasMyWhooshClient())
            assertNull(server.connectedAppInfo.value)
        }
        assertTrue(myWhooshLog().any { it.contains("MyWhoosh client 127.0.0.1 closed: invalid application information (version=2") })
        assertTrue(myWhooshLog().any { it.contains("app id length=33") })
        assertTrue(myWhooshLog().any { it.contains("application version too long (33)") })
        assertTrue(myWhooshLog().any { it.contains("not valid UTF-8") })
        // The server itself is unharmed and keeps accepting clients.
        val good = connect(port)
        readExact(good.getInputStream(), 3)
        identify(good)
        awaitTrue("MyWhoosh to be recognised") { server.hasMyWhooshClient() }
    }

    @Test
    fun clientThatNeverNamesItselfIsClosedEvenWhenItSendsKeepalives() = runBlocking {
        val (server, _) = newServer(OpenBikeServerOptions(identifyTimeoutMs = 300L))
        val port = startOnFreePort(server)

        val silent = connect(port)
        val input = silent.getInputStream()
        readExact(input, 3)
        repeat(3) {
            silent.getOutputStream().apply {
                write(0x00)
                flush()
            }
            delay(40L)
        }
        // Keepalives alone do not count as naming itself.
        assertClosedByServer(input)
        awaitTrue("the client to be forgotten") { server.connectedClientCountFlow.value == 0 }
        assertNull(server.supports(0x01))
        awaitTrue("the identify timeout disconnect to be logged") {
            myWhooshLog().any { it.contains("has not named itself within the identify timeout") }
        }
    }

    @Test
    fun namedClientIsKeptHoweverLongItStaysSilent() = runBlocking {
        val (server, _) = newServer(OpenBikeServerOptions(identifyTimeoutMs = 300L))
        val port = startOnFreePort(server)

        val quiet = connect(port)
        val input = quiet.getInputStream()
        readExact(input, 3)
        identify(quiet)
        awaitTrue("MyWhoosh to be recognised") { server.hasMyWhooshClient() }
        // Far past the identify timeout, with nothing sent in between: MyWhoosh may well do that.
        delay(800L)
        assertTrue("a named client must not be dropped for staying silent", server.hasMyWhooshClient())

        assertTrue(server.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP))
        assertArrayEquals(SHIFT_UP, readExact(input, 6))
    }

    @Test
    fun partialFrameIsGivenUpOnAfterTheFrameTimeout() = runBlocking {
        val (server, _) = newServer(OpenBikeServerOptions(frameTimeoutMs = 300L))
        val port = startOnFreePort(server)

        val socket = connect(port)
        val input = socket.getInputStream()
        readExact(input, 3)
        // `04 01`: an identification that starts and never finishes.
        socket.getOutputStream().apply {
            write(bytes(0x04, 0x01))
            flush()
        }

        assertClosedByServer(input)
        awaitTrue("the client to be forgotten") { server.connectedClientCountFlow.value == 0 }
        assertTrue(myWhooshLog().any { it.contains("frame 0x04 incomplete 300 ms after its first byte") })
    }

    @Test
    fun fullServerMakesRoomByClosingTheOldestClientThatIsNotMyWhoosh() = runBlocking {
        val (server, _) = newServer(OpenBikeServerOptions(maxClients = 2))
        val port = startOnFreePort(server)

        val tools = connect(port)
        val toolsInput = tools.getInputStream()
        readExact(toolsInput, 3)
        identify(tools, appId = "tools", version = "1")
        awaitTrue("tools to be named") { server.connectedAppInfo.value == "tools v1" }

        val game = connect(port)
        val gameInput = game.getInputStream()
        readExact(gameInput, 3)
        identify(game)
        awaitTrue("MyWhoosh to be recognised") { server.hasMyWhooshClient() }
        assertEquals(2, server.connectedClientCount())

        // Full: the newcomer is admitted and takes the slot of the oldest client that is not MyWhoosh.
        val newcomer = connect(port)
        val newcomerInput = newcomer.getInputStream()
        assertArrayEquals(HEARTBEAT, readExact(newcomerInput, 3))
        assertClosedByServer(toolsInput)
        awaitTrue("the count to settle at two") { server.connectedClientCount() == 2 }
        assertEquals(1, myWhooshClients(server).size)
        assertTrue(server.supports(0x01) == true)

        // Still full. The oldest one that is not MyWhoosh is now the unnamed newcomer.
        val last = connect(port)
        assertArrayEquals(HEARTBEAT, readExact(last.getInputStream(), 3))
        assertClosedByServer(newcomerInput)
        awaitTrue("the count to settle at two") { server.connectedClientCount() == 2 }
        assertTrue(server.hasMyWhooshClient())

        // MyWhoosh kept its place the whole time.
        assertTrue(server.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP))
        assertArrayEquals(SHIFT_UP, readExact(gameInput, 6))
        assertTrue(myWhooshLog().any { it.contains("Too many clients: closing the oldest one that is not MyWhoosh") })
    }

    @Test
    fun newcomerIsRefusedWhenEverySlotIsMyWhoosh() = runBlocking {
        val (server, _) = newServer(OpenBikeServerOptions(maxClients = 2))
        val port = startOnFreePort(server)

        val game = connect(port)
        readExact(game.getInputStream(), 3)
        identify(game)
        awaitTrue("MyWhoosh to be recognised") { server.hasMyWhooshClient() }

        // A second device that also calls itself MyWhoosh is kept: it is not the game's device.
        val otherGame = connectAsAnotherDevice(port)
        readExact(otherGame.getInputStream(), 3)
        identify(otherGame)
        awaitTrue("both MyWhoosh clients") { myWhooshClients(server).size == 2 }

        // Nothing to make room with: closed without even the status packet.
        val refused = connect(port)
        assertClosedByServer(refused.getInputStream())
        assertEquals(2, server.connectedClientCount())
        assertTrue(server.hasMyWhooshClient())
        assertTrue(myWhooshLog().any { it.contains("Connection refused from 127.0.0.1: too many clients (2)") })
    }

    @Test
    fun sameDeviceMyWhooshReconnectReplacesItsStaleSocket() = runBlocking {
        val (server, _) = newServer()
        val port = startOnFreePort(server)

        val stale = connect(port)
        val staleInput = stale.getInputStream()
        readExact(staleInput, 3)
        identify(stale)
        awaitTrue("MyWhoosh to be recognised") { server.hasMyWhooshClient() }

        val fresh = connect(port)
        val freshInput = fresh.getInputStream()
        readExact(freshInput, 3)
        identify(fresh, version = "5.7.1")

        // The old socket is closed, the new one is the one and only MyWhoosh.
        assertClosedByServer(staleInput)
        awaitTrue("the count to settle at one") { server.connectedClientCount() == 1 }
        assertEquals("mywhoosh v5.7.1", server.connectedAppInfo.value)
        assertTrue(server.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP))
        assertArrayEquals(SHIFT_UP, readExact(freshInput, 6))
        assertTrue(myWhooshLog().any { it.contains("replaced by a new MyWhoosh connection from 127.0.0.1") })
    }

    @Test
    fun anotherDeviceNamingItselfMyWhooshCannotDisconnectTheGame() = runBlocking {
        val (server, _) = newServer()
        val port = startOnFreePort(server)

        val game = connect(port)
        val gameInput = game.getInputStream()
        readExact(gameInput, 3)
        identify(game)
        awaitTrue("MyWhoosh to be recognised") { server.hasMyWhooshClient() }

        val otherDevice = connectAsAnotherDevice(port)
        val otherInput = otherDevice.getInputStream()
        readExact(otherInput, 3)
        identify(otherDevice)
        awaitTrue("both MyWhoosh clients") { myWhooshClients(server).size == 2 }
        assertEquals(listOf("127.0.0.1", "127.0.0.2"), myWhooshClients(server).map { it.peerHost }.sorted())

        // Both are MyWhoosh from different devices: both stay, and both get the command.
        assertTrue(server.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP))
        assertArrayEquals(SHIFT_UP, readExact(gameInput, 6))
        assertArrayEquals(SHIFT_UP, readExact(otherInput, 6))
        assertFalse(myWhooshLog().any { it.contains("replaced by a new MyWhoosh connection") })
    }

    @Test
    fun supportsFollowsTheButtonsMyWhooshAdvertised() = runBlocking {
        val (server, _) = newServer()
        val port = startOnFreePort(server)

        // No MyWhoosh client at all: unknown.
        assertNull(server.supports(0x01))
        val tools = connect(port)
        readExact(tools.getInputStream(), 3)
        identify(tools, appId = "tools")
        awaitTrue("tools to be named") { server.connectedAppInfo.value != null }
        assertNull("another app does not make it MyWhoosh", server.supports(0x01))

        val game = connect(port)
        readExact(game.getInputStream(), 3)
        // An empty list: MyWhoosh did not restrict itself, so everything is supported.
        identify(game)
        awaitTrue("MyWhoosh to be recognised") { server.supports(0x01) == true }
        for (opcode in intArrayOf(0x01, 0x02, 0x18, 0x19, 0x50)) {
            assertTrue("0x%02X".format(opcode), server.supports(opcode) == true)
        }

        // A subset list: exactly what is on it.
        identify(game, buttons = intArrayOf(0x01, 0x18))
        awaitTrue("the button list to be taken over") { server.supports(0x02) == false }
        assertTrue(server.supports(0x01) == true)
        assertTrue(server.supports(0x18) == true)
        assertTrue(server.supports(0x02) == false)
        assertTrue(server.supports(0x19) == false)
        assertEquals(setOf(0x01, 0x18), myWhooshClients(server).single().buttons)

        // Back to an empty list: everything is allowed again.
        identify(game)
        awaitTrue("the restriction to lift") { server.supports(0x02) == true }

        game.close()
        awaitTrue("the client to be forgotten") { server.connectedClientCount() == 1 }
        assertNull(server.supports(0x01))
    }

    @Test
    fun unsupportedCommandIsNeitherSentNorSilent() = runBlocking {
        val (server, _) = newServer()
        val port = startOnFreePort(server)

        val game = connect(port)
        val input = game.getInputStream()
        readExact(input, 3)
        identify(game, buttons = intArrayOf(0x01))
        awaitTrue("MyWhoosh to be recognised") { server.supports(0x01) == true }

        assertTrue(server.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP))
        assertArrayEquals(SHIFT_UP, readExact(input, 6))

        // Not advertised: not sent, and said so.
        assertFalse(server.sendAction("127.0.0.1", port, MyWhooshAction.STEER_LEFT))
        val error = server.lastServerErrorFlow.value
        assertTrue(error.orEmpty(), error.orEmpty().contains("The connected MyWhoosh (5.7.0) does not support command 0x18 (MyWhoosh: Steer Left)"))
        assertTrue(myWhooshLog().contains(error))

        // Nothing was written for it: the next command is the very next bytes on the socket.
        assertTrue(server.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP))
        assertArrayEquals(SHIFT_UP, readExact(input, 6))
        assertNull("a successful command clears the last error", server.lastServerErrorFlow.value)
    }

    @Test
    fun commandGoesToEveryMyWhooshClientThatAdvertisesItAndToNoOther() = runBlocking {
        val (server, _) = newServer()
        val port = startOnFreePort(server)

        val game = connect(port)
        val gameInput = game.getInputStream()
        readExact(gameInput, 3)
        identify(game, buttons = intArrayOf(0x01))
        val otherDevice = connectAsAnotherDevice(port)
        val otherInput = otherDevice.getInputStream()
        readExact(otherInput, 3)
        identify(otherDevice, buttons = intArrayOf(0x01, 0x18))
        awaitTrue("both MyWhoosh clients") { myWhooshClients(server).size == 2 }

        assertTrue(server.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP))
        assertArrayEquals(SHIFT_UP, readExact(gameInput, 6))
        assertArrayEquals(SHIFT_UP, readExact(otherInput, 6))

        // Only the client that advertised steering gets the steering command.
        assertTrue(server.sendAction("127.0.0.1", port, MyWhooshAction.STEER_LEFT))
        assertArrayEquals(STEER_LEFT, readExact(otherInput, 6))
        assertTrue(server.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP))
        assertArrayEquals("the other client got nothing in between", SHIFT_UP, readExact(gameInput, 6))
    }

    @Test
    fun rapidPressesOfTheSameButtonTakeTurnsAndNoneIsDropped() = runBlocking {
        val (server, _) = newServer()
        val port = startOnFreePort(server)

        val game = connect(port)
        val input = game.getInputStream()
        readExact(input, 3)
        identify(game)
        awaitTrue("MyWhoosh to be recognised") { server.hasMyWhooshClient() }

        // All at once, and none is lost or cut into by another: each is a whole press-release pair.
        val results = (1..4).map { async(Dispatchers.IO) { server.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP) } }.awaitAll()
        assertEquals(listOf(true, true, true, true), results)
        assertArrayEquals(SHIFT_UP + SHIFT_UP + SHIFT_UP + SHIFT_UP, readExact(input, 24))
        assertNull(server.lastServerErrorFlow.value)
    }

    /**
     * A shift is sent with a very long hold, so that the button stays busy until the test ends it.
     * Returns the coroutine and the press packet the client was sent.
     */
    private suspend fun CoroutineScope.holdAShift(server: OpenBikeControlServer, port: Int, input: InputStream) =
        async(Dispatchers.IO) { server.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP) }.also {
            assertArrayEquals(bytes(0x01, 0x01, 0x01), readExact(input, 3))
        }

    /**
     * Sends [action] and checks that [input] gets exactly its press and its release, without
     * waiting out the whole hold: the command is cancelled once the press is on the wire.
     */
    private suspend fun CoroutineScope.assertNextCommandIs(
        server: OpenBikeControlServer,
        port: Int,
        input: InputStream,
        action: MyWhooshAction
    ) {
        val sent = async(Dispatchers.IO) { server.sendAction("127.0.0.1", port, action) }
        val opcode = action.openBikeOpcode.toInt()
        assertArrayEquals(bytes(0x01, opcode, 0x01), readExact(input, 3))
        sent.cancel()
        sent.join()
        // A cancelled command still releases its button, and nothing else was put on the wire.
        assertArrayEquals(bytes(0x01, opcode, 0x00), readExact(input, 3))
    }

    @Test
    fun commandQueuedBeforeAReconnectionIsDiscarded() = runBlocking {
        val (server, _) = newServer(OpenBikeServerOptions(pressHoldMs = 60_000L))
        val port = startOnFreePort(server)

        val stale = connect(port)
        val staleInput = stale.getInputStream()
        readExact(staleInput, 3)
        identify(stale)
        awaitTrue("MyWhoosh to be recognised") { server.hasMyWhooshClient() }

        // A shift is in flight, holding its button, and a second one queues behind it.
        val holding = holdAShift(server, port, staleInput)
        val queued = async(start = CoroutineStart.UNDISPATCHED) {
            server.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP)
        }

        // MyWhoosh restarts on the same device while the second shift is still waiting.
        val fresh = connect(port)
        val freshInput = fresh.getInputStream()
        readExact(freshInput, 3)
        identify(fresh)
        assertClosedByServer(staleInput)
        awaitTrue("the new connection to be the only client") { server.connectedClientCount() == 1 }

        holding.cancel()
        holding.join()
        assertFalse("a command queued before the reconnection must not be fired at the new session", queued.await())
        val error = server.lastServerErrorFlow.value
        assertTrue(error.orEmpty(), error.orEmpty().contains("Command 0x01 (SHIFT_UP) was discarded after a reconnection"))
        assertTrue(myWhooshLog().contains(error))

        // The new session got nothing: the next command it sees is the next one sent.
        assertNextCommandIs(server, port, freshInput, MyWhooshAction.SHIFT_DOWN)
    }

    @Test
    fun commandThatWaitedLongerThanFiveSecondsIsDiscarded() = runBlocking {
        var now = 0L
        val (server, _) = newServer(OpenBikeServerOptions(pressHoldMs = 60_000L), clockMs = { now })
        val port = startOnFreePort(server)

        val game = connect(port)
        val input = game.getInputStream()
        readExact(input, 3)
        identify(game)
        awaitTrue("MyWhoosh to be recognised") { server.hasMyWhooshClient() }

        val holding = holdAShift(server, port, input)
        val queued = async(start = CoroutineStart.UNDISPATCHED) {
            server.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP)
        }

        // The clock runs on while the command waits for its button; MyWhoosh never went away.
        now += OpenBikeProtocol.COMMAND_MAX_AGE_MS + 1
        holding.cancel()
        holding.join()
        // The first shift still released its button; the one that waited behind it is dropped.
        assertArrayEquals(bytes(0x01, 0x01, 0x00), readExact(input, 3))
        assertFalse("a command that waited over five seconds must be discarded", queued.await())
        val error = server.lastServerErrorFlow.value
        assertTrue(error.orEmpty(), error.orEmpty().contains("Command 0x01 (SHIFT_UP) was discarded after waiting 5001 ms"))
        assertFalse(error.orEmpty(), error.orEmpty().contains("reconnection"))
        assertTrue(myWhooshLog().contains(error))

        assertNextCommandIs(server, port, input, MyWhooshAction.SHIFT_DOWN)
    }

    @Test
    fun commandQueuedBrieflyBehindItsButtonIsStillSent() = runBlocking {
        var now = 0L
        val (server, _) = newServer(OpenBikeServerOptions(pressHoldMs = 400L), clockMs = { now })
        val port = startOnFreePort(server)

        val game = connect(port)
        val input = game.getInputStream()
        readExact(input, 3)
        identify(game)
        awaitTrue("MyWhoosh to be recognised") { server.hasMyWhooshClient() }

        val holding = holdAShift(server, port, input)
        val queued = async(start = CoroutineStart.UNDISPATCHED) {
            server.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP)
        }
        // Under the limit: a wait alone is no reason to drop a command.
        now += OpenBikeProtocol.COMMAND_MAX_AGE_MS - 1
        holding.cancel()
        holding.join()
        // The first command releases as it is cancelled, then the second goes out in full.
        assertArrayEquals(bytes(0x01, 0x01, 0x00), readExact(input, 3))
        assertTrue(queued.await())
        assertArrayEquals(SHIFT_UP, readExact(input, 6))
        assertNull(server.lastServerErrorFlow.value)
    }

    @Test
    fun heartbeatIsRepeatedWhileAClientStaysConnected() = runBlocking {
        val (server, _) = newServer(OpenBikeServerOptions(heartbeatIntervalMs = 150L))
        val port = startOnFreePort(server)

        val input = connect(port).getInputStream()
        assertArrayEquals("on connect", HEARTBEAT, readExact(input, 3))
        assertArrayEquals("on the first interval", HEARTBEAT, readExact(input, 3))
        assertArrayEquals("on the next interval", HEARTBEAT, readExact(input, 3))
    }

    @Test
    fun busyPortGivesWayToAFreePortAndThatIsThePortPublished() = runBlocking {
        val (server, publisher) = newServer()
        val game: Socket
        ServerSocket(0, 50, InetAddress.getByName("0.0.0.0")).use { busy ->
            assertTrue(server.startServer(busy.localPort, bindLocalhostOnly = false))
            val deadline = System.currentTimeMillis() + SETTLE_TIMEOUT_MS
            while (server.boundPort() == null && server.lastServerErrorFlow.value == null && System.currentTimeMillis() < deadline) {
                delay(10L)
            }
            val port = server.boundPort() ?: error("no fallback port: ${server.lastServerErrorFlow.value}")

            assertTrue(port > 0)
            assertNotEquals(busy.localPort, port)
            assertEquals("the port asked for stays on record", busy.localPort, server.requestedPort())
            assertEquals(port, server.boundPort())
            assertEquals(port, server.boundPortFlow.value)
            assertEquals("the port actually bound is the one published", listOf(port), publisher.published)
            assertNull("a fallback port is not an error", server.lastServerErrorFlow.value)
            assertTrue(myWhooshLog().any { it.contains("port ${busy.localPort} is already in use or reserved") && it.contains("listening on port $port instead") })
            // What the configuration sync asks: a fallback port is no reason to rebind again.
            assertFalse(!server.isServerRunningFlow.value || server.requestedPort() != busy.localPort)

            // And MyWhoosh can use that port straight away.
            game = connect(port)
            readExact(game.getInputStream(), 3)
            identify(game)
            awaitTrue("MyWhoosh to be recognised") { server.hasMyWhooshClient() }
            assertTrue(server.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP))
            assertArrayEquals(SHIFT_UP, readExact(game.getInputStream(), 6))
        }

        server.stopServer()
        assertEquals(1, publisher.unpublished)
        assertNull(server.boundPort())
        assertNull(server.requestedPort())
        assertFalse(server.isServerRunningFlow.value)
        assertEquals(0, server.connectedClientCount())
        assertClosedByServer(game.getInputStream())
    }

    @Test
    fun restartingOnTheSamePortBindsItAgainRatherThanCollidingWithTheClosingServer() = runBlocking {
        val (server, publisher) = newServer()
        val port = startOnFreePort(server)
        server.stopServer()

        repeat(5) {
            assertTrue("a stopped server takes a new start", server.startServer(port, bindLocalhostOnly = true))
            assertEquals(port, awaitBound(server))
            assertEquals("a restart must rebind the port it asked for, not fall back", port, server.requestedPort())
            assertTrue("localhost-only restart must not publish over mDNS", publisher.published.isEmpty())
            server.stopServer()
        }
    }

    @Test
    fun stopBeforeTheScheduledStartPreventsALateBind() {
        val scheduler = TestCoroutineScheduler()
        val pausedScope = CoroutineScope(StandardTestDispatcher(scheduler) + SupervisorJob())
        val publisher = RecordingPublisher().also { publishers += it }
        val server = OpenBikeControlServer(pausedScope, publisher, "ClickControl-Test").also { servers += it }

        repeat(3) {
            assertTrue(server.startServer(0, bindLocalhostOnly = true))
            assertFalse("a second start while one is pending does nothing", server.startServer(0, bindLocalhostOnly = true))
            server.stopServer()
            // Only now does the scope get to run the start that was scheduled before the stop.
            scheduler.advanceUntilIdle()
            assertNull(server.boundPort())
            assertNull(server.requestedPort())
            assertFalse(server.isServerRunningFlow.value)
            assertEquals(0, server.connectedClientCount())
        }
        assertTrue("nothing was ever published", publisher.published.isEmpty())
        pausedScope.cancel()
    }

    @Test
    fun sendActionRejectsPublicAddressesWithoutTouchingAClient() = runBlocking {
        val (server, _) = newServer()
        val port = startOnFreePort(server)
        val game = connect(port)
        val input = game.getInputStream()
        readExact(input, 3)
        identify(game)
        awaitTrue("MyWhoosh to be recognised") { server.hasMyWhooshClient() }

        assertFalse(server.sendAction("8.8.8.8", port, MyWhooshAction.SHIFT_UP))
        assertFalse(server.sendAction("example.com", port, MyWhooshAction.SHIFT_UP))
        // The client is still there and has received nothing but the next command.
        assertTrue(server.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP))
        assertArrayEquals(SHIFT_UP, readExact(input, 6))
    }

}
