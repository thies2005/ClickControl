package com.ankiride.bridge.mywhoosh

import com.ankiride.bridge.core.DiagnosticLogger
import com.ankiride.bridge.core.MyWhooshAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
 * Loopback coverage of the desktop wiring around the shared OpenBikeControl server: the port that
 * is actually bound is the one handed to mDNS, and a MyWhoosh that names itself gets the commands.
 * The server's own rules are pinned down in `:core`.
 */
class OpenBikeControlClientTest {

    /** Loopback sockets block; a regression must fail, not hang the build. */
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    /** Stands in for JmDNS: records the port the shared server asks the platform to advertise. */
    private class RecordingAdvertiser : DesktopMdnsAdvertiser() {
        val registered = mutableListOf<Int>()
        var unregistered = 0

        override fun registerOpenBikeService(port: Int) {
            registered += port
        }

        override fun unregister() {
            unregistered++
        }

        override fun close() = unregister()
    }

    companion object {
        private val HEARTBEAT = byteArrayOf(0x02, 0xFF.toByte(), 0x01)

        private fun button(action: MyWhooshAction, state: Int) =
            byteArrayOf(0x01, action.openBikeOpcode, state.toByte())

        /** `04 01 <id> <ver> <buttons>`: the frame a client names itself with. */
        private fun appInfo(appId: String, version: String, vararg buttons: Int): ByteArray {
            val id = appId.toByteArray(Charsets.UTF_8)
            val ver = version.toByteArray(Charsets.UTF_8)
            return byteArrayOf(
                0x04, 0x01, id.size.toByte(), *id, ver.size.toByte(), *ver,
                buttons.size.toByte(), *buttons.map { it.toByte() }.toByteArray()
            )
        }
    }

    private lateinit var client: OpenBikeControlClient
    private lateinit var advertiser: RecordingAdvertiser
    private val sockets = mutableListOf<Socket>()

    @Before
    fun setUp() {
        advertiser = RecordingAdvertiser()
        client = OpenBikeControlClient(mdnsAdvertiser = advertiser)
    }

    @After
    fun tearDown() {
        sockets.forEach { runCatching { it.close() } }
        client.stopServer()
    }

    private suspend fun awaitBound(server: OpenBikeControlClient): Int {
        val deadline = System.currentTimeMillis() + 5_000L
        while (server.boundPort() == null && System.currentTimeMillis() < deadline) {
            delay(10L)
        }
        return server.boundPort() ?: error("Timed out waiting for OpenBikeControl server to bind port")
    }

    /**
     * Waits for a condition. Where several things are asserted about the clients afterwards, it
     * waits for a flow: those are the last to be written when a client comes or goes, unlike the
     * lock-free `connectedClientCount()`, which may already have moved on.
     */
    private suspend fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (!condition() && System.currentTimeMillis() < deadline) {
            delay(10L)
        }
        val recent = DiagnosticLogger.logs.value.takeLast(25).joinToString("\n") { "[${it.category}] ${it.message}" }
        assertTrue("timed out waiting for $what; last error=${client.lastServerErrorFlow.value}; log:\n$recent", condition())
    }

    private fun connect(port: Int): Socket = Socket().apply {
        soTimeout = 5_000
        tcpNoDelay = true
        connect(InetSocketAddress("127.0.0.1", port), 5_000)
        sockets += this
    }

    private fun readExact(input: InputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var total = 0
        while (total < length) {
            val r = input.read(buf, total, length - total)
            if (r < 0) throw IOException("the server closed the connection after $total of $length bytes")
            total += r
        }
        return buf
    }

    private fun identify(socket: Socket, appId: String = "mywhoosh", version: String = "5.7.0", vararg buttons: Int) {
        socket.getOutputStream().apply {
            write(appInfo(appId, version, *buttons))
            flush()
        }
    }

    @Test
    fun stopBeforeScheduledStartPreventsLateBind() {
        val scheduler = TestCoroutineScheduler()
        val workerScope = CoroutineScope(StandardTestDispatcher(scheduler) + SupervisorJob())
        val server = OpenBikeControlClient(mdnsAdvertiser = advertiser, scope = workerScope)
        repeat(3) {
            assertTrue(server.startServer(0, bindLocalhostOnly = true))
            assertFalse("a second start while one is pending does nothing", server.startServer(0, bindLocalhostOnly = true))
            server.stopServer()
            // Only now does the scope get to run the start that was scheduled before the stop.
            scheduler.advanceUntilIdle()
            assertNull(server.boundPort())
            assertFalse(server.isServerRunningFlow.value)
            assertFalse(server.hasConnectedClients())
        }
        assertTrue("nothing was ever advertised", advertiser.registered.isEmpty())
        workerScope.coroutineContext[Job]?.cancel()
    }

    @Test
    fun testActionOpcodes() {
        assertEquals(0x01.toByte(), MyWhooshAction.SHIFT_UP.openBikeOpcode)
        assertEquals(0x02.toByte(), MyWhooshAction.SHIFT_DOWN.openBikeOpcode)
        assertEquals(0x10.toByte(), MyWhooshAction.UI_NAV_UP.openBikeOpcode)
        assertEquals(0x11.toByte(), MyWhooshAction.UI_NAV_DOWN.openBikeOpcode)
        assertEquals(0x12.toByte(), MyWhooshAction.UI_NAV_LEFT.openBikeOpcode)
        assertEquals(0x13.toByte(), MyWhooshAction.UI_NAV_RIGHT.openBikeOpcode)
        assertEquals(0x14.toByte(), MyWhooshAction.UI_CONFIRM.openBikeOpcode)
        assertEquals(0x15.toByte(), MyWhooshAction.UI_BACK.openBikeOpcode)
        assertEquals(0x18.toByte(), MyWhooshAction.STEER_LEFT.openBikeOpcode)
        assertEquals(0x19.toByte(), MyWhooshAction.STEER_RIGHT.openBikeOpcode)
        assertEquals(0x20.toByte(), MyWhooshAction.EMOTE.openBikeOpcode)
        assertEquals(0x24.toByte(), MyWhooshAction.SCREENSHOT.openBikeOpcode)
        assertEquals(0x40.toByte(), MyWhooshAction.TOGGLE_CAMERA.openBikeOpcode)
        assertEquals(0x44.toByte(), MyWhooshAction.HUD_TOGGLE.openBikeOpcode)
        assertEquals(0x50.toByte(), MyWhooshAction.USE_POWERUP.openBikeOpcode)
    }

    @Test
    fun testServerLifecycleAndHandshakeAndDispatches() = runBlocking {
        assertTrue(client.startServer(0))
        val port = awaitBound(client)
        assertTrue(port > 0)
        assertEquals("the port advertised is the port actually bound", listOf(port), advertiser.registered)
        assertTrue(client.isServerRunningFlow.value)

        assertFalse(client.hasConnectedClients())
        assertEquals(0, client.connectedClientCount())
        assertNull(client.supports(MyWhooshAction.SHIFT_UP))

        val socket = connect(port)
        val input = socket.getInputStream()
        val output = socket.getOutputStream()

        // 1. Handshake: the server sends the status packet 02 ff 01 upon connect.
        assertArrayEquals(HEARTBEAT, readExact(input, 3))
        awaitTrue("the client to be counted") { client.connectedClientCountFlow.value == 1 }
        assertTrue(client.hasConnectedClients())
        assertFalse(client.hasMyWhooshClient())

        // A socket that has not named itself as MyWhoosh is not sent commands.
        assertFalse(client.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP))
        assertNull(client.connectedAppInfo.value)

        // 5. A 0x04 application information packet names the client; its id is matched case-insensitively.
        // Format: [0x04, ver=1, idLen=8, "MyWhoosh", verLen=5, "3.4.1", btnCount=0]
        identify(socket, appId = "MyWhoosh", version = "3.4.1")
        awaitTrue("MyWhoosh to be recognised") { client.connectedAppInfo.value == "MyWhoosh v3.4.1" }
        assertTrue(client.hasMyWhooshClient())
        assertTrue(client.supports(MyWhooshAction.SHIFT_UP) == true)

        // 2. Test SHIFT_UP action: press + hold + release
        val deliveredShiftUp = client.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP)
        assertTrue(deliveredShiftUp)
        assertArrayEquals(
            button(MyWhooshAction.SHIFT_UP, 1) + button(MyWhooshAction.SHIFT_UP, 0),
            readExact(input, 6)
        )

        // 3. Test SHIFT_DOWN action
        val deliveredShiftDown = client.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_DOWN)
        assertTrue(deliveredShiftDown)
        assertArrayEquals(
            button(MyWhooshAction.SHIFT_DOWN, 1) + button(MyWhooshAction.SHIFT_DOWN, 0),
            readExact(input, 6)
        )

        // 4. Test STEER_LEFT (0x18), STEER_RIGHT (0x19), EMOTE (0x20)
        for (action in listOf(MyWhooshAction.STEER_LEFT, MyWhooshAction.STEER_RIGHT, MyWhooshAction.EMOTE)) {
            assertTrue(action.name, client.sendAction("127.0.0.1", port, action))
            assertArrayEquals(action.name, button(action, 1) + button(action, 0), readExact(input, 6))
        }

        // 6. A 0x03 haptic echo (a type byte and a 3-byte payload) is consumed byte-exactly: a
        // second identification sent right after it is still read in sync.
        output.write(byteArrayOf(0x03, 0x01, 0x02, 0x03))
        output.flush()
        identify(socket, appId = "mywhoosh", version = "5.7.0")
        awaitTrue("the re-identification after the haptic echo") { client.connectedAppInfo.value == "mywhoosh v5.7.0" }

        // 7. Test client disconnect
        socket.close()
        awaitTrue("the client to be forgotten") { client.connectedClientCountFlow.value == 0 }
        assertFalse(client.hasConnectedClients())
        assertFalse(client.hasMyWhooshClient())
        assertNull(client.connectedAppInfo.value)
        assertNull(client.supports(MyWhooshAction.SHIFT_UP))
    }

    @Test
    fun testSendActionRejectsPublicIp() = runBlocking {
        val success = client.sendAction("8.8.8.8", 21587, MyWhooshAction.SHIFT_UP)
        assertFalse(success)
    }

    @Test
    fun testMaxClientsEvictsTheOldestNonMyWhooshAndKeepsMyWhoosh() = runBlocking {
        assertTrue(client.startServer(0, bindLocalhostOnly = true))
        val port = awaitBound(client)
        val max = OpenBikeControlClient.MAX_CLIENTS

        try {
            // Full, with a MyWhoosh in the middle of unnamed clients.
            val first = (0 until max).map { index ->
                connect(port).also { socket ->
                    assertArrayEquals(HEARTBEAT, readExact(socket.getInputStream(), 3))
                    if (index == 3) identify(socket)
                }
            }
            awaitTrue("MyWhoosh to be recognised") { client.hasMyWhooshClient() }
            awaitTrue("every slot to be taken") { client.connectedClientCount() == max }

            // Full: the newcomer takes the slot of the oldest client that is not MyWhoosh.
            val newcomer = connect(port)
            assertArrayEquals(HEARTBEAT, readExact(newcomer.getInputStream(), 3))
            awaitTrue("the count to settle at the maximum") { client.connectedClientCount() == max }
            assertEquals(-1, first[0].getInputStream().read())
            assertTrue(client.hasMyWhooshClient())

            // Still full: the next oldest one that is not MyWhoosh goes, MyWhoosh stays.
            val last = connect(port)
            assertArrayEquals(HEARTBEAT, readExact(last.getInputStream(), 3))
            awaitTrue("the count to settle at the maximum") { client.connectedClientCount() == max }
            assertEquals(-1, first[1].getInputStream().read())
            assertEquals(1, client.connectedClients().count { it.appId == "mywhoosh" })
            // Accepted sockets use SO_KEEPALIVE, and never block a read forever.
            for (accepted in client.connectedClients()) {
                assertTrue(accepted.keepAlive)
                assertTrue(accepted.soTimeoutMs.toString(), accepted.soTimeoutMs in 1..OpenBikeControlClient.CLIENT_SO_TIMEOUT_MS)
            }

            // MyWhoosh, fourth in line, kept its place the whole time.
            assertTrue(client.sendAction("127.0.0.1", port, MyWhooshAction.SHIFT_UP))
            assertArrayEquals(button(MyWhooshAction.SHIFT_UP, 1) + button(MyWhooshAction.SHIFT_UP, 0), readExact(first[3].getInputStream(), 6))
        } finally {
            sockets.forEach { runCatching { it.close() } }
        }
    }
}
