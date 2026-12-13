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
        val streamingCable = ConnectionSnapshot(phase = ConnectionPhase.STREAMING, link = CarLink.CABLE)
        val attachedCable = ConnectionSnapshot(phase = ConnectionPhase.ATTACHED, link = CarLink.CABLE)

        assertTrue(
            UsbLinkForegroundService.shouldIgnoreDuplicateAttach(
                hasActiveSession = true,
                sameAccessory = true,
                detachedSinceAttach = false,
                snapshot = streamingCable,
                sessionAgeMs = 500L,
            ),
        )
        assertTrue(
            UsbLinkForegroundService.shouldIgnoreDuplicateAttach(
                hasActiveSession = true,
                sameAccessory = true,
                detachedSinceAttach = false,
                snapshot = streamingCable,
                sessionAgeMs = 60_000L,
            ),
        )
        assertTrue(
            UsbLinkForegroundService.shouldIgnoreDuplicateAttach(
                hasActiveSession = true,
                sameAccessory = true,
                detachedSinceAttach = false,
                snapshot = attachedCable,
                sessionAgeMs = 500L,
            ),
        )
        assertFalse(
            UsbLinkForegroundService.shouldIgnoreDuplicateAttach(
                hasActiveSession = true,
                sameAccessory = true,
                detachedSinceAttach = false,
                snapshot = attachedCable,
                sessionAgeMs = 5_000L,
            ),
        )
        assertFalse(
            UsbLinkForegroundService.shouldIgnoreDuplicateAttach(
                hasActiveSession = true,
                sameAccessory = true,
                detachedSinceAttach = true,
                snapshot = streamingCable,
                sessionAgeMs = 500L,
            ),
        )
        assertFalse(
            UsbLinkForegroundService.shouldIgnoreDuplicateAttach(
                hasActiveSession = false,
                sameAccessory = true,
                detachedSinceAttach = false,
                snapshot = streamingCable,
                sessionAgeMs = 500L,
            ),
        )
        assertFalse(
            UsbLinkForegroundService.shouldIgnoreDuplicateAttach(
                hasActiveSession = true,
                sameAccessory = false,
                detachedSinceAttach = false,
                snapshot = streamingCable,
                sessionAgeMs = 500L,
            ),
        )
        assertFalse(
            UsbLinkForegroundService.shouldIgnoreDuplicateAttach(
                hasActiveSession = true,
                sameAccessory = true,
                detachedSinceAttach = false,
                snapshot = streamingCable.copy(link = CarLink.WIRELESS),
                sessionAgeMs = 500L,
            ),
        )
        assertFalse(
            UsbLinkForegroundService.shouldIgnoreDuplicateAttach(
                hasActiveSession = true,
                sameAccessory = true,
                detachedSinceAttach = false,
                snapshot = error.copy(link = CarLink.CABLE),
                sessionAgeMs = 500L,
            ),
        )
    }
}
