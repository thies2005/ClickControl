package com.ankiride.bridge.mywhoosh

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.ankiride.bridge.core.DiagnosticLogger
import com.ankiride.bridge.core.LogCategory
import com.ankiride.bridge.core.MyWhooshAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow

/**
 * Android front of the shared [OpenBikeControlServer]: it runs the server on [scope] and advertises
 * its port over mDNS/NSD, which needs the [context] of a foreground service.
 */
class OpenBikeControlClient(
    context: Context? = null,
    scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
    options: OpenBikeServerOptions = OpenBikeServerOptions(),
    clockMs: () -> Long = OpenBikeProtocol::monotonicNowMs,
    portPublisher: OpenBikePortPublisher? = null
) {
    companion object {
        const val DEFAULT_PORT = OpenBikeProtocol.DEFAULT_PORT
        const val MAX_CLIENTS = OpenBikeProtocol.MAX_CLIENTS
        const val CLIENT_SO_TIMEOUT_MS = OpenBikeProtocol.CLIENT_SO_TIMEOUT_MS
        const val SERVICE_TYPE = OpenBikeProtocol.SERVICE_TYPE
        const val SERVICE_NAME = OpenBikeProtocol.SERVICE_NAME_ANDROID
        const val OPENBIKE_BLE_SERVICE_UUID = OpenBikeProtocol.OPENBIKE_BLE_SERVICE_UUID
        const val MSG_BUTTON_STATE = OpenBikeProtocol.MSG_BUTTON_STATE
        const val MSG_DEVICE_STATUS = OpenBikeProtocol.MSG_DEVICE_STATUS
        const val MSG_HAPTIC_FEEDBACK = OpenBikeProtocol.MSG_HAPTIC_FEEDBACK
        const val MSG_APP_INFO = OpenBikeProtocol.MSG_APP_INFO
        const val STATE_PRESSED = OpenBikeProtocol.STATE_PRESSED
        const val STATE_RELEASED = OpenBikeProtocol.STATE_RELEASED
        const val PRESS_HOLD_MS = OpenBikeProtocol.PRESS_HOLD_MS
    }

    private val server = OpenBikeControlServer(
        scope = scope,
        portPublisher = portPublisher ?: NsdPortPublisher(context),
        serviceName = SERVICE_NAME,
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

    /** Returns false, and does nothing, while the server is running or still starting. */
    fun startServer(port: Int = DEFAULT_PORT, bindLocalhostOnly: Boolean = false): Boolean =
        server.startServer(port, bindLocalhostOnly)

    fun stopServer() = server.stopServer()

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

/**
 * Publishes the OpenBikeControl port over NSD (Bonjour/mDNS). The TXT record follows `main` in
 * benoitzelsmann/swift-click at e517a2dc28b7a6a2ba568389f2964a8e3ccee5a9 (GPL-3.0): BikeControl
 * expects a binary `version` byte. NSD renames a clashing instance ("ClickControl-Android (2)")
 * rather than failing, and reports the name it registered.
 */
private class NsdPortPublisher(private val context: Context?) : OpenBikePortPublisher {
    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null

    override fun publish(port: Int) {
        val ctx = context ?: return
        val manager = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        // A registration that is being replaced must not linger on the network.
        unpublish()
        nsdManager = manager

        val serviceInfo = NsdServiceInfo().apply {
            serviceName = OpenBikeControlClient.SERVICE_NAME
            serviceType = OpenBikeControlClient.SERVICE_TYPE
            setPort(port)
            // BikeControl publishes a binary version byte, rather than ASCII '1'. NSD only takes
            // text here; MDNS_VERSION_TEXT is U+0001, whose UTF-8 form is that byte.
            setAttribute("version", OpenBikeProtocol.MDNS_VERSION_TEXT)
            setAttribute("id", "ankirideandroid01")
            setAttribute("name", OpenBikeControlClient.SERVICE_NAME)
            setAttribute("service-uuids", OpenBikeControlClient.OPENBIKE_BLE_SERVICE_UUID)
            setAttribute("manufacturer", "ClickControl")
            setAttribute("model", "Zwift Click v2 Android Bridge")
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo?) {
                DiagnosticLogger.info(
                    LogCategory.MYWHOOSH,
                    "mDNS advertising '${info?.serviceName}' (${OpenBikeControlClient.SERVICE_TYPE}) on port $port"
                )
            }

            override fun onRegistrationFailed(info: NsdServiceInfo?, errorCode: Int) {
                DiagnosticLogger.warn(
                    LogCategory.MYWHOOSH,
                    "mDNS registration failed (errorCode=$errorCode); direct localhost/IP still works"
                )
            }

            override fun onServiceUnregistered(info: NsdServiceInfo?) {}

            override fun onUnregistrationFailed(info: NsdServiceInfo?, errorCode: Int) {}
        }
        registrationListener = listener
        try {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            registrationListener = null
            DiagnosticLogger.warn(LogCategory.MYWHOOSH, "Failed to register mDNS: ${e.message}")
        }
    }

    override fun unpublish() {
        val listener = registrationListener ?: return
        registrationListener = null
        runCatching { nsdManager?.unregisterService(listener) }
    }
}
