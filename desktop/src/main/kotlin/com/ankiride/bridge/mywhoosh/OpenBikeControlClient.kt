package com.ankiride.bridge.mywhoosh

import com.ankiride.bridge.core.MyWhooshAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow

/**
 * Desktop front of the shared [OpenBikeControlServer]: it runs the server on [scope] and advertises
 * its port over mDNS through [mdnsAdvertiser].
 */
class OpenBikeControlClient(
    mdnsAdvertiser: DesktopMdnsAdvertiser = DesktopMdnsAdvertiser(),
    scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
    options: OpenBikeServerOptions = OpenBikeServerOptions(),
    clockMs: () -> Long = OpenBikeProtocol::monotonicNowMs
) {
    companion object {
        const val DEFAULT_PORT = OpenBikeProtocol.DEFAULT_PORT
        const val MAX_CLIENTS = OpenBikeProtocol.MAX_CLIENTS
        const val CLIENT_SO_TIMEOUT_MS = OpenBikeProtocol.CLIENT_SO_TIMEOUT_MS
        const val SERVICE_TYPE = OpenBikeProtocol.SERVICE_TYPE
        val SERVICE_NAME: String get() = OpenBikeProtocol.desktopServiceName()
        const val OPENBIKE_BLE_SERVICE_UUID = OpenBikeProtocol.OPENBIKE_BLE_SERVICE_UUID
        const val MSG_BUTTON_STATE = OpenBikeProtocol.MSG_BUTTON_STATE
        const val MSG_DEVICE_STATUS = OpenBikeProtocol.MSG_DEVICE_STATUS
        const val MSG_HAPTIC_FEEDBACK = OpenBikeProtocol.MSG_HAPTIC_FEEDBACK
        const val MSG_APP_INFO = OpenBikeProtocol.MSG_APP_INFO
        const val STATE_PRESSED = OpenBikeProtocol.STATE_PRESSED
        const val STATE_RELEASED = OpenBikeProtocol.STATE_RELEASED
        const val PRESS_HOLD_MS = OpenBikeProtocol.PRESS_HOLD_MS
    }

    val serviceName: String = OpenBikeProtocol.desktopServiceName()

    private val server = OpenBikeControlServer(
        scope = scope,
        portPublisher = mdnsAdvertiser,
        serviceName = serviceName,
        options = options,
        clockMs = clockMs
    )

    val connectedClientCountFlow: StateFlow<Int> get() = server.connectedClientCountFlow
    val connectedAppInfo: StateFlow<String?> get() = server.connectedAppInfo
    val isServerRunningFlow: StateFlow<Boolean> get() = server.isServerRunningFlow
    val boundPortFlow: StateFlow<Int?> get() = server.boundPortFlow
    val lastServerErrorFlow: StateFlow<String?> get() = server.lastServerErrorFlow

    fun connectedClientCount(): Int = server.connectedClientCount()

    fun hasConnectedClients(): Boolean = server.hasConnectedClients()

    /** A client that named itself as MyWhoosh; only such clients are sent commands. */
    fun hasMyWhooshClient(): Boolean = server.hasMyWhooshClient()

    fun connectedClients(): List<OpenBikeClientSnapshot> = server.connectedClients()

    /** Whether the connected MyWhoosh build can act on [opcode]; null when MyWhoosh is not connected. */
    fun supports(opcode: Int): Boolean? = server.supports(opcode)

    fun supports(action: MyWhooshAction): Boolean? = server.supports(action)

    fun boundPort(): Int? = server.boundPort()

    /** The port the server was asked for; unlike [boundPort] it stays put when a fallback port is used. */
    fun requestedPort(): Int? = server.requestedPort()

    fun lanEndpointSummary(configuredPort: Int): String {
        val host = OpenBikeProtocol.findPrimaryLanIpv4Address() ?: "this computer's Wi-Fi IP"
        val port = boundPort() ?: configuredPort
        return "$host:$port"
    }

    /** Returns false, and does nothing, while the server is running or still starting. */
    fun startServer(port: Int = DEFAULT_PORT, bindLocalhostOnly: Boolean = false): Boolean =
        server.startServer(port, bindLocalhostOnly)

    fun stopServer() = server.stopServer()

    suspend fun sendAction(action: MyWhooshAction): Boolean =
        sendAction("127.0.0.1", DEFAULT_PORT, action)

    suspend fun sendAction(ip: String, port: Int, action: MyWhooshAction): Boolean =
        server.sendAction(ip, port, action)

    suspend fun holdAction(
        ip: String,
        port: Int,
        action: MyWhooshAction,
        releaseSignal: kotlinx.coroutines.CompletableDeferred<Unit>,
        maxDurationMs: Long = OpenBikeProtocol.MAX_HOLD_DURATION_MS
    ): Boolean = server.holdAction(ip, port, action, releaseSignal, maxDurationMs)

    fun close() {
        stopServer()
    }
}
