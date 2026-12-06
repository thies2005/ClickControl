package com.ankiride.bridge.mywhoosh

import com.ankiride.bridge.core.DiagnosticLogger
import com.ankiride.bridge.core.LogCategory
import java.net.InetAddress
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo

/**
 * Advertises the OpenBikeControl port to MyWhoosh over mDNS (JmDNS).
 *
 * The TXT record and the port follow `main` in benoitzelsmann/swift-click at
 * e517a2dc28b7a6a2ba568389f2964a8e3ccee5a9 (GPL-3.0): BikeControl expects a binary `version`
 * byte, and the port announced is the one actually bound, not the configured one.
 */
open class DesktopMdnsAdvertiser : OpenBikePortPublisher {
    private var jmdns: JmDNS? = null

    override fun publish(port: Int) = registerOpenBikeService(port)

    override fun unpublish() = unregister()

    open fun registerOpenBikeService(port: Int = OpenBikeProtocol.DEFAULT_PORT) {
        try {
            // A registration that is being replaced must not linger on the network.
            unregister()
            val hostIp = OpenBikeProtocol.findPrimaryLanIpv4Address()
            val lanAddress = if (hostIp != null) InetAddress.getByName(hostIp) else InetAddress.getLocalHost()
            val serviceName = OpenBikeProtocol.desktopServiceName()
            val mdns = JmDNS.create(lanAddress, serviceName)
            // Kept before registering, so that a failed registration is still closed by unregister().
            jmdns = mdns
            val props = mapOf<String, Any>(
                // BikeControl publishes a binary version byte, rather than ASCII '1'.
                "version" to byteArrayOf(OpenBikeProtocol.MDNS_VERSION),
                "id" to "clickcontroldesktop01",
                "name" to serviceName,
                "service-uuids" to OpenBikeProtocol.OPENBIKE_BLE_SERVICE_UUID,
                "manufacturer" to "ClickControl",
                "model" to "Zwift Click v2 Desktop Bridge"
            )
            val serviceInfo = ServiceInfo.create(
                OpenBikeProtocol.SERVICE_TYPE,
                serviceName,
                port,
                0,
                0,
                props
            )
            // JmDNS renames a clashing instance ("ClickControl-Ubuntu-2") instead of failing.
            mdns.registerService(serviceInfo)
            DiagnosticLogger.info(
                LogCategory.MYWHOOSH,
                "mDNS advertising '${serviceInfo.name}' (${OpenBikeProtocol.SERVICE_TYPE}) at ${lanAddress.hostAddress}:$port"
            )
        } catch (e: Exception) {
            DiagnosticLogger.warn(LogCategory.MYWHOOSH, "mDNS registration failed (direct IP pairing still works): ${e.message}")
        }
    }

    open fun unregister() {
        try {
            jmdns?.unregisterAllServices()
            jmdns?.close()
        } catch (_: Exception) {
        }
        jmdns = null
    }

    open fun close() = unregister()
}
