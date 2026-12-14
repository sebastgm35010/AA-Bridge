package dev.caraalink.service

import dev.caraalink.connection.CarLink
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkPolicyTest {
    private val error = ConnectionSnapshot(phase = ConnectionPhase.ERROR)

    @Test
    fun stopsOnlyOnTheChangeIntoError() {
        assertTrue(UsbLinkForegroundService.shouldStopOnError(ConnectionPhase.STREAMING, error))
        // A leftover ERROR must not stop a new cable session's first update.
        assertFalse(UsbLinkForegroundService.shouldStopOnError(ConnectionPhase.ERROR, error.copy(link = CarLink.CABLE)))
        assertFalse(UsbLinkForegroundService.shouldStopOnError(ConnectionPhase.STREAMING, error.copy(link = CarLink.WIRELESS)))
        assertFalse(UsbLinkForegroundService.shouldStopOnError(ConnectionPhase.ATTACHED, ConnectionSnapshot(phase = ConnectionPhase.STREAMING)))
    }

    @Test
    fun failedAttemptsKeepTryingInsideTheReconnectWindow() {
        assertEquals(null, UsbLinkForegroundService.afterFailedAttempt(reconnectUntil = 120_000, now = 60_000))
        assertEquals(dev.caraalink.connection.WirelessPhase.FAILED, UsbLinkForegroundService.afterFailedAttempt(reconnectUntil = 120_000, now = 120_001))
        assertEquals(dev.caraalink.connection.WirelessPhase.FAILED, UsbLinkForegroundService.afterFailedAttempt(reconnectUntil = 0, now = 5_000))
    }

    @Test
    fun ignoresDuplicateAttachOnlyWhileCableSessionIsHealthy() {
        assertTrue(
            UsbLinkForegroundService.shouldIgnoreDuplicateAttach(
                hasActiveSession = true,
                detached = false,
                msSinceLastStart = 500L,
                lastPhase = ConnectionPhase.ATTACHED,
            ),
        )
        assertFalse(
            UsbLinkForegroundService.shouldIgnoreDuplicateAttach(
                hasActiveSession = false,
                detached = false,
                msSinceLastStart = 500L,
                lastPhase = ConnectionPhase.ATTACHED,
            ),
        )
        assertFalse(
            UsbLinkForegroundService.shouldIgnoreDuplicateAttach(
                hasActiveSession = true,
                detached = true,
                msSinceLastStart = 500L,
                lastPhase = ConnectionPhase.ATTACHED,
            ),
        )
        assertFalse(
            UsbLinkForegroundService.shouldIgnoreDuplicateAttach(
                hasActiveSession = true,
                detached = false,
                msSinceLastStart = 500L,
                lastPhase = ConnectionPhase.ERROR,
            ),
        )
        assertFalse(
            UsbLinkForegroundService.shouldIgnoreDuplicateAttach(
                hasActiveSession = true,
                detached = false,
                msSinceLastStart = 4_500L,
                lastPhase = ConnectionPhase.STREAMING,
            ),
        )
    }

    @Test
    fun retryTransportHandlesIoEofAndWatchdogUnlessStoppedOrDisabled() {
        assertTrue(UsbLinkForegroundService.shouldRetryTransport("read failed: EIO (I/O error)", stopping = false, hasAccessory = true, autoReconnectEnabled = true))
        assertTrue(UsbLinkForegroundService.shouldRetryTransport("write failed: ENODEV", stopping = false, hasAccessory = true, autoReconnectEnabled = true))
        assertTrue(UsbLinkForegroundService.shouldRetryTransport("watchdog: no video stream from head unit", stopping = false, hasAccessory = true, autoReconnectEnabled = true))
        assertTrue(UsbLinkForegroundService.shouldRetryTransport("eof", stopping = false, hasAccessory = true, autoReconnectEnabled = true))
        assertFalse(UsbLinkForegroundService.shouldRetryTransport("stopped by user", stopping = false, hasAccessory = true, autoReconnectEnabled = true))
        assertFalse(UsbLinkForegroundService.shouldRetryTransport("read failed: EIO", stopping = true, hasAccessory = true, autoReconnectEnabled = true))
        assertFalse(UsbLinkForegroundService.shouldRetryTransport("read failed: EIO", stopping = false, hasAccessory = false, autoReconnectEnabled = true))
        assertFalse(UsbLinkForegroundService.shouldRetryTransport("read failed: EIO", stopping = false, hasAccessory = true, autoReconnectEnabled = false))
    }

    @Test
    fun hyperOsHalRecoveryBudgetCoversTwoMinutesWhileDetachedStopsEarly() {
        // Not detached (HyperOS USB HAL hang): keeps trying through 13 attempts, gives up at 14 (~115s).
        assertFalse(UsbLinkForegroundService.shouldGiveUpTransportReconnect(attemptsSoFar = 4, isQd = false, detached = false, hasLiveAccessory = false))
        assertFalse(UsbLinkForegroundService.shouldGiveUpTransportReconnect(attemptsSoFar = 13, isQd = false, detached = false, hasLiveAccessory = false))
        assertTrue(UsbLinkForegroundService.shouldGiveUpTransportReconnect(attemptsSoFar = 14, isQd = false, detached = false, hasLiveAccessory = false))

        // Genuinely unplugged: detached + no live accessory stops after 4 quick attempts (~15s).
        assertFalse(UsbLinkForegroundService.shouldGiveUpTransportReconnect(attemptsSoFar = 3, isQd = false, detached = true, hasLiveAccessory = false))
        assertTrue(UsbLinkForegroundService.shouldGiveUpTransportReconnect(attemptsSoFar = 4, isQd = false, detached = true, hasLiveAccessory = false))
        // If the accessory reappeared before attempt 4 completed, keep trying up to the full window.
        assertFalse(UsbLinkForegroundService.shouldGiveUpTransportReconnect(attemptsSoFar = 4, isQd = false, detached = true, hasLiveAccessory = true))

        // Capped exponential backoff: 1s, 2s, 4s, 8s, 10s...
        assertEquals(1_000L, UsbLinkForegroundService.transportReconnectDelayMs(1, isQd = false))
        assertEquals(2_000L, UsbLinkForegroundService.transportReconnectDelayMs(2, isQd = false))
        assertEquals(4_000L, UsbLinkForegroundService.transportReconnectDelayMs(3, isQd = false))
        assertEquals(8_000L, UsbLinkForegroundService.transportReconnectDelayMs(4, isQd = false))
        assertEquals(10_000L, UsbLinkForegroundService.transportReconnectDelayMs(5, isQd = false))
        assertEquals(10_000L, UsbLinkForegroundService.transportReconnectDelayMs(14, isQd = false))
    }
}
