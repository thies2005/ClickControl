package com.ankiride.bridge.ble

import com.ankiride.bridge.ble.PodKeepAlivePolicy.Notice
import com.ankiride.bridge.ble.PodKeepAlivePolicy.SessionPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PodKeepAlivePolicyTest {
    private val thresholdMs = PodKeepAlivePolicy.silenceThresholdMs(55)

    @Test fun onlyTheFourArrowPodIsHandled() {
        assertTrue(PodKeepAlivePolicy.manages(0x0B))
        assertFalse(PodKeepAlivePolicy.manages(0x08))
        assertFalse(PodKeepAlivePolicy.manages(0x0A))
        assertFalse(PodKeepAlivePolicy.manages(null))
    }

    @Test fun silenceSpansTwoBaseIntervalsAndZeroDisablesTheCheck() {
        assertEquals(110_000L, thresholdMs)
        assertEquals(0L, PodKeepAlivePolicy.silenceThresholdMs(0))
        assertEquals(0L, PodKeepAlivePolicy.silenceThresholdMs(-5))
        assertFalse(PodKeepAlivePolicy.isSilent(thresholdMs, 109_999L))
        assertTrue(PodKeepAlivePolicy.isSilent(thresholdMs, 110_000L))
        assertFalse(PodKeepAlivePolicy.isSilent(0L, 3_600_000L))
    }

    @Test fun anUnlockedPodIsLeftAlone() {
        // Real traffic after the boot burst, and no Zwift unlock request: nothing to do, ever.
        fun phaseAt(ageMs: Long) = PodKeepAlivePolicy.phase(ageMs, true, false, ageMs - 2_800, thresholdMs)
        assertEquals(SessionPhase.STARTING, phaseAt(9_999))
        assertEquals(SessionPhase.ALIVE, phaseAt(10_000))
        assertEquals(SessionPhase.ALIVE, phaseAt(50_000))
        assertNull(PodKeepAlivePolicy.noticeFor(SessionPhase.ALIVE, unlockRequestSeen = false))
    }

    @Test fun aLockedPodIsSuspectedEarlyAndReleasedOnceItCountsAsSilent() {
        // Sessions 2-4 of the field log: four boot packets 0.6s after 'RideOn', then nothing at all.
        fun phaseAt(ageMs: Long) = PodKeepAlivePolicy.phase(ageMs, false, false, ageMs - 600, thresholdMs)
        assertEquals(SessionPhase.STARTING, phaseAt(9_999))
        assertEquals(SessionPhase.SUSPECTED_LOCKED, phaseAt(10_000))
        assertEquals(Notice.NOT_RESPONDING, PodKeepAlivePolicy.noticeFor(SessionPhase.SUSPECTED_LOCKED, unlockRequestSeen = false))
        assertEquals(SessionPhase.SILENT, phaseAt(110_600))
    }

    @Test fun aPodWithoutZwiftsUnlockIsRefreshedAheadOfItsSixtySecondLimit() {
        // Session 1 of the field log: status at +2.8s and Zwift's unlock request at +5s.
        fun phaseAt(ageMs: Long) = PodKeepAlivePolicy.phase(ageMs, true, true, ageMs - 5_000, thresholdMs)
        assertEquals(SessionPhase.STARTING, phaseAt(9_999))
        assertEquals(SessionPhase.ALIVE, phaseAt(10_000))
        assertEquals(SessionPhase.ALIVE, phaseAt(44_999))
        assertEquals(SessionPhase.REFRESH_BEFORE_LIMIT, phaseAt(45_000))
        assertEquals(Notice.ZWIFT_UNLOCK_MISSING, PodKeepAlivePolicy.noticeFor(SessionPhase.ALIVE, unlockRequestSeen = true))
        assertNull(PodKeepAlivePolicy.noticeFor(SessionPhase.STARTING, unlockRequestSeen = true))
    }

    @Test fun aSessionThatWorkedAndThenWentMuteIsReleased() {
        // Zwift's limit can also hit mid-session: traffic arrived, then nothing more.
        assertEquals(
            SessionPhase.SILENT,
            PodKeepAlivePolicy.phase(170_000, true, false, 110_000, thresholdMs)
        )
        assertEquals(
            SessionPhase.ALIVE,
            PodKeepAlivePolicy.phase(170_000, true, false, 49_000, thresholdMs)
        )
        assertNull(PodKeepAlivePolicy.noticeFor(SessionPhase.SILENT, unlockRequestSeen = false))
    }

    @Test fun timingsStayInsideTheLimitsTheyRelyOn() {
        // The pod stops about 60s after connecting (up to ~3s before the handshake) and switches off
        // about a minute after a disconnect. The refresh, even after waiting for a held button, must
        // still land clearly before that limit.
        val sinceConnection = 3_000L
        assertTrue(PodKeepAlivePolicy.REFRESH_AT_MS + PodKeepAlivePolicy.RELEASE_WAIT_MS + sinceConnection < 60_000L - 5_000L)
        assertTrue(PodKeepAlivePolicy.LOCKED_RELEASE_HOLD_MS > 60_000L)
        // Its boot burst ends at +0.6s and its first real traffic arrives at +2.8s.
        assertTrue(PodKeepAlivePolicy.BOOT_BURST_MS in 600L..2_800L)
        assertTrue(PodKeepAlivePolicy.SUSPECT_AFTER_MS > PodKeepAlivePolicy.BOOT_BURST_MS)
        assertTrue(PodKeepAlivePolicy.silenceThresholdMs(55) > 2 * 50_000L)
    }

    @Test fun withTheCheckDisabledNothingIsEverSilent() {
        assertEquals(SessionPhase.ALIVE, PodKeepAlivePolicy.phase(170_000, true, false, 170_000, 0L))
    }
}
