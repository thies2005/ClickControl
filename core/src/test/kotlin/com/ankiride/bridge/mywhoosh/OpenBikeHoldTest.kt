package com.ankiride.bridge.mywhoosh

import com.ankiride.bridge.core.MyWhooshAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong

class OpenBikeHoldTest {

    private fun appInfoFrame(appId: String = "mywhoosh", version: String = "5.7.0", buttons: IntArray = intArrayOf()): ByteArray {
        val idBytes = appId.toByteArray(Charsets.UTF_8)
        val verBytes = version.toByteArray(Charsets.UTF_8)
        return byteArrayOf(
            OpenBikeProtocol.MSG_APP_INFO,
            1,
            idBytes.size.toByte(),
            *idBytes,
            verBytes.size.toByte(),
            *verBytes,
            buttons.size.toByte(),
            *buttons.map { it.toByte() }.toByteArray()
        )
    }

    private suspend fun startServer(
        scope: CoroutineScope,
        clockMs: () -> Long = OpenBikeProtocol::monotonicNowMs,
        options: OpenBikeServerOptions = OpenBikeServerOptions(holdPollIntervalMs = 10L)
    ): Pair<OpenBikeControlServer, Int> {
        val server = OpenBikeControlServer(scope = scope, options = options, clockMs = clockMs)
        assertTrue(server.startServer(port = 0, bindLocalhostOnly = true))
        val deadline = System.nanoTime() + 5_000_000_000L
        while (server.boundPort() == null && System.nanoTime() < deadline) {
            delay(10)
        }
        val port = server.boundPort() ?: error("Server did not bind")
        return server to port
    }

    private suspend fun connectMyWhoosh(server: OpenBikeControlServer, port: Int): Pair<Socket, DataInputStream> {
        val socket = Socket("127.0.0.1", port)
        socket.soTimeout = 3000
        val input = DataInputStream(socket.getInputStream())
        // Consume initial 3-byte heartbeat (02 ff 01)
        val greeting = ByteArray(3)
        input.readFully(greeting)
        socket.getOutputStream().write(appInfoFrame())
        socket.getOutputStream().flush()
        val deadline = System.nanoTime() + 3_000_000_000L
        while (!server.hasMyWhooshClient() && System.nanoTime() < deadline) {
            delay(10)
        }
        assertTrue(server.hasMyWhooshClient())
        return socket to input
    }

    @Test
    fun holdSteerSendsPressOnStartAndGuaranteedReleaseOnNormalRelease() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val (server, port) = startServer(scope)
            val (socket, input) = connectMyWhoosh(server, port)
            try {
                val releaseSignal = CompletableDeferred<Unit>()
                val holdJob = launch(Dispatchers.IO) {
                    server.holdAction("127.0.0.1", port, MyWhooshAction.STEER_LEFT, releaseSignal)
                }

                val press = ByteArray(3)
                input.readFully(press)
                assertArrayEquals(byteArrayOf(0x01, 0x18, 0x01), press)

                releaseSignal.complete(Unit)
                val release = ByteArray(3)
                input.readFully(release)
                assertArrayEquals(byteArrayOf(0x01, 0x18, 0x00), release)
                holdJob.join()
            } finally {
                socket.close()
                server.stopServer()
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun holdSteerAlwaysSendsReleaseOnCoroutineCancellation() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val (server, port) = startServer(scope)
            val (socket, input) = connectMyWhoosh(server, port)
            try {
                val releaseSignal = CompletableDeferred<Unit>()
                val holdJob = launch(Dispatchers.IO) {
                    server.holdAction("127.0.0.1", port, MyWhooshAction.STEER_LEFT, releaseSignal)
                }

                val press = ByteArray(3)
                input.readFully(press)
                assertArrayEquals(byteArrayOf(0x01, 0x18, 0x01), press)

                holdJob.cancel()
                val release = ByteArray(3)
                input.readFully(release)
                assertArrayEquals(byteArrayOf(0x01, 0x18, 0x00), release)
            } finally {
                socket.close()
                server.stopServer()
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun holdSteerExitsCleanlyOnClientDisconnect() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val (server, port) = startServer(scope)
            val (socket, input) = connectMyWhoosh(server, port)
            try {
                val releaseSignal = CompletableDeferred<Unit>()
                val holdJob = launch(Dispatchers.IO) {
                    server.holdAction("127.0.0.1", port, MyWhooshAction.STEER_LEFT, releaseSignal)
                }

                val press = ByteArray(3)
                input.readFully(press)
                assertArrayEquals(byteArrayOf(0x01, 0x18, 0x01), press)

                socket.close()
                val deadline = System.nanoTime() + 3_000_000_000L
                while (holdJob.isActive && System.nanoTime() < deadline) {
                    delay(15)
                }
                assertTrue("Hold should terminate when client disconnects", !holdJob.isActive)
            } finally {
                runCatching { socket.close() }
                server.stopServer()
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun holdSteerSendsReleaseAt30sSafetyTimeout() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val clock = AtomicLong(1_000L)
        try {
            val (server, port) = startServer(
                scope = scope,
                clockMs = { clock.get() },
                options = OpenBikeServerOptions(
                    maxHoldDurationMs = OpenBikeProtocol.MAX_HOLD_DURATION_MS,
                    holdPollIntervalMs = 10L
                )
            )
            val (socket, input) = connectMyWhoosh(server, port)
            try {
                val releaseSignal = CompletableDeferred<Unit>()
                val holdJob = launch(Dispatchers.IO) {
                    server.holdAction("127.0.0.1", port, MyWhooshAction.STEER_LEFT, releaseSignal)
                }

                val press = ByteArray(3)
                input.readFully(press)
                assertArrayEquals(byteArrayOf(0x01, 0x18, 0x01), press)

                // Jump monotonic virtual clock to 30_000 ms elapsed
                clock.addAndGet(OpenBikeProtocol.MAX_HOLD_DURATION_MS)
                val release = ByteArray(3)
                input.readFully(release)
                assertArrayEquals(byteArrayOf(0x01, 0x18, 0x00), release)
                holdJob.join()
            } finally {
                socket.close()
                server.stopServer()
            }
        } finally {
            scope.cancel()
        }
    }
}
