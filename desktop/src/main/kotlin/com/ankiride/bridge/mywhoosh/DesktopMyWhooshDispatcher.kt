package com.ankiride.bridge.mywhoosh

import com.ankiride.bridge.core.AppConfiguration
import com.ankiride.bridge.core.DiagnosticLogger
import com.ankiride.bridge.core.LogCategory
import com.ankiride.bridge.core.MyWhooshAction
import com.ankiride.bridge.core.MyWhooshActionDispatcher

class DesktopMyWhooshDispatcher(
    private val openBikeClient: OpenBikeControlClient
) : MyWhooshActionDispatcher {

    override suspend fun dispatch(action: MyWhooshAction, config: AppConfiguration): Boolean {
        // Only a client that named itself as MyWhoosh is sent commands; a socket that has not is no connection yet.
        if (openBikeClient.hasMyWhooshClient()) {
            val delivered = openBikeClient.sendAction("127.0.0.1", config.openBikeServerPort, action)
            if (delivered) return true
        }

        val err = openBikeClient.lastServerErrorFlow.value
        if (err != null) {
            DiagnosticLogger.error(LogCategory.MYWHOOSH, "Shift blocked ($action): $err")
        } else {
            DiagnosticLogger.warn(
                LogCategory.MYWHOOSH,
                "Shift ignored ($action): MyWhoosh is not connected yet. In MyWhoosh → Devices → Controllers, select '${openBikeClient.serviceName}' (${openBikeClient.lanEndpointSummary(config.openBikeServerPort)})."
            )
        }
        return false
    }

    override suspend fun hold(
        action: MyWhooshAction,
        config: AppConfiguration,
        releaseSignal: kotlinx.coroutines.CompletableDeferred<Unit>,
        maxDurationMs: Long
    ): Boolean {
        if (openBikeClient.hasMyWhooshClient()) {
            val held = openBikeClient.holdAction("127.0.0.1", config.openBikeServerPort, action, releaseSignal, maxDurationMs)
            if (held) return true
        }
        val err = openBikeClient.lastServerErrorFlow.value
        if (err != null) {
            DiagnosticLogger.error(LogCategory.MYWHOOSH, "Hold blocked ($action): $err")
        } else {
            DiagnosticLogger.warn(
                LogCategory.MYWHOOSH,
                "Hold ignored ($action): MyWhoosh is not connected yet. In MyWhoosh → Devices → Controllers, select '${openBikeClient.serviceName}' (${openBikeClient.lanEndpointSummary(config.openBikeServerPort)})."
            )
        }
        return false
    }
}
