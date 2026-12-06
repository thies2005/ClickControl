package com.ankiride.bridge.mywhoosh

import com.ankiride.bridge.core.AppConfiguration
import com.ankiride.bridge.core.DiagnosticLogger
import com.ankiride.bridge.core.LogCategory
import com.ankiride.bridge.core.MyWhooshAction
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.net.InetAddress
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/** Routes MyWhoosh actions into the shared OpenBikeControl server over loopback. */
class DesktopMyWhooshDispatcherTest {

    /** Loopback sockets block; a regression must fail, not hang the build. */
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    /** Stands in for JmDNS: records the port the shared server asks the platform to advertise. */
    private class RecordingAdvertiser : DesktopMdnsAdvertiser() {
        val registered = mutableListOf<Int>()

        override fun registerOpenBikeService(port: Int) {
            registered += port
        }

        override fun unregister() {}

        override fun close() = unregister()
    }

    companion object {
        private val HEARTBEAT = byteArrayOf(0x02, 0xFF.toByte(), 0x01)
        private val SHIFT_UP = byteArrayOf(0x01, 0x01, 0x01, 0x01, 0x01, 0x00)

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

    private lateinit var openBikeClient: OpenBikeControlClient
    private lateinit var advertiser: RecordingAdvertiser
    private lateinit var dispatcher: DesktopMyWhooshDispatcher
    private val sockets = mutableListOf<Socket>()

    @Before
    fun setUp() {
        advertiser = RecordingAdvertiser()
        openBikeClient = OpenBikeControlClient(mdnsAdvertiser = advertiser)
        dispatcher = DesktopMyWhooshDispatcher(openBikeClient)
    }

    @After
    fun tearDown() {
        sockets.forEach { runCatching { it.close() } }
        openBikeClient.stopServer()
    }

    private suspend fun awaitBound(server: OpenBikeControlClient): Int {
        val deadline = System.currentTimeMillis() + 5_000L
        while (server.boundPort() == null && System.currentTimeMillis() < deadline) {
            delay(10L)
        }
        return server.boundPort() ?: error("Timed out waiting for OpenBikeControl server to bind port")
    }

    private suspend fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (!condition() && System.currentTimeMillis() < deadline) {
            delay(10L)
        }
        assertTrue("timed out waiting for $what", condition())
    }

    private fun connect(port: Int): Socket = Socket().apply {
        soTimeout = 5_000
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

    /** Connects, takes the status packet and names the client as MyWhoosh. */
    private suspend fun connectMyWhoosh(port: Int, vararg buttons: Int): Socket {
        val socket = connect(port)
        assertArrayEquals(HEARTBEAT, readExact(socket.getInputStream(), 3))
        socket.getOutputStream().apply {
            write(appInfo("mywhoosh", "5.7.0", *buttons))
            flush()
        }
        awaitTrue("MyWhoosh to be recognised") { openBikeClient.connectedAppInfo.value == "mywhoosh v5.7.0" }
        return socket
    }

    private fun myWhooshLogs(): List<String> =
        DiagnosticLogger.logs.value.filter { it.category == LogCategory.MYWHOOSH }.map { it.message }

    @Test
    fun testDispatchRoutesToTcpClientWhenConnected() = runBlocking {
        assertTrue(openBikeClient.startServer(0))
        val port = awaitBound(openBikeClient)

        val socket = connect(port)
        val input = socket.getInputStream()

        // Read 3-byte handshake [0x02, 0xFF, 0x01]
        assertArrayEquals(HEARTBEAT, readExact(input, 3))
        awaitTrue("the client to be counted") { openBikeClient.hasConnectedClients() }

        // Connected, but not yet named as MyWhoosh: nothing is sent, and the log says why.
        DiagnosticLogger.clear()
        val config = AppConfiguration(openBikeServerPort = port)
        assertFalse(dispatcher.dispatch(MyWhooshAction.SHIFT_UP, config))
        assertTrue(myWhooshLogs().any { it.contains("MyWhoosh is not connected yet") })

        socket.getOutputStream().apply {
            write(appInfo("mywhoosh", "5.7.0"))
            flush()
        }
        awaitTrue("MyWhoosh to be recognised") { openBikeClient.hasMyWhooshClient() }

        val ok = dispatcher.dispatch(MyWhooshAction.SHIFT_UP, config)
        assertTrue("Dispatch should succeed when MyWhoosh is connected over TCP", ok)

        // Read 6 bytes of SHIFT_UP press + release
        assertArrayEquals(SHIFT_UP, readExact(input, 6))

        socket.close()
    }

    @Test
    fun testDispatchLogsClearMessageWhenNoMyWhooshClientConnected() = runBlocking {
        DiagnosticLogger.clear()
        val config = AppConfiguration()
        val ok = dispatcher.dispatch(MyWhooshAction.SHIFT_UP, config)
        assertFalse(ok)
        val logs = DiagnosticLogger.logs.value
        assertTrue(logs.any { it.category == LogCategory.MYWHOOSH && it.message.contains("MyWhoosh is not connected yet") })
    }

    @Test
    fun testDispatchReportsAnOpcodeTheConnectedMyWhooshDoesNotSupport() = runBlocking {
        DiagnosticLogger.clear()
        assertTrue(openBikeClient.startServer(0, bindLocalhostOnly = true))
        val port = awaitBound(openBikeClient)
        val game = connectMyWhoosh(port, 0x01)
        val input = game.getInputStream()
        val config = AppConfiguration(openBikeServerPort = port)

        // This build advertised shift up only.
        assertTrue(openBikeClient.supports(MyWhooshAction.SHIFT_UP) == true)
        assertTrue(openBikeClient.supports(MyWhooshAction.STEER_LEFT) == false)

        assertFalse(dispatcher.dispatch(MyWhooshAction.STEER_LEFT, config))
        assertTrue(
            myWhooshLogs().any {
                it.contains("Shift blocked (STEER_LEFT)") && it.contains("does not support command 0x18")
            }
        )

        // Nothing was written for it: the next supported command is the very next bytes on the socket.
        assertTrue(dispatcher.dispatch(MyWhooshAction.SHIFT_UP, config))
        assertArrayEquals(SHIFT_UP, readExact(input, 6))
    }

    @Test
    fun testPortConflictFallsBackToAFreePortThatIsAdvertised() = runBlocking {
        DiagnosticLogger.clear()
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { busy ->
            val port = busy.localPort
            assertTrue(openBikeClient.startServer(port, bindLocalhostOnly = true))
            val bound = awaitBound(openBikeClient)

            // Taken: a free port is used instead, and that is the port mDNS announces.
            assertNotEquals(port, bound)
            assertEquals("the port asked for stays on record", port, openBikeClient.requestedPort())
            assertEquals(bound, openBikeClient.boundPortFlow.value)
            assertEquals(listOf(bound), advertiser.registered)
            assertNull("a fallback port is not an error", openBikeClient.lastServerErrorFlow.value)

            // MyWhoosh reaches the bridge on the advertised port, and commands still work.
            val game = connectMyWhoosh(bound)
            assertTrue(dispatcher.dispatch(MyWhooshAction.SHIFT_UP, AppConfiguration(openBikeServerPort = port)))
            assertArrayEquals(SHIFT_UP, readExact(game.getInputStream(), 6))
        }
    }
}
