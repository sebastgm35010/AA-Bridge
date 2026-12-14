package dev.caraalink.link

import dev.caraalink.video.CarScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarSessionWatchdogTest {

    @Test
    fun safeBitrateLeavesCbrHeadroomUnderCarbitLimit() {
        assertEquals(3_565_158, CarSession.safeEncoderBitrate(carBitRate = 4_194_304, userBitRateKbps = 6_000))
        assertEquals(4_000_000, CarSession.safeEncoderBitrate(carBitRate = 0, userBitRateKbps = 4_000))
    }

    @Test
    fun releasedOrClosedNeverReopensByItself() {
        assertFalse(CarSession.mayAutoOpenAa(released = true, screen = CarScreen.STARTING))
        assertFalse(CarSession.mayAutoOpenAa(released = false, screen = CarScreen.CLOSED))
        assertFalse(CarSession.mayAutoOpenAa(released = false, screen = CarScreen.SUPPORT))
        assertTrue(CarSession.mayAutoOpenAa(released = false, screen = CarScreen.STARTING))
    }

    @Test
    fun aStillScreenThatAnswersIsNotStalled() {
        assertFalse(CarSession.aaStalled(silentMs = 5_000, videoStaleMs = 60_000, silentLimitMs = 10_000))
        assertTrue(CarSession.aaStalled(silentMs = 10_001, videoStaleMs = 10_001, silentLimitMs = 10_000))
        // The clock redraws every minute, so no frame for longer is a frozen picture.
        assertTrue(CarSession.aaStalled(silentMs = 0, videoStaleMs = 90_001, silentLimitMs = 10_000))
    }

    @Test
    fun serverCountsAsLostAfterThirtySecondsWithoutAConnection() {
        assertFalse(CarSession.lostServer(connectionActive = false, inactiveForMs = 29_999))
        assertTrue(CarSession.lostServer(connectionActive = false, inactiveForMs = 30_000))
        assertFalse(CarSession.lostServer(connectionActive = true, inactiveForMs = 60_000))
    }

    @Test
    fun noVideoStreamWatchdogFiresOnlyWhenActiveSessionHasNoDataStream() {
        assertTrue(CarSession.noVideoStreamTimedOut(released = false, hasDataStream = false, hasTransport = true))
        assertFalse(CarSession.noVideoStreamTimedOut(released = true, hasDataStream = false, hasTransport = true))
        assertFalse(CarSession.noVideoStreamTimedOut(released = false, hasDataStream = true, hasTransport = true))
        assertFalse(CarSession.noVideoStreamTimedOut(released = false, hasDataStream = false, hasTransport = false))
    }

    @Test
    fun pxcHeartbeatSkipsWhenBackloggedOrClosed() {
        val stream = FakeStream()
        assertTrue(PxcChannel.shouldSendHeartbeat(stream))
        stream.fakeBacklogBytes = 128
        assertFalse(PxcChannel.shouldSendHeartbeat(stream))
        stream.fakeBacklogBytes = 0
        stream.close()
        assertFalse(PxcChannel.shouldSendHeartbeat(stream))
    }
}
