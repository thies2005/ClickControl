package com.ankiride.bridge.ble

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class PodKeepAlivePolicyTest {
    @Test fun onlyTheFourArrowPodHasAKeepAliveCheck() {
        assertTrue(PodKeepAlivePolicy.manages(0x0B))
        assertFalse(PodKeepAlivePolicy.manages(0x08))
        assertFalse(PodKeepAlivePolicy.manages(0x0A))
        assertFalse(PodKeepAlivePolicy.manages(null))
    }

    @Test fun silenceSpansTwoBaseIntervalsAndZeroDisablesTheCheck() {
        assertEquals(110_000L, PodKeepAlivePolicy.silenceThresholdMs(55))
        assertEquals(0L, PodKeepAlivePolicy.silenceThresholdMs(0))
        assertEquals(0L, PodKeepAlivePolicy.silenceThresholdMs(-5))
    }

    @Test fun aHealthySessionIsNeverInterrupted() {
        val thresholdMs = PodKeepAlivePolicy.silenceThresholdMs(55)
        val handshakeAt = 10_000L
        var lastPacketAt = handshakeAt
        // Ten minutes of a working session: the pod reports its status roughly every 50s.
        for (second in 1..600) {
            val now = handshakeAt + second * 1_000L
            assertFalse("healthy session judged silent after ${second}s", PodKeepAlivePolicy.isSilent(thresholdMs, lastPacketAt, now))
            if (second % 50 == 0) lastPacketAt = now
        }
    }

    @Test fun aMuteSessionIsCaughtOnceTheThresholdPasses() {
        val thresholdMs = PodKeepAlivePolicy.silenceThresholdMs(55)
        val bootPacketsAt = 600L // The field log: boot packets 0.6s after 'RideOn', then nothing at all.
        assertFalse(PodKeepAlivePolicy.isSilent(thresholdMs, bootPacketsAt, bootPacketsAt + 109_999L))
        assertTrue(PodKeepAlivePolicy.isSilent(thresholdMs, bootPacketsAt, bootPacketsAt + 110_000L))
        assertFalse(PodKeepAlivePolicy.isSilent(0L, bootPacketsAt, bootPacketsAt + 3_600_000L))
        assertFalse(PodKeepAlivePolicy.isSilent(thresholdMs, 0L, 1_000_000L))
    }
}
